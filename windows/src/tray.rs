use tray_icon::menu::{CheckMenuItem, Menu, MenuId, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIcon, TrayIconBuilder};

pub struct TrayHandles {
    pub tray: TrayIcon,
    pub status_item: MenuItem,
    pub sync_item: CheckMenuItem,
    pub refresh_id: MenuId,
    pub open_config_id: MenuId,
    pub autostart_item: CheckMenuItem,
    pub quit_id: MenuId,
}

pub fn make_icon(active: bool) -> Icon {
    let size = 32usize;
    let mut rgba = vec![0u8; size * size * 4];
    let (r, g, b) = if active { (20u8, 168u8, 158u8) } else { (128u8, 134u8, 139u8) };

    for y in 0..size {
        for x in 0..size {
            let dx = x as f32 - 15.5;
            let dy = y as f32 - 15.5;
            let dist = (dx * dx + dy * dy).sqrt();
            let idx = (y * size + x) * 4;
            if dist <= 14.0 {
                // Inner white "T" / link glyph
                let is_glyph = (y >= 8 && y <= 11 && x >= 8 && x <= 23)
                    || (x >= 14 && x <= 17 && y >= 11 && y <= 23);
                if is_glyph {
                    rgba[idx] = 255;
                    rgba[idx + 1] = 255;
                    rgba[idx + 2] = 255;
                    rgba[idx + 3] = 255;
                } else {
                    rgba[idx] = r;
                    rgba[idx + 1] = g;
                    rgba[idx + 2] = b;
                    rgba[idx + 3] = 255;
                }
            }
        }
    }
    Icon::from_rgba(rgba, size as u32, size as u32).expect("valid tray RGBA icon")
}

pub fn create_tray(sync_enabled: bool, autostart_enabled: bool) -> Result<TrayHandles, String> {
    let menu = Menu::new();
    let status_item = MenuItem::new("TailConnector: Initializing...", false, None);
    let sync_item = CheckMenuItem::new("Enable Clipboard Sync", true, sync_enabled, None);
    let refresh_item = MenuItem::new("Refresh Peers", true, None);
    let open_config_item = MenuItem::new("Open Config Folder", true, None);
    let autostart_item = CheckMenuItem::new("Start with Windows", true, autostart_enabled, None);
    let quit_item = MenuItem::new("Quit", true, None);

    menu.append(&status_item).map_err(|e| e.to_string())?;
    menu.append(&PredefinedMenuItem::separator()).map_err(|e| e.to_string())?;
    menu.append(&sync_item).map_err(|e| e.to_string())?;
    menu.append(&refresh_item).map_err(|e| e.to_string())?;
    menu.append(&open_config_item).map_err(|e| e.to_string())?;
    menu.append(&autostart_item).map_err(|e| e.to_string())?;
    menu.append(&PredefinedMenuItem::separator()).map_err(|e| e.to_string())?;
    menu.append(&quit_item).map_err(|e| e.to_string())?;

    let tray = TrayIconBuilder::new()
        .with_menu(Box::new(menu))
        .with_tooltip("TailConnector - Clipboard Sync")
        .with_icon(make_icon(sync_enabled))
        .build()
        .map_err(|e| format!("failed to build tray icon: {e}"))?;

    Ok(TrayHandles {
        tray,
        status_item,
        sync_item,
        refresh_id: refresh_item.id().clone(),
        open_config_id: open_config_item.id().clone(),
        autostart_item,
        quit_id: quit_item.id().clone(),
    })
}
