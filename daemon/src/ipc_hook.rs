use crate::proc_uid::{is_authorized_ipc_uid, lookup_loopback_peer_uid};
use crate::protocol::{
    constant_time_eq, normalize_image_mime, percent_encode_header, sha256_hex_bytes,
    HEADER_ORIGIN_DEVICE_NAME, HEADER_SHA256,
};
use crate::sync::{broadcast_image, broadcast_text, DaemonState};
use axum::body::Bytes;
use axum::extract::{DefaultBodyLimit, Path, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::Deserialize;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;
use tracing::{info, warn};

const HEADER_IPC_TOKEN: &str = "x-ipc-token";
const MAX_HANDOFF_BODY_LIMIT: usize = 32 * 1024 * 1024;

static NEXT_CONN_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Deserialize)]
#[serde(tag = "type")]
enum HookMessage {
    #[serde(rename = "hello")]
    Hello,
    #[serde(rename = "local_clip")]
    LocalClip {
        text: String,
        #[serde(default)]
        sensitive: bool,
        #[serde(default)]
        source_pkg: Option<String>,
    },
}

pub async fn run_ipc_hook_server(state: Arc<DaemonState>, allow_any_uid_for_tests: bool) {
    let ipc_port = state.config.read().await.ipc_port;
    let addr = SocketAddr::from(([127, 0, 0, 1], ipc_port));
    let listener = match TcpListener::bind(addr).await {
        Ok(l) => l,
        Err(err) => {
            warn!("failed to bind IPC hook server on {addr}: {err}");
            return;
        }
    };
    info!("IPC hook bridge listening on {addr}");

    let active_conn = Arc::new(AtomicU64::new(0));

    loop {
        let (stream, peer) = match listener.accept().await {
            Ok(pair) => pair,
            Err(err) => {
                warn!("IPC accept error: {err}");
                continue;
            }
        };

        if !peer.ip().is_loopback() {
            warn!("rejected non-loopback IPC connection from {peer}");
            continue;
        }
        if !allow_any_uid_for_tests {
            let uid = lookup_loopback_peer_uid(peer.port(), ipc_port);
            if !is_authorized_ipc_uid(uid) {
                warn!("rejected unauthorized UID ({uid:?}) on IPC port from {peer}");
                continue;
            }
        }

        let conn_id = NEXT_CONN_ID.fetch_add(1, Ordering::Relaxed);
        active_conn.store(conn_id, Ordering::SeqCst);

        let state_c = Arc::clone(&state);
        let active_c = Arc::clone(&active_conn);
        tokio::spawn(async move {
            handle_hook_connection(stream, state_c, active_c, conn_id).await;
        });
    }
}

async fn handle_hook_connection(
    stream: TcpStream,
    state: Arc<DaemonState>,
    active_conn: Arc<AtomicU64>,
    conn_id: u64,
) {
    let (read_half, mut write_half) = stream.into_split();
    let (tx, mut rx) = mpsc::unbounded_channel::<String>();

    *state.hook_tx.write().await = Some(tx);
    state.runtime.lock().await.hook_connected = true;
    info!("system_server IPC bridge connected (conn={conn_id})");

    let active_w = Arc::clone(&active_conn);
    let writer = tokio::spawn(async move {
        while let Some(line) = rx.recv().await {
            if active_w.load(Ordering::SeqCst) != conn_id {
                break;
            }
            if write_half.write_all(line.as_bytes()).await.is_err() {
                break;
            }
            if write_half.write_all(b"\n").await.is_err() {
                break;
            }
            let _ = write_half.flush().await;
        }
    });

    let mut reader = BufReader::new(read_half);
    let mut line = String::new();
    loop {
        line.clear();
        match reader.read_line(&mut line).await {
            Ok(0) => break,
            Ok(_) => {
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    continue;
                }
                match serde_json::from_str::<HookMessage>(trimmed) {
                    Ok(HookMessage::Hello) => {
                        let handoff_port = *state.handoff_port.read().await;
                        let ack = serde_json::json!({
                            "type": "hello_ack",
                            "handoff_port": handoff_port,
                            "handoff_token": state.handoff_token,
                        })
                        .to_string();
                        if let Some(tx) = state.hook_tx.read().await.as_ref() {
                            let _ = tx.send(ack);
                        }
                    }
                    Ok(HookMessage::LocalClip {
                        text,
                        sensitive,
                        source_pkg,
                    }) => {
                        let respect_sensitive = state.config.read().await.respect_sensitive;
                        if sensitive && respect_sensitive {
                            continue;
                        }
                        let _ = source_pkg;
                        let st = Arc::clone(&state);
                        tokio::spawn(async move {
                            broadcast_text(st, text).await;
                        });
                    }
                    Err(err) => {
                        warn!("invalid IPC message from hook: {err}");
                    }
                }
            }
            Err(err) => {
                warn!("IPC read error: {err}");
                break;
            }
        }
    }

    writer.abort();
    if active_conn.load(Ordering::SeqCst) == conn_id {
        *state.hook_tx.write().await = None;
        state.runtime.lock().await.hook_connected = false;
        info!("system_server IPC bridge disconnected (conn={conn_id})");
    }
}

fn verify_ipc_token(state: &DaemonState, headers: &HeaderMap) -> Result<(), StatusCode> {
    let provided = headers
        .get(HEADER_IPC_TOKEN)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if !constant_time_eq(provided, &state.handoff_token) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    Ok(())
}

