use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

pub const PROTOCOL_VERSION: u32 = 1;
pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const CONTENT_TYPE_TEXT: &str = "text/plain";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DeviceInfo {
    pub protocol_version: u32,
    pub device_id: String,
    pub device_name: String,
    pub os: String,
    pub app_version: String,
    pub capabilities: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipboardPayload {
    pub event_id: String,
    pub origin_device_id: String,
    pub origin_device_name: String,
    pub timestamp_ms: u64,
    pub content_type: String,
    pub sha256: String,
    pub text: String,
}

impl ClipboardPayload {
    pub fn new_text(origin_device_id: String, origin_device_name: String, text: String, timestamp_ms: u64) -> Self {
        let hash = sha256_hex(&text);
        Self {
            event_id: Uuid::new_v4().to_string(),
            origin_device_id,
            origin_device_name,
            timestamp_ms,
            content_type: CONTENT_TYPE_TEXT.to_string(),
            sha256: hash,
            text,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipboardResponse {
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

impl ClipboardResponse {
    pub fn applied() -> Self {
        Self {
            status: "applied".to_string(),
            reason: None,
        }
    }

    pub fn ignored(reason: &str) -> Self {
        Self {
            status: "ignored".to_string(),
            reason: Some(reason.to_string()),
        }
    }
}

/// Computes lowercase hex SHA-256 of UTF-8 text.
pub fn sha256_hex(text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(text.as_bytes());
    hex::encode(hasher.finalize())
}

/// Constant-time string comparison for bearer tokens.
pub fn constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let max_len = ab.len().max(bb.len());
    let mut diff = ab.len() ^ bb.len();
    for i in 0..max_len {
        let x = ab.get(i).copied().unwrap_or(0);
        let y = bb.get(i).copied().unwrap_or(0);
        diff |= (x ^ y) as usize;
    }
    diff == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sha256_matches_known_vector() {
        assert_eq!(
            sha256_hex("hello"),
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        );
    }

    #[test]
    fn constant_time_eq_works() {
        assert!(constant_time_eq("secret-token", "secret-token"));
        assert!(!constant_time_eq("secret-token", "secret-tokem"));
        assert!(!constant_time_eq("short", "longer-token"));
        assert!(constant_time_eq("", ""));
    }
}
