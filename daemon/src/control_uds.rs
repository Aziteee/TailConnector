use crate::config::{config_path, save_at, DaemonConfig};
use crate::protocol::APP_VERSION;
use crate::sync::{
    broadcast_text, pull_latest_from_peers, refresh_tailscale_status, DaemonState, SyncLogEntry,
};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::Arc;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
#[cfg(unix)]
use tracing::{info, warn};

#[derive(Debug, Serialize)]
pub struct ControlPeerDto {
    pub id: String,
    pub host_name: String,
    pub os: String,
    pub ipv4: Option<String>,
    pub online: bool,
}

#[derive(Debug, Serialize)]
pub struct ControlStatusResponse {
    pub running: bool,
    pub pid: u32,
    pub version: String,
    pub bound_address: Option<String>,
    pub hook_connected: bool,
    pub tailscale_socket: Option<String>,
    pub backend_state: String,
    pub self_id: String,
    pub self_name: String,
    pub self_ipv4: Option<String>,
    pub last_error: Option<String>,
    pub config: DaemonConfig,
    pub peers: Vec<ControlPeerDto>,
    pub peer_reachable: HashMap<String, bool>,
    pub logs: Vec<SyncLogEntry>,
}

#[derive(Debug, Deserialize)]
struct BroadcastRequest {
    text: String,
}

pub async fn build_status_snapshot(state: &DaemonState) -> ControlStatusResponse {
    let cfg = state.config.read().await.clone();
    let snap = state.snapshot.read().await.clone();
    let rt = state.runtime.lock().await;

    let (self_id, self_name, self_ipv4) = match &snap.self_node {
        Some(s) => (
            s.id.clone(),
            s.host_name.clone(),
            s.ipv4.map(|ip| ip.to_string()),
        ),
        None => (String::new(), String::new(), None),
    };

    let peers = snap
        .same_user_peers()
        .into_iter()
        .map(|p| ControlPeerDto {
            id: p.id,
            host_name: p.host_name,
            os: p.os,
            ipv4: p.ipv4.map(|ip| ip.to_string()),
            online: p.online,
        })
        .collect();

    ControlStatusResponse {
        running: true,
        pid: std::process::id(),
        version: APP_VERSION.to_string(),
        bound_address: rt.bound_address.clone(),
        hook_connected: rt.hook_connected,
        tailscale_socket: rt.tailscale_socket.clone(),
        backend_state: snap.backend_state,
        self_id,
        self_name,
        self_ipv4,
        last_error: rt.last_error.clone(),
        config: cfg,
        peers,
        peer_reachable: rt.peer_reachable.clone(),
        logs: rt.sync_logs.clone(),
    }
}

pub async fn handle_control_stream<S>(mut stream: S, state: Arc<DaemonState>)
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let req = match read_http_request(&mut stream).await {
        Ok(r) => r,
        Err(err) => {
            let _ = write_http_response(&mut stream, 400, "Bad Request", &err).await;
            return;
        }
    };

    let (status, body) = match (req.method.as_str(), req.path.as_str()) {
        ("GET", "/control/status") => {
            let snap = build_status_snapshot(&state).await;
            (200, serde_json::to_string(&snap).unwrap_or_default())
        }
        ("POST", "/control/config") => match serde_json::from_slice::<DaemonConfig>(&req.body) {
            Ok(new_cfg) => {
                let (prev_port, prev_sock) = {
                    let cur = state.config.read().await;
                    (cur.port, cur.tailscale_socket.clone())
                };
                if let Err(err) = save_at(&config_path(&state.data_dir), &new_cfg) {
                    (500, serde_json::json!({"error": err}).to_string())
                } else {
                    *state.config.write().await = new_cfg.clone();
                    if new_cfg.tailscale_socket != prev_sock {
                        refresh_tailscale_status(Arc::clone(&state), false).await;
                    }
                    if new_cfg.port != prev_port {
                        let _ = state.rebind_tx.send(());
                    }
                    let snap = build_status_snapshot(&state).await;
                    (200, serde_json::to_string(&snap).unwrap_or_default())
                }
            }
            Err(err) => (400, serde_json::json!({"error": err.to_string()}).to_string()),
        },
        ("POST", "/control/refresh") => {
            state.runtime.lock().await.peer_backoff.clear();
            refresh_tailscale_status(Arc::clone(&state), true).await;
            let snap = build_status_snapshot(&state).await;
            (200, serde_json::to_string(&snap).unwrap_or_default())
        }
        ("POST", "/control/pull") => {
            let pulled = pull_latest_from_peers(&state).await;
            (200, serde_json::json!({"pulled": pulled}).to_string())
        }
        ("POST", "/control/broadcast") => {
            match serde_json::from_slice::<BroadcastRequest>(&req.body) {
                Ok(b) => {
                    broadcast_text(Arc::clone(&state), b.text).await;
                    (200, serde_json::json!({"ok": true}).to_string())
                }
                Err(err) => (400, serde_json::json!({"error": err.to_string()}).to_string()),
            }
        }
        _ => (404, serde_json::json!({"error": "not found"}).to_string()),
    };

    let reason = if status == 200 {
        "OK"
    } else if status == 400 {
        "Bad Request"
    } else if status == 404 {
        "Not Found"
    } else {
        "Internal Server Error"
    };
    let _ = write_http_response(&mut stream, status, reason, &body).await;
}

struct ParsedHttpReq {
    method: String,
    path: String,
    body: Vec<u8>,
}

