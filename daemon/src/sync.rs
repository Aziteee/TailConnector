use crate::config::DaemonConfig;
use crate::protocol::{
    constant_time_eq, normalize_image_mime, percent_decode_header, percent_encode_header,
    sha256_hex, sha256_hex_bytes, ClipboardPayload, ClipboardResponse, DeviceInfo, APP_VERSION,
    CONTENT_TYPE_TEXT, HEADER_EVENT_ID, HEADER_ORIGIN_DEVICE_ID, HEADER_ORIGIN_DEVICE_NAME,
    HEADER_SHA256, HEADER_TIMESTAMP_MS, PROTOCOL_VERSION,
};
use crate::tailscale_uds::{
    detect_socket_path, query_status_uds, PeerInfo, TailscaleSnapshot,
};
use axum::body::Bytes;
use axum::extract::{ConnectInfo, DefaultBodyLimit, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::IntoResponse;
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
use uuid::Uuid;

const PEER_BACKOFF_DURATION: Duration = Duration::from_secs(60);
const MAX_JSON_OVERHEAD: usize = 4096;
const MAX_HTTP_BODY_LIMIT: usize = 32 * 1024 * 1024;
const MAX_LOGS: usize = 20;
const HANDOFF_TTL: Duration = Duration::from_secs(120);
const MAX_HANDOFF_ENTRIES: usize = 4;

#[derive(Debug, Clone)]
pub struct HandoffImage {
    pub mime: String,
    pub bytes: Vec<u8>,
    pub sha256: String,
    pub origin: String,
    pub created_at: Instant,
}

#[derive(Debug, Clone)]
pub struct LatestImageMeta {
    pub event_id: String,
    pub origin_device_id: String,
    pub origin_device_name: String,
    pub timestamp_ms: u64,
    pub content_type: String,
    pub sha256: String,
    pub file_path: PathBuf,
}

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
    pub latest_image: Option<LatestImageMeta>,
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
    pub handoff_token: String,
    pub handoff_port: RwLock<u16>,
    pub handoff_images: Mutex<HashMap<String, HandoffImage>>,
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
            .timeout(Duration::from_secs(20))
            .build()
            .expect("reqwest client build");
        let handoff_token = sha256_hex(&format!("{}-{}", Uuid::new_v4(), Uuid::new_v4()));

        Self {
            data_dir,
            config: RwLock::new(config),
            snapshot: RwLock::new(TailscaleSnapshot::default()),
            runtime: Mutex::new(SyncRuntimeState::default()),
            hook_tx: RwLock::new(None),
            rebind_tx,
            http_client,
            allow_loopback_for_tests,
            handoff_token,
            handoff_port: RwLock::new(0),
            handoff_images: Mutex::new(HashMap::new()),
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
        .route("/v1/clipboard/image", post(handle_post_image))
        .route("/v1/clipboard/image/latest", get(handle_get_latest_image))
        .layer(DefaultBodyLimit::max(MAX_HTTP_BODY_LIMIT))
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
        capabilities: vec!["text".to_string(), "image".to_string()],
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

fn header_str(headers: &HeaderMap, name: &str) -> String {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

pub fn format_image_log(mime: &str, bytes_len: usize) -> String {
    let subtype = mime
        .split('/')
        .nth(1)
        .unwrap_or("IMG")
        .to_ascii_uppercase();
    if bytes_len >= 1024 * 1024 {
        format!("[Image {subtype} {:.1}MB]", bytes_len as f64 / (1024.0 * 1024.0))
    } else if bytes_len >= 1024 {
        format!("[Image {subtype} {}KB]", (bytes_len + 512) / 1024)
    } else {
        format!("[Image {subtype} {bytes_len}B]")
    }
}

async fn persist_latest_image(
    state: &DaemonState,
    meta_without_path: (String, String, String, u64, String, String),
    bytes: &[u8],
) -> LatestImageMeta {
    let cache_dir = state.data_dir.join("cache");
    let file_path = cache_dir.join("latest_image.bin");
    let cache_dir_c = cache_dir.clone();
    let file_path_c = file_path.clone();
    let bytes_owned = bytes.to_vec();
    let _ = tokio::task::spawn_blocking(move || {
        if let Err(err) = std::fs::create_dir_all(&cache_dir_c) {
            warn!("failed to create image cache dir {}: {err}", cache_dir_c.display());
        } else if let Err(err) = std::fs::write(&file_path_c, &bytes_owned) {
            warn!("failed to persist latest image {}: {err}", file_path_c.display());
        }
    })
    .await;
    LatestImageMeta {
        event_id: meta_without_path.0,
        origin_device_id: meta_without_path.1,
        origin_device_name: meta_without_path.2,
        timestamp_ms: meta_without_path.3,
        content_type: meta_without_path.4,
        sha256: meta_without_path.5,
        file_path,
    }
}

async fn handle_get_latest_image(
    State(state): State<Arc<DaemonState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Result<axum::response::Response, StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let meta = {
        let rt = state.runtime.lock().await;
        rt.latest_image.clone()
    };
    let Some(meta) = meta else {
        return Ok(StatusCode::NO_CONTENT.into_response());
    };
    let path = meta.file_path.clone();
    let Ok(Ok(bytes)) = tokio::task::spawn_blocking(move || std::fs::read(&path)).await else {
        return Ok(StatusCode::NO_CONTENT.into_response());
    };
    if sha256_hex_bytes(&bytes) != meta.sha256 {
        return Ok(StatusCode::NO_CONTENT.into_response());
    }

    let mut resp_headers = HeaderMap::new();
    if let Ok(ct) = HeaderValue::from_str(&meta.content_type) {
        resp_headers.insert(header::CONTENT_TYPE, ct);
    }
    if let Ok(v) = HeaderValue::from_str(&meta.event_id) {
        resp_headers.insert(HEADER_EVENT_ID, v);
    }
    if let Ok(v) = HeaderValue::from_str(&meta.origin_device_id) {
        resp_headers.insert(HEADER_ORIGIN_DEVICE_ID, v);
    }
    if let Ok(v) = HeaderValue::from_str(&percent_encode_header(&meta.origin_device_name)) {
        resp_headers.insert(HEADER_ORIGIN_DEVICE_NAME, v);
    }
    if let Ok(v) = HeaderValue::from_str(&meta.timestamp_ms.to_string()) {
        resp_headers.insert(HEADER_TIMESTAMP_MS, v);
    }
    if let Ok(v) = HeaderValue::from_str(&meta.sha256) {
        resp_headers.insert(HEADER_SHA256, v);
    }

    Ok((StatusCode::OK, resp_headers, bytes).into_response())
}

async fn handle_post_image(
    State(state): State<Arc<DaemonState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<ClipboardResponse>, StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let raw_ct = header_str(&headers, header::CONTENT_TYPE.as_str());
    let Some(mime) = normalize_image_mime(&raw_ct) else {
        return Err(StatusCode::BAD_REQUEST);
    };
    if body.is_empty() {
        return Err(StatusCode::BAD_REQUEST);
    }

    let (max_image_bytes, sync_enabled) = {
        let cfg = state.config.read().await;
        (cfg.max_image_bytes, cfg.sync_enabled)
    };
    if body.len() > max_image_bytes {
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }

    let expected_sha = header_str(&headers, HEADER_SHA256).to_ascii_lowercase();
    let actual_sha = sha256_hex_bytes(&body);
    if expected_sha.is_empty() || expected_sha != actual_sha {
        return Err(StatusCode::BAD_REQUEST);
    }

    let origin_device_id = header_str(&headers, HEADER_ORIGIN_DEVICE_ID);
    let origin_device_name = {
        let raw = header_str(&headers, HEADER_ORIGIN_DEVICE_NAME);
        let decoded = percent_decode_header(&raw);
        if decoded.is_empty() {
            "peer".to_string()
        } else {
            decoded
        }
    };
    let event_id = {
        let id = header_str(&headers, HEADER_EVENT_ID);
        if id.is_empty() {
            Uuid::new_v4().to_string()
        } else {
            id
        }
    };
    let timestamp_ms = header_str(&headers, HEADER_TIMESTAMP_MS)
        .parse::<u64>()
        .unwrap_or_else(|_| now_millis());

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

    if !self_id.is_empty() && origin_device_id == self_id {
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
        if rt.last_hash.as_deref() == Some(actual_sha.as_str()) {
            return Ok(Json(ClipboardResponse::ignored("duplicate")));
        }
        rt.last_hash = Some(actual_sha.clone());
    }

    let raw_bytes = body.to_vec();
    let meta = persist_latest_image(
        &state,
        (
            event_id,
            origin_device_id,
            origin_device_name.clone(),
            timestamp_ms,
            mime.clone(),
            actual_sha.clone(),
        ),
        &raw_bytes,
    )
    .await;
    {
        let mut rt = state.runtime.lock().await;
        rt.latest_image = Some(meta);
    }

    apply_remote_image_to_hook(&state, mime, raw_bytes, actual_sha, origin_device_name).await;
    Ok(Json(ClipboardResponse::applied()))
}

pub async fn apply_remote_image_to_hook(
    state: &DaemonState,
    mime: String,
    bytes: Vec<u8>,
    sha256: String,
    origin: String,
) {
    let size = bytes.len();
    let image_id = Uuid::new_v4().to_string();
    {
        let mut guard = state.handoff_images.lock().await;
        let now = Instant::now();
        guard.retain(|_, item| now.duration_since(item.created_at) < HANDOFF_TTL);
        while guard.len() >= MAX_HANDOFF_ENTRIES {
            if let Some(oldest_key) = guard
                .iter()
                .min_by_key(|(_, v)| v.created_at)
                .map(|(k, _)| k.clone())
            {
                guard.remove(&oldest_key);
            } else {
                break;
            }
        }
        guard.insert(
            image_id.clone(),
            HandoffImage {
                mime: mime.clone(),
                bytes,
                sha256: sha256.clone(),
                origin: origin.clone(),
                created_at: now,
            },
        );
    }

    let handoff_port = *state.handoff_port.read().await;
    let msg = serde_json::json!({
        "type": "apply_image",
        "image_id": image_id,
        "mime": mime,
        "sha256": sha256,
        "origin": origin,
        "size": size,
        "handoff_port": handoff_port,
        "handoff_token": state.handoff_token,
    })
    .to_string();

    let sent = {
        let guard = state.hook_tx.read().await;
        guard.as_ref().map(|tx| tx.send(msg).is_ok()).unwrap_or(false)
    };

    let preview = format_image_log(&mime, size);
    if sent {
        info!("dispatched remote image ({} bytes, {}) from {}", size, mime, origin);
        add_log(state, "IN", &origin, &preview, true).await;
    } else {
        state.handoff_images.lock().await.remove(&image_id);
        warn!("cannot apply remote image: LSPosed IPC bridge not connected");
        add_log(state, "ERR", &origin, "LSPosed IPC bridge not connected", false).await;
    }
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
            let mut req = client
                .get(format!("http://{ip}:{port}/v1/info"))
                .timeout(Duration::from_secs(3));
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

pub async fn broadcast_image(state: Arc<DaemonState>, mime: String, bytes: Vec<u8>) {
    if bytes.is_empty() {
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

    if !cfg.sync_enabled || bytes.len() > cfg.max_image_bytes {
        return;
    }
    let Some(self_node) = self_node else {
        debug!("skipping image broadcast: Tailscale self node unavailable");
        return;
    };

    let sha256 = sha256_hex_bytes(&bytes);
    let now_ms = now_millis();
    let event_id = Uuid::new_v4().to_string();

    let already_synced = {
        let mut rt = state.runtime.lock().await;
        if rt.last_hash.as_deref() == Some(sha256.as_str()) {
            true
        } else {
            rt.last_hash = Some(sha256.clone());
            false
        }
    };
    if already_synced {
        return;
    }

    let meta = persist_latest_image(
        &state,
        (
            event_id.clone(),
            self_node.id.clone(),
            self_node.host_name.clone(),
            now_ms,
            mime.clone(),
            sha256.clone(),
        ),
        &bytes,
    )
    .await;

    let active_targets: Vec<PeerInfo> = {
        let mut rt = state.runtime.lock().await;
        rt.latest_image = Some(meta);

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

    let size = bytes.len();
    let encoded_name = percent_encode_header(&self_node.host_name);
    let shared_bytes = Bytes::from(bytes);
    let preview = format_image_log(&mime, size);
    let mut handles = Vec::with_capacity(active_targets.len());

    for peer in active_targets {
        let Some(ipv4) = peer.ipv4 else { continue };
        let url = format!("http://{ipv4}:{}/v1/clipboard/image", cfg.port);
        let client = state.http_client.clone();
        let token = cfg.token.clone();
        let state_clone = Arc::clone(&state);
        let mime_c = mime.clone();
        let event_id_c = event_id.clone();
        let self_id_c = self_node.id.clone();
        let enc_name_c = encoded_name.clone();
        let sha_c = sha256.clone();
        let body_c = shared_bytes.clone();
        let preview_c = preview.clone();

        handles.push(tokio::spawn(async move {
            let mut req = client
                .post(&url)
                .header(header::CONTENT_TYPE, &mime_c)
                .header(HEADER_EVENT_ID, &event_id_c)
                .header(HEADER_ORIGIN_DEVICE_ID, &self_id_c)
                .header(HEADER_ORIGIN_DEVICE_NAME, &enc_name_c)
                .header(HEADER_TIMESTAMP_MS, now_ms.to_string())
                .header(HEADER_SHA256, &sha_c)
                .body(body_c);
            if !token.is_empty() {
                req = req.bearer_auth(&token);
            }
            match req.send().await {
                Ok(resp) if resp.status().is_success() => {
                    add_log(&state_clone, "OUT", &peer.host_name, &preview_c, true).await;
                }
                Ok(resp) => {
                    add_log(
                        &state_clone,
                        "ERR",
                        &peer.host_name,
                        &format!("HTTP {} (image)", resp.status()),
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

    #[tokio::test]
    async fn tailnet_image_endpoint_stores_handoff_and_latest() {
        let data_dir = std::env::temp_dir().join(format!("tc_img_test_{}", Uuid::new_v4()));
        let (rebind_tx, _rebind_rx) = mpsc::unbounded_channel();
        let mut cfg = DaemonConfig::default();
        cfg.token = "tok".to_string();
        let state = Arc::new(DaemonState::new(data_dir.clone(), cfg, rebind_tx, true));
        *state.handoff_port.write().await = 44556;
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

        let img_bytes = vec![0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 9, 8, 7, 6];
        let sha = sha256_hex_bytes(&img_bytes);
        let client = reqwest::Client::new();

        let resp: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard/image"))
            .bearer_auth("tok")
            .header(header::CONTENT_TYPE, "image/png")
            .header(HEADER_EVENT_ID, "evt-img-1")
            .header(HEADER_ORIGIN_DEVICE_ID, "win-1")
            .header(HEADER_ORIGIN_DEVICE_NAME, "DESKTOP")
            .header(HEADER_TIMESTAMP_MS, "1733292000000")
            .header(HEADER_SHA256, &sha)
            .body(img_bytes.clone())
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(resp.status, "applied");

        let pushed = hook_rx.recv().await.unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&pushed).unwrap();
        assert_eq!(parsed["type"], "apply_image");
        assert_eq!(parsed["sha256"], sha);
        assert_eq!(parsed["handoff_port"], 44556);
        assert_eq!(parsed["handoff_token"], state.handoff_token);

        let image_id = parsed["image_id"].as_str().unwrap();
        assert!(state.handoff_images.lock().await.contains_key(image_id));

        let latest = client
            .get(format!("http://{addr}/v1/clipboard/image/latest"))
            .bearer_auth("tok")
            .send()
            .await
            .unwrap();
        assert_eq!(latest.status(), reqwest::StatusCode::OK);
        assert_eq!(latest.bytes().await.unwrap().as_ref(), img_bytes.as_slice());

        let _ = std::fs::remove_dir_all(&data_dir);
    }
}
