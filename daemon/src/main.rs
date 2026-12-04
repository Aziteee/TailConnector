mod config;
mod control_uds;
mod ipc_hook;
mod proc_uid;
mod protocol;
mod sync;
mod tailscale_uds;

use crate::config::{config_path, load_or_create_at};
use crate::control_uds::run_control_uds_server;
use crate::ipc_hook::{run_image_handoff_server, run_ipc_hook_server};
use crate::protocol::APP_VERSION;
use crate::sync::{run_http_server_supervisor, DaemonState};
use std::path::PathBuf;
use std::sync::Arc;
use tokio::net::TcpListener;
use tokio::sync::mpsc;
use tracing::{error, info, warn};
use tracing_subscriber::EnvFilter;

const DEFAULT_DATA_DIR: &str = "/data/adb/tailconnectord";

fn parse_data_dir() -> PathBuf {
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--version" | "-V" => {
                println!("tailconnectord {APP_VERSION}");
                std::process::exit(0);
            }
            "--help" | "-h" => {
                println!("tailconnectord {APP_VERSION}\nUsage: tailconnectord [--data-dir <path>]");
                std::process::exit(0);
            }
            "--data-dir" => {
                if let Some(p) = args.next() {
                    return PathBuf::from(p);
                }
            }
            _ => {}
        }
    }
    PathBuf::from(DEFAULT_DATA_DIR)
}

#[tokio::main]
async fn main() {
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_ansi(false)
        .init();

    let data_dir = parse_data_dir();
    info!("starting tailconnectord {APP_VERSION} (data_dir={})", data_dir.display());

    let cfg = match load_or_create_at(&config_path(&data_dir)) {
        Ok(c) => c,
        Err(err) => {
            error!("config load failed ({err}), using defaults");
            config::DaemonConfig::default()
        }
    };

    let (rebind_tx, rebind_rx) = mpsc::unbounded_channel();
    let state = Arc::new(DaemonState::new(data_dir.clone(), cfg, rebind_tx, false));

    match TcpListener::bind("127.0.0.1:0").await {
        Ok(handoff_listener) => {
            if let Ok(addr) = handoff_listener.local_addr() {
                *state.handoff_port.write().await = addr.port();
                info!("image handoff server listening on http://{addr}");
            }
            tokio::spawn(run_image_handoff_server(Arc::clone(&state), handoff_listener));
        }
        Err(err) => {
            warn!("failed to bind loopback image handoff server: {err}");
        }
    }

    tokio::spawn(run_ipc_hook_server(Arc::clone(&state), false));
    tokio::spawn(run_control_uds_server(Arc::clone(&state)));
    tokio::spawn(run_http_server_supervisor(Arc::clone(&state), rebind_rx));

    wait_for_shutdown_signal().await;

    let sock_path = data_dir.join("run").join("control.sock");
    let _ = std::fs::remove_file(sock_path);
    info!("tailconnectord stopped cleanly");
}

#[cfg(unix)]
async fn wait_for_shutdown_signal() {
    use tokio::signal::unix::{signal, SignalKind};
    let mut sigterm = signal(SignalKind::terminate()).expect("SIGTERM handler");
    tokio::select! {
        _ = tokio::signal::ctrl_c() => {}
        _ = sigterm.recv() => {}
    }
}

#[cfg(not(unix))]
async fn wait_for_shutdown_signal() {
    let _ = tokio::signal::ctrl_c().await;
}
