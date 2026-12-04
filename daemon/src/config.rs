use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

pub const DEFAULT_PORT: u16 = 19876;
pub const DEFAULT_IPC_PORT: u16 = 19877;
pub const DEFAULT_MAX_TEXT_BYTES: usize = 1_048_576;
pub const DEFAULT_MAX_IMAGE_BYTES: usize = 15_728_640;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct DaemonConfig {
    pub port: u16,
    pub ipc_port: u16,
    pub token: String,
    pub sync_enabled: bool,
    pub respect_sensitive: bool,
    pub max_text_bytes: usize,
    pub max_image_bytes: usize,
    pub tailscale_socket: String,
    pub ignored_devices: Vec<String>,
}

impl Default for DaemonConfig {
    fn default() -> Self {
        Self {
            port: DEFAULT_PORT,
            ipc_port: DEFAULT_IPC_PORT,
            token: String::new(),
            sync_enabled: true,
            respect_sensitive: true,
            max_text_bytes: DEFAULT_MAX_TEXT_BYTES,
            max_image_bytes: DEFAULT_MAX_IMAGE_BYTES,
            tailscale_socket: String::new(),
            ignored_devices: Vec::new(),
        }
    }
}

pub fn config_path(data_dir: &Path) -> PathBuf {
    data_dir.join("config.toml")
}

pub fn load_or_create_at(path: &Path) -> Result<DaemonConfig, String> {
    if path.exists() {
        let raw = fs::read_to_string(path)
            .map_err(|e| format!("failed to read config {}: {e}", path.display()))?;
        let cfg: DaemonConfig = toml::from_str(&raw)
            .map_err(|e| format!("failed to parse config {}: {e}", path.display()))?;
        Ok(cfg)
    } else {
        let cfg = DaemonConfig::default();
        save_at(path, &cfg)?;
        Ok(cfg)
    }
}

pub fn save_at(path: &Path, cfg: &DaemonConfig) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("failed to create config dir {}: {e}", parent.display()))?;
    }
    let body = toml::to_string_pretty(cfg)
        .map_err(|e| format!("failed to serialize config: {e}"))?;
    fs::write(path, body)
        .map_err(|e| format!("failed to write config {}: {e}", path.display()))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn daemon_config_roundtrip() {
        let dir = std::env::temp_dir().join(format!("tc_daemon_cfg_{}", uuid::Uuid::new_v4()));
        let path = config_path(&dir);

        let initial = load_or_create_at(&path).expect("should create default config");
        assert_eq!(initial, DaemonConfig::default());

        let updated = DaemonConfig {
            port: 22222,
            ipc_port: 22223,
            token: "secret".to_string(),
            sync_enabled: false,
            respect_sensitive: false,
            max_text_bytes: 4096,
            max_image_bytes: 8_388_608,
            tailscale_socket: "/data/adb/shellscaled/run/tailscaled.sock".to_string(),
            ignored_devices: vec!["armbian-router".to_string()],
        };
        save_at(&path, &updated).expect("save");
        let reloaded = load_or_create_at(&path).expect("reload");
        assert_eq!(reloaded, updated);
        let _ = fs::remove_dir_all(&dir);
    }
}