pub fn build_handoff_router(state: Arc<DaemonState>) -> Router {
    Router::new()
        .route("/ipc/image/:id", get(handle_handoff_get_image))
        .route("/ipc/local-image", post(handle_handoff_post_local_image))
        .layer(DefaultBodyLimit::max(MAX_HANDOFF_BODY_LIMIT))
        .with_state(state)
}

pub async fn run_image_handoff_server(state: Arc<DaemonState>, listener: TcpListener) {
    let router = build_handoff_router(state);
    if let Err(err) = axum::serve(listener, router).await {
        warn!("image handoff server error: {err}");
    }
}

async fn handle_handoff_get_image(
    State(state): State<Arc<DaemonState>>,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> Result<axum::response::Response, StatusCode> {
    verify_ipc_token(&state, &headers)?;

    let item = {
        let mut guard = state.handoff_images.lock().await;
        guard.remove(&id)
    };
    let Some(img) = item else {
        return Err(StatusCode::NOT_FOUND);
    };

    let mut resp_headers = HeaderMap::new();
    if let Ok(ct) = HeaderValue::from_str(&img.mime) {
        resp_headers.insert(header::CONTENT_TYPE, ct);
    }
    if let Ok(sha) = HeaderValue::from_str(&img.sha256) {
        resp_headers.insert(HEADER_SHA256, sha);
    }
    if let Ok(origin) = HeaderValue::from_str(&percent_encode_header(&img.origin)) {
        resp_headers.insert(HEADER_ORIGIN_DEVICE_NAME, origin);
    }

    Ok((StatusCode::OK, resp_headers, img.bytes).into_response())
}

async fn handle_handoff_post_local_image(
    State(state): State<Arc<DaemonState>>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<serde_json::Value>, StatusCode> {
    verify_ipc_token(&state, &headers)?;

    let raw_ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    let Some(mime) = normalize_image_mime(raw_ct) else {
        return Err(StatusCode::BAD_REQUEST);
    };
    if body.is_empty() {
        return Err(StatusCode::BAD_REQUEST);
    }

    let (max_image_bytes, respect_sensitive) = {
        let cfg = state.config.read().await;
        (cfg.max_image_bytes, cfg.respect_sensitive)
    };
    if body.len() > max_image_bytes {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }

    let is_sensitive = headers
        .get("x-tc-sensitive")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.eq_ignore_ascii_case("true"))
        .unwrap_or(false);
    if is_sensitive && respect_sensitive {
        return Ok(Json(serde_json::json!({ "ok": true, "ignored": "sensitive" })));
    }

    if let Some(expected_sha) = headers.get(HEADER_SHA256).and_then(|v| v.to_str().ok()) {
        if !expected_sha.trim().eq_ignore_ascii_case(&sha256_hex_bytes(&body)) {
            return Err(StatusCode::BAD_REQUEST);
        }
    }

    let st = Arc::clone(&state);
    let bytes = body.to_vec();
    tokio::spawn(async move {
        broadcast_image(st, mime, bytes).await;
    });

    Ok(Json(serde_json::json!({ "ok": true })))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::DaemonConfig;
    use crate::sync::HandoffImage;
    use std::time::Instant;

    #[tokio::test]
    async fn handoff_server_enforces_token_and_serves_image() {
        let (rebind_tx, _rx) = mpsc::unbounded_channel();
        let state = Arc::new(DaemonState::new(
            std::env::temp_dir(),
            DaemonConfig::default(),
            rebind_tx,
            true,
        ));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(run_image_handoff_server(Arc::clone(&state), listener));

        let img = vec![1u8, 2, 3, 4, 5];
        let sha = sha256_hex_bytes(&img);
        state.handoff_images.lock().await.insert(
            "img-1".to_string(),
            HandoffImage {
                mime: "image/png".to_string(),
                bytes: img.clone(),
                sha256: sha.clone(),
                origin: "DESKTOP".to_string(),
                created_at: Instant::now(),
            },
        );

        let client = reqwest::Client::new();
        // Wrong token -> 401
        let unauth = client
            .get(format!("http://{addr}/ipc/image/img-1"))
            .header(HEADER_IPC_TOKEN, "wrong")
            .send()
            .await
            .unwrap();
        assert_eq!(unauth.status(), reqwest::StatusCode::UNAUTHORIZED);

        // Valid token -> 200 and consumed once
        let ok_resp = client
            .get(format!("http://{addr}/ipc/image/img-1"))
            .header(HEADER_IPC_TOKEN, &state.handoff_token)
            .send()
            .await
            .unwrap();
        assert_eq!(ok_resp.status(), reqwest::StatusCode::OK);
        assert_eq!(ok_resp.bytes().await.unwrap().as_ref(), img.as_slice());

        // Second fetch -> 404
        let gone = client
            .get(format!("http://{addr}/ipc/image/img-1"))
            .header(HEADER_IPC_TOKEN, &state.handoff_token)
            .send()
            .await
            .unwrap();
        assert_eq!(gone.status(), reqwest::StatusCode::NOT_FOUND);

        // Local image upload requires token
        let post_unauth = client
            .post(format!("http://{addr}/ipc/local-image"))
            .header(header::CONTENT_TYPE, "image/png")
            .body(img.clone())
            .send()
            .await
            .unwrap();
        assert_eq!(post_unauth.status(), reqwest::StatusCode::UNAUTHORIZED);

        let post_ok = client
            .post(format!("http://{addr}/ipc/local-image"))
            .header(HEADER_IPC_TOKEN, &state.handoff_token)
            .header(header::CONTENT_TYPE, "image/png")
            .header(HEADER_SHA256, &sha)
            .body(img)
            .send()
            .await
            .unwrap();
        assert_eq!(post_ok.status(), reqwest::StatusCode::OK);
    }
}
