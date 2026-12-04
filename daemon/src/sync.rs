use crate::config::DaemonConfig;
use crate::protocol::{
    constant_time_eq, sha256_hex, ClipboardPayload, ClipboardResponse, DeviceInfo, APP_VERSION,
    CONTENT_TYPE_TEXT, PROTOCOL_VERSION,
};
use crate::tailscale_uds::{
    detect_socket_path, query_status_uds, PeerInfo, TailscaleSnapshot,
};
use axum::body::Bytes;
use axum::extract::{ConnectInfo, State};
use axum::http::{HeaderMap, StatusCode};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::Serialize;
use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, Mutex, RwLock};
use tracing::{debug, info, warn};

const PEER_BACKOFF_DURATION: Duration = Duration::from_secs(60);
const MAX_JSON_OVERHEAD: usize = 4096;
const MAX_LOGS: usize = 20;

#[derive(Debug, Clone, Serialize)]
pub struct SyncLogEntry {
    pub timestamp_ms: u64,
    pub direction: String,
    pub peer_name: String,
    pub preview: String,
    pub ok: bool,
}

#[derive(Debug, Default)]
pub struct SyncRuntimeState {
    pub last_hash: Option<String>,
    pub latest_payload: Option<ClipboardPayload>,
    pub peer_backoff: HashMap<String, Instant>,
    pub peer_reachable: HashMap<String, bool>,
    pub sync_logs: Vec<SyncLogEntry>,
    pub last_status_refresh_ms: u64,
    pub tailscale_socket: Option<String>,
    pub bound_address: Option<String>,
    pub hook_connected: bool,
    pub last_error: Option<String>,
}

pub struct DaemonState {
    pub data_dir: PathBuf,
    pub config: RwLock<DaemonConfig>,
    pub snapshot: RwLock<TailscaleSnapshot>,
    pub runtime: Mutex<SyncRuntimeState>,
    pub hook_tx: RwLock<Option<mpsc::UnboundedSender<String>>>,
    pub rebind_tx: mpsc::UnboundedSender<()>,
    pub http_client: reqwest::Client,
    pub allow_loopback_for_tests: bool,
}

impl DaemonState {
    pub fn new(
        data_dir: PathBuf,
        config: DaemonConfig,
        rebind_tx: mpsc::UnboundedSender<()>,
        allow_loopback_for_tests: bool,
    ) -> Self {
        let http_client = reqwest::Client::builder()
            .connect_timeout(Duration::from_millis(1500))
            .timeout(Duration::from_secs(5))
            .build()
            .expect("reqwest client build");

        Self {
            data_dir,
            config: RwLock::new(config),
            snapshot: RwLock::new(TailscaleSnapshot::default()),
            runtime: Mutex::new(SyncRuntimeState::default()),
            hook_tx: RwLock::new(None),
            rebind_tx,
            http_client,
            allow_loopback_for_tests,
        }
    }
}

pub fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub async fn add_log(
    state: &DaemonState,
    direction: &str,
    peer_name: &str,
    raw_text: &str,
    ok: bool,
) {
    let preview: String = raw_text.replace('\n', " ").chars().take(60).collect();
    let entry = SyncLogEntry {
        timestamp_ms: now_millis(),
        direction: direction.to_string(),
        peer_name: peer_name.to_string(),
        preview,
        ok,
    };
    let mut rt = state.runtime.lock().await;
    rt.sync_logs.insert(0, entry);
    if rt.sync_logs.len() > MAX_LOGS {
        rt.sync_logs.truncate(MAX_LOGS);
    }
}

pub fn build_tailnet_router(state: Arc<DaemonState>) -> Router {
    Router::new()
        .route("/v1/info", get(handle_info))
        .route("/v1/clipboard", post(handle_post_clipboard))
        .route("/v1/clipboard/latest", get(handle_get_latest))
        .with_state(state)
}

