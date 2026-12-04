use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

pub const DEFAULT_PORT: u16 = 19876;
pub const DEFAULT_MAX_TEXT_BYTES: usize = 1_048_576;
pub const DEFAULT_MAX_IMAGE_BYTES: usize = 15_728_640;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct Config {
    pub port: u16,
    pub token: String,
    pub max_text_bytes: usize,
    pub max_image_bytes: usize,
    pub respect_sensitive: bool,
    pub sync_enabled: bool,
    pub allow_devices: Vec<String>,
    pub ignore_devices: Vec<String>,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            port: DEFAULT_PORT,
            token: String::new(),
            max_text_bytes: DEFAULT_MAX_TEXT_BYTES,
            max_image_bytes: DEFAULT_MAX_IMAGE_BYTES,
            respect_sensitive: true,
            sync_enabled: true,
            allow_devices: Vec::new(),
            ignore_devices: Vec::new(),
        }
    }
}

pub fn default_app_dir() -> PathBuf {
    if let Some(appdata) = std::env::var_os("APPDATA") {
        PathBuf::from(appdata).join("TailConnector")
    } else {
        PathBuf::from(".").join("TailConnector")
    }
}

pub fn default_config_path() -> PathBuf {
    default_app_dir().join("config.toml")
}

pub fn load_or_create_at(path: &Path) -> Result<Config, String> {
    if path.exists() {
        let raw = fs::read_to_string(path)
            .map_err(|e| format!("failed to read config {}: {e}", path.display()))?;
        let cfg: Config = toml::from_str(&raw)
            .map_err(|e| format!("failed to parse config {}: {e}", path.display()))?;
        Ok(cfg)
    } else {
        let cfg = Config::default();
        save_at(path, &cfg)?;
        Ok(cfg)
    }
}

pub fn save_at(path: &Path, cfg: &Config) -> Result<(), String> {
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
    fn config_roundtrip_creates_and_loads() {
        let dir = std::env::temp_dir().join(format!("tc_cfg_test_{}", uuid::Uuid::new_v4()));
        let path = dir.join("config.toml");

        let created = load_or_create_at(&path).expect("should create default config");
        assert_eq!(created, Config::default());
        assert!(path.exists());

        let custom = Config {
            port: 21000,
            token: "abc123".to_string(),
            max_text_bytes: 2048,
            max_image_bytes: 8_388_608,
            respect_sensitive: false,
            sync_enabled: false,
            allow_devices: vec!["lenovo-tb522fu".to_string()],
            ignore_devices: vec!["armbian-router".to_string()],
        };
        save_at(&path, &custom).expect("should save custom config");

        let loaded = load_or_create_at(&path).expect("should reload custom config");
        assert_eq!(loaded, custom);

        let _ = fs::remove_dir_all(&dir);
    }
}
