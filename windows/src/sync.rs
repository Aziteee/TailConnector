use crate::clipboard_win::{
    dib_to_png, image_bytes_to_win_formats, trim_png_trailing_padding, LocalWinClip,
    RemoteClipApplier,
};
use crate::config::Config;
use crate::protocol::{
    constant_time_eq, normalize_image_mime, percent_decode_header, percent_encode_header,
    sha256_hex, sha256_hex_bytes, ClipboardPayload, ClipboardResponse, DeviceInfo, APP_VERSION,
    CONTENT_TYPE_TEXT, HEADER_EVENT_ID, HEADER_ORIGIN_DEVICE_ID, HEADER_ORIGIN_DEVICE_NAME,
    HEADER_SHA256, HEADER_TIMESTAMP_MS, PROTOCOL_VERSION,
};
use crate::tailscale::{PeerInfo, TailscaleSnapshot};
use axum::body::Bytes;
use axum::extract::{ConnectInfo, DefaultBodyLimit, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, Mutex, RwLock};
use tracing::{debug, info, warn};
use uuid::Uuid;

const PEER_BACKOFF_DURATION: Duration = Duration::from_secs(60);
const MAX_JSON_OVERHEAD: usize = 4096;
const MAX_HTTP_BODY_LIMIT: usize = 32 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct LatestImage {
    pub event_id: String,
    pub origin_device_id: String,
    pub origin_device_name: String,
    pub timestamp_ms: u64,
    pub content_type: String,
    pub sha256: String,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Default)]
pub struct SyncDedupState {
    pub last_hash: Option<String>,
    pub latest_payload: Option<ClipboardPayload>,
    pub latest_image: Option<LatestImage>,
    pub peer_backoff: HashMap<String, Instant>,
    pub last_event_summary: Option<String>,
}

pub trait ClipTarget: Send + Sync {
    fn apply_remote_text(&self, text: String);
    fn apply_remote_image(&self, mime: String, bytes: Vec<u8>);
}

impl ClipTarget for RemoteClipApplier {
    fn apply_remote_text(&self, text: String) {
        self.apply_text(text);
    }

    fn apply_remote_image(&self, mime: String, bytes: Vec<u8>) {
        let applier = self.clone();
        std::thread::Builder::new()
            .name("tc-win-img-prep".to_string())
            .spawn(move || match image_bytes_to_win_formats(&mime, &bytes) {
                Ok(prepared) => applier.apply_prepared_image(prepared),
                Err(err) => warn!("failed to prepare remote image for clipboard: {err}"),
            })
            .ok();
    }
}

pub struct AppState {
    pub config: RwLock<Config>,
    pub snapshot: RwLock<TailscaleSnapshot>,
    pub dedup: Mutex<SyncDedupState>,
    pub sync_enabled: Arc<AtomicBool>,
    pub respect_sensitive: Arc<AtomicBool>,
    pub clip_target: Arc<dyn ClipTarget>,
    pub http_client: reqwest::Client,
    pub allow_loopback_for_tests: bool,
}

impl AppState {
    pub fn new(
        config: Config,
        clip_target: Arc<dyn ClipTarget>,
        allow_loopback_for_tests: bool,
    ) -> Self {
        let sync_enabled = Arc::new(AtomicBool::new(config.sync_enabled));
        let respect_sensitive = Arc::new(AtomicBool::new(config.respect_sensitive));
        let http_client = reqwest::Client::builder()
            .connect_timeout(Duration::from_millis(1500))
            .timeout(Duration::from_secs(20))
            .build()
            .expect("reqwest client build");

        Self {
            config: RwLock::new(config),
            snapshot: RwLock::new(TailscaleSnapshot::default()),
            dedup: Mutex::new(SyncDedupState::default()),
            sync_enabled,
            respect_sensitive,
            clip_target,
            http_client,
            allow_loopback_for_tests,
        }
    }
}

pub fn build_router(state: Arc<AppState>) -> Router {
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
    state: &AppState,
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

    let expected_token = {
        let cfg = state.config.read().await;
        cfg.token.clone()
    };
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
    State(state): State<Arc<AppState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Result<Json<DeviceInfo>, StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let snap = state.snapshot.read().await;
    let (device_id, device_name) = match &snap.self_node {
        Some(s) => (s.id.clone(), s.host_name.clone()),
        None => ("unknown".to_string(), "windows".to_string()),
    };

    Ok(Json(DeviceInfo {
        protocol_version: PROTOCOL_VERSION,
        device_id,
        device_name,
        os: "windows".to_string(),
        app_version: APP_VERSION.to_string(),
        capabilities: vec!["text".to_string(), "image".to_string()],
    }))
}