async fn authorize_request(
    state: &DaemonState,
    remote: SocketAddr,
    headers: &HeaderMap,
) -> Result<(), StatusCode> {
    {
        let snap = state.snapshot.read().await;
        if !snap.is_authorized_peer_ip(remote.ip(), state.allow_loopback_for_tests) {
            warn!("rejected unauthorized peer IP: {}", remote.ip());
            return Err(StatusCode::FORBIDDEN);
        }
    }

    let expected_token = state.config.read().await.token.clone();
    if !expected_token.is_empty() {
        let auth_header = headers
            .get(axum::http::header::AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        let Some(provided) = auth_header.strip_prefix("Bearer ") else {
            return Err(StatusCode::UNAUTHORIZED);
        };
        if !constant_time_eq(provided, &expected_token) {
            return Err(StatusCode::UNAUTHORIZED);
        }
    }
    Ok(())
}

async fn handle_info(
    State(state): State<Arc<DaemonState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Result<Json<DeviceInfo>, StatusCode> {
    authorize_request(&state, remote, &headers).await?;
    let snap = state.snapshot.read().await;
    let (device_id, device_name) = match &snap.self_node {
        Some(s) => (s.id.clone(), s.host_name.clone()),
        None => ("unknown".to_string(), "android".to_string()),
    };
    Ok(Json(DeviceInfo {
        protocol_version: PROTOCOL_VERSION,
        device_id,
        device_name,
        os: "android".to_string(),
        app_version: APP_VERSION.to_string(),
        capabilities: vec!["text".to_string()],
    }))
}

async fn handle_get_latest(
    State(state): State<Arc<DaemonState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Result<(StatusCode, Json<Option<ClipboardPayload>>), StatusCode> {
    authorize_request(&state, remote, &headers).await?;
    let rt = state.runtime.lock().await;
    if let Some(payload) = &rt.latest_payload {
        Ok((StatusCode::OK, Json(Some(payload.clone()))))
    } else {
        Err(StatusCode::NO_CONTENT)
    }
}

async fn handle_post_clipboard(
    State(state): State<Arc<DaemonState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<ClipboardResponse>, StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let (max_text_bytes, sync_enabled) = {
        let cfg = state.config.read().await;
        (cfg.max_text_bytes, cfg.sync_enabled)
    };
    if body.len() > max_text_bytes.saturating_add(MAX_JSON_OVERHEAD) {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }

    let payload: ClipboardPayload =
        serde_json::from_slice(&body).map_err(|_| StatusCode::BAD_REQUEST)?;

    if payload.content_type != CONTENT_TYPE_TEXT {
        return Err(StatusCode::BAD_REQUEST);
    }
    if payload.text.len() > max_text_bytes {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }
    if sha256_hex(&payload.text) != payload.sha256 {
        return Err(StatusCode::BAD_REQUEST);
    }

    let (self_id, peer_id_by_ip) = {
        let snap = state.snapshot.read().await;
        let self_id = snap
            .self_node
            .as_ref()
            .map(|s| s.id.clone())
            .unwrap_or_default();
        let peer_id = match remote.ip() {
            std::net::IpAddr::V4(v4) => snap
                .peers
                .iter()
                .find(|p| p.ipv4 == Some(v4))
                .map(|p| p.id.clone()),
            _ => None,
        };
        (self_id, peer_id)
    };

    if !self_id.is_empty() && payload.origin_device_id == self_id {
        return Ok(Json(ClipboardResponse::ignored("self_origin")));
    }
    if !sync_enabled {
        return Ok(Json(ClipboardResponse::ignored("sync_disabled")));
    }

    {
        let mut rt = state.runtime.lock().await;
        if let Some(pid) = peer_id_by_ip {
            rt.peer_backoff.remove(&pid);
        }
        if rt.last_hash.as_deref() == Some(payload.sha256.as_str()) {
            return Ok(Json(ClipboardResponse::ignored("duplicate")));
        }
        rt.last_hash = Some(payload.sha256.clone());
        rt.latest_payload = Some(payload.clone());
    }

    apply_remote_to_hook(&state, &payload.text, &payload.origin_device_name).await;
    Ok(Json(ClipboardResponse::applied()))
}

pub async fn apply_remote_to_hook(state: &DaemonState, text: &str, origin: &str) {
    let msg = serde_json::json!({
        "type": "apply_clip",
        "text": text,
        "origin": origin,
    })
    .to_string();

    let sent = {
        let guard = state.hook_tx.read().await;
        guard.as_ref().map(|tx| tx.send(msg).is_ok()).unwrap_or(false)
    };

    if sent {
        info!("applied remote clip ({} bytes) from {}", text.len(), origin);
        add_log(state, "IN", origin, text, true).await;
    } else {
        warn!("cannot apply remote clip: LSPosed IPC bridge not connected");
        add_log(state, "ERR", origin, "LSPosed IPC bridge not connected", false).await;
    }
}

pub async fn refresh_tailscale_status(state: Arc<DaemonState>, probe_peers: bool) {
    let custom_sock = state.config.read().await.tailscale_socket.clone();
    let sock = detect_socket_path(&custom_sock);
    let Some(socket_path) = sock else {
        let mut rt = state.runtime.lock().await;
        rt.tailscale_socket = None;
        rt.last_error = Some("tailscaled.sock not found".to_string());
        return;
    };

    match query_status_uds(&socket_path).await {
        Ok(snapshot) => {
            let prev_ip = state
                .snapshot
                .read()
                .await
                .self_node
                .as_ref()
                .and_then(|s| s.ipv4);
            let new_ip = snapshot.self_node.as_ref().and_then(|s| s.ipv4);
            let peers = snapshot.same_user_peers();
            *state.snapshot.write().await = snapshot;

            {
                let mut rt = state.runtime.lock().await;
                rt.tailscale_socket = Some(socket_path);
                rt.last_status_refresh_ms = now_millis();
                rt.last_error = None;
            }
            if prev_ip != new_ip {
                let _ = state.rebind_tx.send(());
            }
            if probe_peers {
                probe_online_peers(state, peers).await;
            }
        }
        Err(err) => {
            let mut rt = state.runtime.lock().await;
            rt.tailscale_socket = Some(socket_path);
            rt.last_error = Some(err);
        }
    }
}

async fn probe_online_peers(state: Arc<DaemonState>, peers: Vec<PeerInfo>) {
    let (port, token) = {
        let cfg = state.config.read().await;
        (cfg.port, cfg.token.clone())
    };
    let mut handles = Vec::new();
    for peer in peers.into_iter().filter(|p| p.online && p.ipv4.is_some()) {
        let client = state.http_client.clone();
        let tok = token.clone();
        handles.push(tokio::spawn(async move {
            let Some(ip) = peer.ipv4 else {
                return (peer.id, false);
            };
            let mut req = client.get(format!("http://{ip}:{port}/v1/info"));
            if !tok.is_empty() {
                req = req.bearer_auth(&tok);
            }
            let ok = match req.send().await {
                Ok(resp) => resp.status().is_success(),
                Err(_) => false,
            };
            (peer.id, ok)
        }));
    }

    let mut map = HashMap::new();
    for h in handles {
        if let Ok((id, ok)) = h.await {
            map.insert(id, ok);
        }
    }
    let mut rt = state.runtime.lock().await;
    rt.peer_reachable = map;
}

pub async fn broadcast_text(state: Arc<DaemonState>, text: String) {
    if text.is_empty() {
        return;
    }

    let need_refresh = {
        let snap_empty = state.snapshot.read().await.self_node.is_none();
        let last_ms = state.runtime.lock().await.last_status_refresh_ms;
        snap_empty || now_millis().saturating_sub(last_ms) > 60_000
    };
    if need_refresh && !state.allow_loopback_for_tests {
        refresh_tailscale_status(Arc::clone(&state), false).await;
    }

    let (cfg, self_node, targets) = {
        let cfg = state.config.read().await.clone();
        let snap = state.snapshot.read().await;
        let self_node = snap.self_node.clone();
        let targets = snap.filter_sync_targets(&cfg);
        (cfg, self_node, targets)
    };

    if !cfg.sync_enabled || text.len() > cfg.max_text_bytes {
        return;
    }
    let Some(self_node) = self_node else {
        debug!("skipping broadcast: Tailscale self node unavailable");
        return;
    };

    let payload = ClipboardPayload::new_text(
        self_node.id,
        self_node.host_name,
        text.clone(),
        now_millis(),
    );

    let active_targets: Vec<PeerInfo> = {
        let mut rt = state.runtime.lock().await;
        if rt.last_hash.as_deref() == Some(payload.sha256.as_str()) {
            return;
        }
        rt.last_hash = Some(payload.sha256.clone());
        rt.latest_payload = Some(payload.clone());

        let now = Instant::now();
        rt.peer_backoff.retain(|_, until| *until > now);
        targets
            .into_iter()
            .filter(|p| !rt.peer_backoff.contains_key(&p.id))
            .collect()
    };

    if active_targets.is_empty() {
        return;
    }

    let mut handles = Vec::with_capacity(active_targets.len());
    for peer in active_targets {
        let Some(ipv4) = peer.ipv4 else { continue };
        let url = format!("http://{ipv4}:{}/v1/clipboard", cfg.port);
        let client = state.http_client.clone();
        let token = cfg.token.clone();
        let payload_clone = payload.clone();
        let state_clone = Arc::clone(&state);
        let text_clone = text.clone();

        handles.push(tokio::spawn(async move {
            let mut req = client.post(&url).json(&payload_clone);
            if !token.is_empty() {
                req = req.bearer_auth(&token);
            }
            match req.send().await {
                Ok(resp) if resp.status().is_success() => {
                    add_log(&state_clone, "OUT", &peer.host_name, &text_clone, true).await;
                }
                Ok(resp) => {
                    add_log(
                        &state_clone,
                        "ERR",
                        &peer.host_name,
                        &format!("HTTP {}", resp.status()),
                        false,
                    )
                    .await;
                }
                Err(err) => {
                    if err.is_connect() {
                        let mut rt = state_clone.runtime.lock().await;
                        rt.peer_backoff
                            .insert(peer.id, Instant::now() + PEER_BACKOFF_DURATION);
                    }
                }
            }
        }));
    }

    for h in handles {
        let _ = h.await;
    }
}

pub async fn pull_latest_from_peers(state: &DaemonState) -> bool {
    let (cfg, self_id, targets) = {
        let cfg = state.config.read().await.clone();
        let snap = state.snapshot.read().await;
        let self_id = snap
            .self_node
            .as_ref()
            .map(|s| s.id.clone())
            .unwrap_or_default();
        let targets = snap.filter_sync_targets(&cfg);
        (cfg, self_id, targets)
    };

    let mut newest: Option<ClipboardPayload> = None;
    for peer in targets {
        let Some(ipv4) = peer.ipv4 else { continue };
        let mut req = state
            .http_client
            .get(format!("http://{ipv4}:{}/v1/clipboard/latest", cfg.port));
        if !cfg.token.is_empty() {
            req = req.bearer_auth(&cfg.token);
        }
        if let Ok(resp) = req.send().await {
            if resp.status() == reqwest::StatusCode::OK {
                if let Ok(candidate) = resp.json::<ClipboardPayload>().await {
                    if newest
                        .as_ref()
                        .map(|n| candidate.timestamp_ms > n.timestamp_ms)
                        .unwrap_or(true)
                    {
                        newest = Some(candidate);
                    }
                }
            }
        }
    }

    let Some(chosen) = newest else {
        return false;
    };
    if !self_id.is_empty() && chosen.origin_device_id == self_id {
        return false;
    }
    {
        let mut rt = state.runtime.lock().await;
        if rt.last_hash.as_deref() == Some(chosen.sha256.as_str()) {
            return false;
        }
        rt.last_hash = Some(chosen.sha256.clone());
        rt.latest_payload = Some(chosen.clone());
    }
    apply_remote_to_hook(state, &chosen.text, &chosen.origin_device_name).await;
    true
}

pub async fn run_http_server_supervisor(
    state: Arc<DaemonState>,
    mut rebind_rx: mpsc::UnboundedReceiver<()>,
) {
    let mut active_bind: Option<(Ipv4Addr, u16)> = None;
    let mut server_task: Option<tokio::task::JoinHandle<()>> = None;

    loop {
        if active_bind.is_none() {
            refresh_tailscale_status(Arc::clone(&state), false).await;
        }

        let desired = {
            let port = state.config.read().await.port;
            let snap = state.snapshot.read().await;
            snap.self_node.as_ref().and_then(|s| s.ipv4).map(|ip| (ip, port))
        };

        if desired != active_bind {
            if let Some(handle) = server_task.take() {
                handle.abort();
            }
            active_bind = None;
            state.runtime.lock().await.bound_address = None;

            if let Some((ip, port)) = desired {
                let addr = SocketAddr::from((ip, port));
                match TcpListener::bind(addr).await {
                    Ok(listener) => {
                        info!("tailconnectord HTTP server listening on http://{addr}");
                        active_bind = Some((ip, port));
                        state.runtime.lock().await.bound_address = Some(addr.to_string());
                        let router = build_tailnet_router(Arc::clone(&state));
                        server_task = Some(tokio::spawn(async move {
                            if let Err(err) = axum::serve(
                                listener,
                                router.into_make_service_with_connect_info::<SocketAddr>(),
                            )
                            .await
                            {
                                warn!("HTTP server error: {err}");
                            }
                        }));
                    }
                    Err(err) => {
                        warn!("failed to bind {addr}: {err}");
                        state.runtime.lock().await.last_error = Some(format!("Bind failed: {err}"));
                    }
                }
            }
        }

        if active_bind.is_some() {
            // Once bound, zero polling! Only wake on explicit rebind triggers.
            if rebind_rx.recv().await.is_none() {
                break;
            }
        } else {
            tokio::select! {
                res = rebind_rx.recv() => {
                    if res.is_none() { break; }
                }
                _ = tokio::time::sleep(Duration::from_secs(15)) => {}
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tailscale_uds::{PeerInfo, SelfInfo};

    #[tokio::test]
    async fn tailnet_clipboard_endpoint_applies_to_hook_and_dedups() {
        let (rebind_tx, _rebind_rx) = mpsc::unbounded_channel();
        let mut cfg = DaemonConfig::default();
        cfg.token = "tok".to_string();
        let state = Arc::new(DaemonState::new(
            std::env::temp_dir(),
            cfg,
            rebind_tx,
            true,
        ));
        {
            let mut snap = state.snapshot.write().await;
            snap.self_node = Some(SelfInfo {
                id: "android-self".to_string(),
                host_name: "TB522FU".to_string(),
                user_id: 99,
                ipv4: Some(Ipv4Addr::new(100, 108, 80, 84)),
            });
            snap.peers = vec![PeerInfo {
                id: "win-1".to_string(),
                host_name: "DESKTOP".to_string(),
                os: "windows".to_string(),
                user_id: 99,
                online: true,
                ipv4: Some(Ipv4Addr::new(100, 102, 238, 116)),
            }];
        }

        let (hook_tx, mut hook_rx) = mpsc::unbounded_channel();
        *state.hook_tx.write().await = Some(hook_tx);

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let router = build_tailnet_router(Arc::clone(&state));
        tokio::spawn(async move {
            axum::serve(
                listener,
                router.into_make_service_with_connect_info::<SocketAddr>(),
            )
            .await
            .unwrap();
        });

        let client = reqwest::Client::new();
        let payload = ClipboardPayload::new_text(
            "win-1".to_string(),
            "DESKTOP".to_string(),
            "from windows".to_string(),
            1733292000000,
        );
        let resp: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard"))
            .bearer_auth("tok")
            .json(&payload)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(resp.status, "applied");

        let pushed = hook_rx.recv().await.unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&pushed).unwrap();
        assert_eq!(parsed["type"], "apply_clip");
        assert_eq!(parsed["text"], "from windows");

        let dup: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard"))
            .bearer_auth("tok")
            .json(&payload)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(dup.status, "ignored");
        assert_eq!(dup.reason.as_deref(), Some("duplicate"));
    }
}
