#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod autostart;
mod clipboard_win;
mod config;
mod protocol;
mod sync;
mod tailscale;
mod tray;

use crate::clipboard_win::{ClipboardWindow, LocalWinClip, RemoteClipApplier};
use crate::config::{default_app_dir, default_config_path, load_or_create_at, save_at};
use crate::sync::{
    clear_peer_backoff, run_http_server_supervisor, run_local_clipboard_broadcaster, AppState,
};
use crate::tailscale::query_status_blocking;
use crate::tray::{create_tray, make_icon};
use std::fs::OpenOptions;
use std::os::windows::process::CommandExt;
use std::process::Command;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::mpsc;
use tracing::{error, info, warn};
use tracing_subscriber::EnvFilter;
use tray_icon::menu::MenuEvent;
use windows_sys::Win32::UI::WindowsAndMessaging::{
    DispatchMessageW, GetMessageW, KillTimer, PostQuitMessage, SetTimer, TranslateMessage, MSG,
    WM_TIMER,
};

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

fn init_logging() {
    let app_dir = default_app_dir();
    let _ = std::fs::create_dir_all(&app_dir);
    let log_path = app_dir.join("tailconnector.log");
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));

    if let Ok(file) = OpenOptions::new().create(true).append(true).open(&log_path) {
        tracing_subscriber::fmt()
            .with_env_filter(filter)
            .with_ansi(false)
            .with_writer(std::sync::Mutex::new(file))
            .init();
    } else {
        tracing_subscriber::fmt().with_env_filter(filter).init();
    }
}

fn main() {
    init_logging();
    info!("starting TailConnector Windows daemon");

    let cfg_path = default_config_path();
    let cfg = match load_or_create_at(&cfg_path) {
        Ok(c) => c,
        Err(err) => {
            error!("config load failed ({err}), using defaults");
            config::Config::default()
        }
    };

    let applier = Arc::new(RemoteClipApplier::new());
    let state = Arc::new(AppState::new(cfg.clone(), applier.clone(), false));

    let (local_clip_tx, local_clip_rx) = mpsc::unbounded_channel::<LocalWinClip>();
    let (refresh_tx, mut refresh_rx) = mpsc::unbounded_channel::<()>();
    let (rebind_tx, rebind_rx) = mpsc::unbounded_channel::<()>();

    let _clipboard_window = match ClipboardWindow::create(
        applier,
        Arc::clone(&state.respect_sensitive),
        local_clip_tx,
    ) {
        Ok(w) => w,
        Err(err) => {
            error!("failed to initialize clipboard listener window: {err}");
            return;
        }
    };

    let tray_handles = match create_tray(cfg.sync_enabled, autostart::is_enabled()) {
        Ok(t) => t,
        Err(err) => {
            error!("failed to create system tray icon: {err}");
            return;
        }
    };

    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("tokio runtime");

    // Tailscale status poller
    {
        let state = Arc::clone(&state);
        let rebind_tx = rebind_tx.clone();
        rt.spawn(async move {
            loop {
                match tokio::task::spawn_blocking(query_status_blocking).await {
                    Ok(Ok(snapshot)) => {
                        let prev_ip = state
                            .snapshot
                            .read()
                            .await
                            .self_node
                            .as_ref()
                            .and_then(|s| s.ipv4);
                        let new_ip = snapshot.self_node.as_ref().and_then(|s| s.ipv4);
                        *state.snapshot.write().await = snapshot;
                        if prev_ip != new_ip {
                            let _ = rebind_tx.send(());
                        }
                    }
                    Ok(Err(err)) => warn!("tailscale status query failed: {err}"),
                    Err(err) => warn!("tailscale status join error: {err}"),
                }

                tokio::select! {
                    _ = refresh_rx.recv() => {
                        clear_peer_backoff(&state).await;
                    }
                    _ = tokio::time::sleep(Duration::from_secs(15)) => {}
                }
            }
        });
    }

    // HTTP server supervisor + local clipboard broadcaster
    rt.spawn(run_http_server_supervisor(Arc::clone(&state), rebind_rx));
    rt.spawn(run_local_clipboard_broadcaster(Arc::clone(&state), local_clip_rx));

    let tray = tray_handles.tray;
    let status_item = tray_handles.status_item;
    let sync_item = tray_handles.sync_item;
    let autostart_item = tray_handles.autostart_item;
    let refresh_id = tray_handles.refresh_id;
    let open_config_id = tray_handles.open_config_id;
    let quit_id = tray_handles.quit_id;
    let sync_id = sync_item.id().clone();
    let autostart_id = autostart_item.id().clone();

    let menu_rx = MenuEvent::receiver();
    let mut last_tick = std::time::Instant::now() - Duration::from_secs(10);

    // Win32 message loop on main thread handles clipboard events, tray icon, and 250ms timer
    unsafe {
        let timer_id = SetTimer(std::ptr::null_mut(), 0, 250, None);
        let mut msg: MSG = std::mem::zeroed();
        while GetMessageW(&mut msg, std::ptr::null_mut(), 0, 0) > 0 {
            if msg.message == WM_TIMER {
                if !msg.hwnd.is_null() {
                    // Window timer on this thread (tray-icon's 15ms hover tracker). This loop never
                    // dispatches WM_TIMER, so its owner cannot stop it; kill it or it fires forever.
                    KillTimer(msg.hwnd, msg.wParam);
                    continue;
                }
                while let Ok(event) = menu_rx.try_recv() {
                    if event.id == quit_id {
                        PostQuitMessage(0);
                    } else if event.id == sync_id {
                        let enabled = sync_item.is_checked();
                        state.sync_enabled.store(enabled, Ordering::Relaxed);
                        let _ = tray.set_icon(Some(make_icon(enabled)));
                        let state_c = Arc::clone(&state);
                        let path_c = cfg_path.clone();
                        rt.spawn(async move {
                            let mut cfg_w = state_c.config.write().await;
                            cfg_w.sync_enabled = enabled;
                            let _ = save_at(&path_c, &cfg_w);
                        });
                    } else if event.id == refresh_id {
                        let _ = refresh_tx.send(());
                    } else if event.id == open_config_id {
                        let dir = default_app_dir();
                        let _ = std::fs::create_dir_all(&dir);
                        let _ = Command::new("explorer.exe")
                            .arg(dir)
                            .creation_flags(CREATE_NO_WINDOW)
                            .spawn();
                    } else if event.id == autostart_id {
                        let want = autostart_item.is_checked();
                        if let Err(err) = autostart::set_enabled(want) {
                            warn!("failed to toggle autostart: {err}");
                            autostart_item.set_checked(!want);
                        }
                    }
                }

                if last_tick.elapsed() >= Duration::from_secs(2) {
                    last_tick = std::time::Instant::now();
                    let summary = rt.block_on(async {
                        let cfg = state.config.read().await;
                        let snap = state.snapshot.read().await;
                        let sync_on = state.sync_enabled.load(Ordering::Relaxed);
                        let ip_str = snap
                            .self_node
                            .as_ref()
                            .and_then(|s| s.ipv4)
                            .map(|ip| ip.to_string())
                            .unwrap_or_else(|| "Tailscale offline".to_string());
                        let peer_count = snap.filter_sync_targets(&cfg).len();
                        let state_label = if sync_on { "Sync ON" } else { "Paused" };
                        format!("{state_label} | {ip_str}:{} | {peer_count} peers", cfg.port)
                    });
                    status_item.set_text(summary);
                }
                continue;
            }
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        if timer_id != 0 {
            KillTimer(std::ptr::null_mut(), timer_id);
        }
    }

    info!("TailConnector Windows daemon exiting");
}