async fn handle_get_latest(
    State(state): State<Arc<AppState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Result<(StatusCode, Json<Option<ClipboardPayload>>), StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let guard = state.dedup.lock().await;
    if let Some(payload) = &guard.latest_payload {
        Ok((StatusCode::OK, Json(Some(payload.clone()))))
    } else {
        Err(StatusCode::NO_CONTENT)
    }
}

async fn handle_post_clipboard(
    State(state): State<Arc<AppState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<ClipboardResponse>, StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let max_text_bytes = state.config.read().await.max_text_bytes;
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
        let self_id = snap.self_node.as_ref().map(|s| s.id.clone()).unwrap_or_default();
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

    if !state.sync_enabled.load(Ordering::Relaxed) {
        return Ok(Json(ClipboardResponse::ignored("sync_disabled")));
    }

    {
        let mut dedup = state.dedup.lock().await;
        if let Some(pid) = peer_id_by_ip {
            dedup.peer_backoff.remove(&pid);
        }
        if dedup.last_hash.as_deref() == Some(payload.sha256.as_str()) {
            return Ok(Json(ClipboardResponse::ignored("duplicate")));
        }
        dedup.last_hash = Some(payload.sha256.clone());
        dedup.latest_payload = Some(payload.clone());
        dedup.last_event_summary = Some(format!(
            "Received {}B from {}",
            payload.text.len(),
            payload.origin_device_name
        ));
    }

    info!(
        "applying clipboard ({} bytes) from {}",
        payload.text.len(),
        payload.origin_device_name
    );
    state.clip_target.apply_remote_text(payload.text);

    Ok(Json(ClipboardResponse::applied()))
}

