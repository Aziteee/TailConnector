use crate::proc_uid::{is_authorized_ipc_uid, lookup_loopback_peer_uid};
use crate::sync::{broadcast_text, DaemonState};
use serde::Deserialize;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;
use tracing::{info, warn};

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
                    Ok(HookMessage::Hello) => {}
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