async fn read_http_request<S: AsyncRead + Unpin>(stream: &mut S) -> Result<ParsedHttpReq, String> {
    let mut buf = Vec::with_capacity(4096);
    let mut tmp = [0u8; 2048];
    let header_end;
    loop {
        let n = stream
            .read(&mut tmp)
            .await
            .map_err(|e| format!("read error: {e}"))?;
        if n == 0 {
            return Err("unexpected EOF".to_string());
        }
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            header_end = pos;
            break;
        }
        if buf.len() > 64 * 1024 {
            return Err("HTTP header too large".to_string());
        }
    }

    let head = std::str::from_utf8(&buf[..header_end]).map_err(|e| e.to_string())?;
    let mut lines = head.split("\r\n");
    let req_line = lines.next().ok_or("empty request line")?;
    let mut parts = req_line.split_whitespace();
    let method = parts.next().ok_or("missing method")?.to_string();
    let path = parts
        .next()
        .ok_or("missing path")?
        .split('?')
        .next()
        .unwrap_or("/")
        .to_string();

    let mut content_length = 0usize;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("content-length") {
                content_length = v.trim().parse::<usize>().unwrap_or(0);
            }
        }
    }

    if content_length > 2 * 1024 * 1024 {
        return Err("request body too large".to_string());
    }

    let mut body = buf[header_end + 4..].to_vec();
    while body.len() < content_length {
        let n = stream
            .read(&mut tmp)
            .await
            .map_err(|e| format!("body read error: {e}"))?;
        if n == 0 {
            return Err("truncated request body".to_string());
        }
        body.extend_from_slice(&tmp[..n]);
    }
    body.truncate(content_length);

    Ok(ParsedHttpReq { method, path, body })
}

async fn write_http_response<S: AsyncWrite + Unpin>(
    stream: &mut S,
    status: u16,
    reason: &str,
    body: &str,
) -> Result<(), std::io::Error> {
    let head = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    stream.write_all(head.as_bytes()).await?;
    stream.write_all(body.as_bytes()).await?;
    stream.flush().await
}

#[cfg(unix)]
pub async fn run_control_uds_server(state: Arc<DaemonState>) {
    use std::os::unix::fs::PermissionsExt;
    use tokio::net::UnixListener;

    let run_dir = state.data_dir.join("run");
    if let Err(err) = std::fs::create_dir_all(&run_dir) {
        warn!("failed to create run dir {}: {err}", run_dir.display());
        return;
    }
    let sock_path = run_dir.join("control.sock");
    let _ = std::fs::remove_file(&sock_path);

    let listener = match UnixListener::bind(&sock_path) {
        Ok(l) => l,
        Err(err) => {
            warn!("failed to bind control socket {}: {err}", sock_path.display());
            return;
        }
    };
    let _ = std::fs::set_permissions(&sock_path, std::fs::Permissions::from_mode(0o600));
    info!("control socket listening at {}", sock_path.display());

    loop {
        match listener.accept().await {
            Ok((stream, _)) => {
                let st = Arc::clone(&state);
                tokio::spawn(async move {
                    handle_control_stream(stream, st).await;
                });
            }
            Err(err) => {
                warn!("control socket accept error: {err}");
            }
        }
    }
}

#[cfg(not(unix))]
pub async fn run_control_uds_server(_state: Arc<DaemonState>) {}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tailscale_uds::parse_http_response;
    use tokio::net::{TcpListener, TcpStream};
    use tokio::sync::mpsc;

    #[tokio::test]
    async fn control_endpoint_returns_status_and_updates_config() {
        let dir = std::env::temp_dir().join(format!("tc_ctrl_{}", uuid::Uuid::new_v4()));
        let (rebind_tx, mut rebind_rx) = mpsc::unbounded_channel();
        let state = Arc::new(DaemonState::new(dir.clone(), DaemonConfig::default(), rebind_tx, true));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let st_srv = Arc::clone(&state);
        tokio::spawn(async move {
            loop {
                let Ok((s, _)) = listener.accept().await else { break };
                let st = Arc::clone(&st_srv);
                tokio::spawn(async move { handle_control_stream(s, st).await });
            }
        });

        // GET /control/status
        let mut s1 = TcpStream::connect(addr).await.unwrap();
        s1.write_all(b"GET /control/status HTTP/1.1\r\nHost: local\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        let mut buf1 = Vec::new();
        s1.read_to_end(&mut buf1).await.unwrap();
        let (code1, body1) = parse_http_response(&buf1).unwrap();
        assert_eq!(code1, 200);
        let v1: serde_json::Value = serde_json::from_slice(&body1).unwrap();
        assert_eq!(v1["running"], true);
        assert_eq!(v1["config"]["port"], 19876);

        // POST /control/config with new port -> triggers rebind
        let mut updated_cfg = DaemonConfig::default();
        updated_cfg.port = 20001;
        updated_cfg.sync_enabled = false;
        let payload = serde_json::to_string(&updated_cfg).unwrap();
        let req = format!(
            "POST /control/config HTTP/1.1\r\nHost: local\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            payload.len(),
            payload
        );
        let mut s2 = TcpStream::connect(addr).await.unwrap();
        s2.write_all(req.as_bytes()).await.unwrap();
        let mut buf2 = Vec::new();
        s2.read_to_end(&mut buf2).await.unwrap();
        let (code2, body2) = parse_http_response(&buf2).unwrap();
        assert_eq!(code2, 200);
        let v2: serde_json::Value = serde_json::from_slice(&body2).unwrap();
        assert_eq!(v2["config"]["port"], 20001);
        assert_eq!(v2["config"]["sync_enabled"], false);
        assert!(rebind_rx.try_recv().is_ok());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