fn header_str(headers: &HeaderMap, name: &str) -> String {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

async fn handle_get_latest_image(
    State(state): State<Arc<AppState>>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Result<axum::response::Response, StatusCode> {
    authorize_request(&state, remote, &headers).await?;

    let latest = {
        let guard = state.dedup.lock().await;
        guard.latest_image.clone()
    };
    let Some(img) = latest else {
        return Ok(StatusCode::NO_CONTENT.into_response());
    };

    let mut resp_headers = HeaderMap::new();
    if let Ok(ct) = HeaderValue::from_str(&img.content_type) {
        resp_headers.insert(header::CONTENT_TYPE, ct);
    }
    if let Ok(v) = HeaderValue::from_str(&img.event_id) {
        resp_headers.insert(HEADER_EVENT_ID, v);
    }
    if let Ok(v) = HeaderValue::from_str(&img.origin_device_id) {
        resp_headers.insert(HEADER_ORIGIN_DEVICE_ID, v);
    }
    if let Ok(v) = HeaderValue::from_str(&percent_encode_header(&img.origin_device_name)) {
        resp_headers.insert(HEADER_ORIGIN_DEVICE_NAME, v);
    }
    if let Ok(v) = HeaderValue::from_str(&img.timestamp_ms.to_string()) {
        resp_headers.insert(HEADER_TIMESTAMP_MS, v);
    }
    if let Ok(v) = HeaderValue::from_str(&img.sha256) {
        resp_headers.insert(HEADER_SHA256, v);
    }

    Ok((StatusCode::OK, resp_headers, img.bytes).into_response())
}

async fn handle_post_image(
    State(state): State<Arc<AppState>>,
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

    let max_image_bytes = state.config.read().await.max_image_bytes;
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
        .unwrap_or_else(|_| {
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0)
        });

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
    if !state.sync_enabled.load(Ordering::Relaxed) {
        return Ok(Json(ClipboardResponse::ignored("sync_disabled")));
    }

    let raw_bytes = body.to_vec();
    {
        let mut dedup = state.dedup.lock().await;
        if let Some(pid) = peer_id_by_ip {
            dedup.peer_backoff.remove(&pid);
        }
        if dedup.last_hash.as_deref() == Some(actual_sha.as_str()) {
            return Ok(Json(ClipboardResponse::ignored("duplicate")));
        }
        dedup.last_hash = Some(actual_sha.clone());
        dedup.latest_image = Some(LatestImage {
            event_id,
            origin_device_id,
            origin_device_name: origin_device_name.clone(),
            timestamp_ms,
            content_type: mime.clone(),
            sha256: actual_sha,
            bytes: raw_bytes.clone(),
        });
        dedup.last_event_summary = Some(format!(
            "Received image ({}B) from {}",
            raw_bytes.len(),
            origin_device_name
        ));
    }

    info!(
        "applying clipboard image ({} bytes, {}) from {}",
        raw_bytes.len(),
        mime,
        origin_device_name
    );
    state.clip_target.apply_remote_image(mime, raw_bytes);

    Ok(Json(ClipboardResponse::applied()))
}

pub async fn broadcast_text(state: Arc<AppState>, text: String) {
    if !state.sync_enabled.load(Ordering::Relaxed) || text.is_empty() {
        return;
    }

    let (cfg, self_node, targets) = {
        let cfg = state.config.read().await.clone();
        let snap = state.snapshot.read().await;
        let self_node = snap.self_node.clone();
        let targets = snap.filter_sync_targets(&cfg);
        (cfg, self_node, targets)
    };

    if text.len() > cfg.max_text_bytes {
        debug!("skipping local clipboard exceeding max_text_bytes ({})", text.len());
        return;
    }

    let Some(self_node) = self_node else {
        debug!("skipping broadcast: Tailscale self node unavailable");
        return;
    };

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let payload = ClipboardPayload::new_text(self_node.id, self_node.host_name, text, now_ms);

    let active_targets: Vec<PeerInfo> = {
        let mut dedup = state.dedup.lock().await;
        if dedup.last_hash.as_deref() == Some(payload.sha256.as_str()) {
            debug!("skipping broadcast: hash already synced");
            return;
        }
        dedup.last_hash = Some(payload.sha256.clone());
        dedup.latest_payload = Some(payload.clone());

        let now = Instant::now();
        dedup.peer_backoff.retain(|_, until| *until > now);
        targets
            .into_iter()
            .filter(|p| !dedup.peer_backoff.contains_key(&p.id))
            .collect()
    };

    if active_targets.is_empty() {
        debug!("no eligible online peers for clipboard broadcast");
        return;
    }

    let mut handles = Vec::with_capacity(active_targets.len());
    for peer in active_targets {
        let Some(ipv4) = peer.ipv4 else { continue };
        let url = format!("http://{}:{}/v1/clipboard", ipv4, cfg.port);
        let client = state.http_client.clone();
        let token = cfg.token.clone();
        let payload_clone = payload.clone();
        let state_clone = Arc::clone(&state);

        handles.push(tokio::spawn(async move {
            let mut req = client.post(&url).json(&payload_clone);
            if !token.is_empty() {
                req = req.bearer_auth(&token);
            }
            match req.send().await {
                Ok(resp) if resp.status().is_success() => {
                    debug!("pushed clipboard to {} ({})", peer.host_name, ipv4);
                }
                Ok(resp) => {
                    warn!("peer {} returned HTTP {}", peer.host_name, resp.status());
                }
                Err(err) => {
                    debug!("failed to push clipboard to {} ({}): {}", peer.host_name, ipv4, err);
                    if err.is_connect() {
                        let mut dedup = state_clone.dedup.lock().await;
                        dedup
                            .peer_backoff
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

pub async fn broadcast_image(state: Arc<AppState>, mime: String, bytes: Vec<u8>) {
    if !state.sync_enabled.load(Ordering::Relaxed) || bytes.is_empty() {
        return;
    }

    let (cfg, self_node, targets) = {
        let cfg = state.config.read().await.clone();
        let snap = state.snapshot.read().await;
        let self_node = snap.self_node.clone();
        let targets = snap.filter_sync_targets(&cfg);
        (cfg, self_node, targets)
    };

    if bytes.len() > cfg.max_image_bytes {
        debug!("skipping local clipboard image exceeding max_image_bytes ({})", bytes.len());
        return;
    }

    let Some(self_node) = self_node else {
        debug!("skipping image broadcast: Tailscale self node unavailable");
        return;
    };

    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let sha256 = sha256_hex_bytes(&bytes);
    let event_id = Uuid::new_v4().to_string();

    let active_targets: Vec<PeerInfo> = {
        let mut dedup = state.dedup.lock().await;
        if dedup.last_hash.as_deref() == Some(sha256.as_str()) {
            debug!("skipping image broadcast: hash already synced");
            return;
        }
        dedup.last_hash = Some(sha256.clone());
        dedup.latest_image = Some(LatestImage {
            event_id: event_id.clone(),
            origin_device_id: self_node.id.clone(),
            origin_device_name: self_node.host_name.clone(),
            timestamp_ms: now_ms,
            content_type: mime.clone(),
            sha256: sha256.clone(),
            bytes: bytes.clone(),
        });

        let now = Instant::now();
        dedup.peer_backoff.retain(|_, until| *until > now);
        targets
            .into_iter()
            .filter(|p| !dedup.peer_backoff.contains_key(&p.id))
            .collect()
    };

    if active_targets.is_empty() {
        debug!("no eligible online peers for clipboard image broadcast");
        return;
    }

    let encoded_name = percent_encode_header(&self_node.host_name);
    let bytes_shared = Bytes::from(bytes);
    let mut handles = Vec::with_capacity(active_targets.len());
    for peer in active_targets {
        let Some(ipv4) = peer.ipv4 else { continue };
        let url = format!("http://{}:{}/v1/clipboard/image", ipv4, cfg.port);
        let client = state.http_client.clone();
        let token = cfg.token.clone();
        let state_clone = Arc::clone(&state);
        let mime_c = mime.clone();
        let event_id_c = event_id.clone();
        let self_id_c = self_node.id.clone();
        let enc_name_c = encoded_name.clone();
        let sha_c = sha256.clone();
        let body_c = bytes_shared.clone();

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
                    debug!("pushed clipboard image to {} ({})", peer.host_name, ipv4);
                }
                Ok(resp) => {
                    warn!("peer {} returned HTTP {} for image", peer.host_name, resp.status());
                }
                Err(err) => {
                    debug!("failed to push clipboard image to {} ({}): {}", peer.host_name, ipv4, err);
                    if err.is_connect() {
                        let mut dedup = state_clone.dedup.lock().await;
                        dedup
                            .peer_backoff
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

pub async fn clear_peer_backoff(state: &AppState) {
    let mut dedup = state.dedup.lock().await;
    dedup.peer_backoff.clear();
}

/// Debounces local clipboard updates (150ms) before broadcasting to peers.
pub async fn run_local_clipboard_broadcaster(
    state: Arc<AppState>,
    mut rx: mpsc::UnboundedReceiver<LocalWinClip>,
) {
    while let Some(mut latest) = rx.recv().await {
        loop {
            tokio::select! {
                maybe_next = rx.recv() => {
                    match maybe_next {
                        Some(next) => latest = next,
                        None => return,
                    }
                }
                _ = tokio::time::sleep(Duration::from_millis(150)) => {
                    break;
                }
            }
        }
        match latest {
            LocalWinClip::Text(text) => broadcast_text(Arc::clone(&state), text).await,
            LocalWinClip::RawPng(raw) => {
                match tokio::task::spawn_blocking(move || trim_png_trailing_padding(&raw)).await {
                    Ok(Some(png)) => broadcast_image(Arc::clone(&state), "image/png".to_string(), png).await,
                    Ok(None) => warn!("skipping invalid local PNG clipboard data"),
                    Err(err) => warn!("PNG trim task failed: {err}"),
                }
            }
            LocalWinClip::RawDib(raw) => {
                match tokio::task::spawn_blocking(move || dib_to_png(&raw)).await {
                    Ok(Ok(png)) => broadcast_image(Arc::clone(&state), "image/png".to_string(), png).await,
                    Ok(Err(err)) => warn!("failed to encode local DIB clipboard image: {err}"),
                    Err(err) => warn!("DIB encode task failed: {err}"),
                }
            }
        }
    }
}

/// Binds HTTP server strictly to the local Tailscale IPv4 address and rebinds if IP or port changes.
pub async fn run_http_server_supervisor(
    state: Arc<AppState>,
    mut rebind_rx: mpsc::UnboundedReceiver<()>,
) {
    let mut active_bind: Option<(Ipv4Addr, u16)> = None;
    let mut server_task: Option<tokio::task::JoinHandle<()>> = None;

    loop {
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

            if let Some((ip, port)) = desired {
                let addr = SocketAddr::from((ip, port));
                match TcpListener::bind(addr).await {
                    Ok(listener) => {
                        info!("TailConnector HTTP server listening on http://{addr}");
                        active_bind = Some((ip, port));
                        let router = build_router(Arc::clone(&state));
                        server_task = Some(tokio::spawn(async move {
                            if let Err(err) = axum::serve(
                                listener,
                                router.into_make_service_with_connect_info::<SocketAddr>(),
                            )
                            .await
                            {
                                warn!("HTTP server stopped with error: {err}");
                            }
                        }));
                    }
                    Err(err) => {
                        warn!("failed to bind HTTP server on {addr}: {err}");
                    }
                }
            }
        }

        tokio::select! {
            _ = rebind_rx.recv() => {}
            _ = tokio::time::sleep(Duration::from_secs(5)) => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tailscale::{PeerInfo, SelfInfo};

    struct MockClipTarget {
        applied: Mutex<Vec<String>>,
        applied_images: Mutex<Vec<(String, Vec<u8>)>>,
    }

    impl MockClipTarget {
        fn new() -> Self {
            Self {
                applied: Mutex::new(Vec::new()),
                applied_images: Mutex::new(Vec::new()),
            }
        }
    }

    impl ClipTarget for MockClipTarget {
        fn apply_remote_text(&self, text: String) {
            if let Ok(mut guard) = self.applied.try_lock() {
                guard.push(text);
            }
        }

        fn apply_remote_image(&self, mime: String, bytes: Vec<u8>) {
            if let Ok(mut guard) = self.applied_images.try_lock() {
                guard.push((mime, bytes));
            }
        }
    }

    async fn setup_test_server(token: &str, allow_loopback: bool) -> (SocketAddr, Arc<AppState>, Arc<MockClipTarget>) {
        let mut cfg = Config::default();
        cfg.token = token.to_string();
        let target = Arc::new(MockClipTarget::new());
        let state = Arc::new(AppState::new(cfg, target.clone(), allow_loopback));
        {
            let mut snap = state.snapshot.write().await;
            snap.backend_state = "Running".to_string();
            snap.self_node = Some(SelfInfo {
                id: "win-self".to_string(),
                host_name: "DESKTOP-TEST".to_string(),
                user_id: 42,
                ipv4: Some(Ipv4Addr::new(100, 64, 0, 1)),
            });
            snap.peers = vec![PeerInfo {
                id: "android-peer".to_string(),
                host_name: "lenovo-tb522fu".to_string(),
                os: "android".to_string(),
                user_id: 42,
                online: true,
                ipv4: Some(Ipv4Addr::new(100, 64, 0, 2)),
            }];
        }

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let router = build_router(Arc::clone(&state));
        tokio::spawn(async move {
            axum::serve(
                listener,
                router.into_make_service_with_connect_info::<SocketAddr>(),
            )
            .await
            .unwrap();
        });
        (addr, state, target)
    }

    #[tokio::test]
    async fn rejects_non_peer_ip_when_loopback_disallowed() {
        let (addr, _state, _target) = setup_test_server("", false).await;
        let client = reqwest::Client::new();
        let resp = client.get(format!("http://{addr}/v1/info")).send().await.unwrap();
        assert_eq!(resp.status(), reqwest::StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn enforces_bearer_token_and_applies_dedup_clipboard() {
        let (addr, _state, target) = setup_test_server("top-secret", true).await;
        let client = reqwest::Client::new();

        // Missing token -> 401
        let unauth = client.get(format!("http://{addr}/v1/info")).send().await.unwrap();
        assert_eq!(unauth.status(), reqwest::StatusCode::UNAUTHORIZED);

        // Valid token -> 200 info
        let info: DeviceInfo = client
            .get(format!("http://{addr}/v1/info"))
            .bearer_auth("top-secret")
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(info.device_id, "win-self");
        assert_eq!(info.os, "windows");

        // Latest before any post -> 204
        let empty = client
            .get(format!("http://{addr}/v1/clipboard/latest"))
            .bearer_auth("top-secret")
            .send()
            .await
            .unwrap();
        assert_eq!(empty.status(), reqwest::StatusCode::NO_CONTENT);

        // Post clipboard -> applied
        let payload = ClipboardPayload::new_text(
            "android-peer".to_string(),
            "lenovo-tb522fu".to_string(),
            "hello tailnet".to_string(),
            1733292000000,
        );
        let res1: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard"))
            .bearer_auth("top-secret")
            .json(&payload)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(res1.status, "applied");

        // Duplicate post -> ignored
        let res2: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard"))
            .bearer_auth("top-secret")
            .json(&payload)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(res2.status, "ignored");
        assert_eq!(res2.reason.as_deref(), Some("duplicate"));

        // Latest returns posted payload
        let latest: ClipboardPayload = client
            .get(format!("http://{addr}/v1/clipboard/latest"))
            .bearer_auth("top-secret")
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(latest.text, "hello tailnet");
        assert_eq!(target.applied.lock().await.as_slice(), &["hello tailnet"]);
    }

    #[tokio::test]
    async fn handles_clipboard_image_upload_dedup_and_latest() {
        let (addr, state, target) = setup_test_server("top-secret", true).await;
        let client = reqwest::Client::new();

        // Empty latest -> 204
        let empty = client
            .get(format!("http://{addr}/v1/clipboard/image/latest"))
            .bearer_auth("top-secret")
            .send()
            .await
            .unwrap();
        assert_eq!(empty.status(), reqwest::StatusCode::NO_CONTENT);

        let png_bytes = vec![0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4];
        let sha = sha256_hex_bytes(&png_bytes);

        // SHA mismatch -> 400
        let bad_sha = client
            .post(format!("http://{addr}/v1/clipboard/image"))
            .bearer_auth("top-secret")
            .header(header::CONTENT_TYPE, "image/png")
            .header(HEADER_EVENT_ID, "evt-1")
            .header(HEADER_ORIGIN_DEVICE_ID, "android-peer")
            .header(HEADER_ORIGIN_DEVICE_NAME, "My%20Phone")
            .header(HEADER_TIMESTAMP_MS, "1733292000000")
            .header(HEADER_SHA256, "0000")
            .body(png_bytes.clone())
            .send()
            .await
            .unwrap();
        assert_eq!(bad_sha.status(), reqwest::StatusCode::BAD_REQUEST);

        // Valid upload -> applied
        let res1: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard/image"))
            .bearer_auth("top-secret")
            .header(header::CONTENT_TYPE, "image/png")
            .header(HEADER_EVENT_ID, "evt-1")
            .header(HEADER_ORIGIN_DEVICE_ID, "android-peer")
            .header(HEADER_ORIGIN_DEVICE_NAME, "My%20Phone")
            .header(HEADER_TIMESTAMP_MS, "1733292000000")
            .header(HEADER_SHA256, &sha)
            .body(png_bytes.clone())
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(res1.status, "applied");

        // Duplicate -> ignored
        let res2: ClipboardResponse = client
            .post(format!("http://{addr}/v1/clipboard/image"))
            .bearer_auth("top-secret")
            .header(header::CONTENT_TYPE, "image/png")
            .header(HEADER_EVENT_ID, "evt-2")
            .header(HEADER_ORIGIN_DEVICE_ID, "android-peer")
            .header(HEADER_ORIGIN_DEVICE_NAME, "My%20Phone")
            .header(HEADER_TIMESTAMP_MS, "1733292001000")
            .header(HEADER_SHA256, &sha)
            .body(png_bytes.clone())
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(res2.status, "ignored");
        assert_eq!(res2.reason.as_deref(), Some("duplicate"));

        // Oversized -> 413
        {
            state.config.write().await.max_image_bytes = 4;
        }
        let too_big = client
            .post(format!("http://{addr}/v1/clipboard/image"))
            .bearer_auth("top-secret")
            .header(header::CONTENT_TYPE, "image/png")
            .header(HEADER_SHA256, &sha)
            .body(png_bytes.clone())
            .send()
            .await
            .unwrap();
        assert_eq!(too_big.status(), reqwest::StatusCode::PAYLOAD_TOO_LARGE);

        // Latest returns uploaded image
        let latest = client
            .get(format!("http://{addr}/v1/clipboard/image/latest"))
            .bearer_auth("top-secret")
            .send()
            .await
            .unwrap();
        assert_eq!(latest.status(), reqwest::StatusCode::OK);
        assert_eq!(
            latest.headers().get(HEADER_SHA256).unwrap().to_str().unwrap(),
            sha
        );
        assert_eq!(latest.bytes().await.unwrap().as_ref(), png_bytes.as_slice());

        let imgs = target.applied_images.lock().await;
        assert_eq!(imgs.len(), 1);
        assert_eq!(imgs[0].0, "image/png");
        assert_eq!(imgs[0].1, png_bytes);
    }
}
