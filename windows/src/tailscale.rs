use crate::config::Config;
use serde::Deserialize;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr};
use std::os::windows::process::CommandExt;
use std::path::Path;
use std::process::Command;

const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const TAILSCALE_FALLBACK_PATH: &str = r"C:\Program Files\Tailscale\tailscale.exe";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelfInfo {
    pub id: String,
    pub host_name: String,
    pub user_id: i64,
    pub ipv4: Option<Ipv4Addr>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PeerInfo {
    pub id: String,
    pub host_name: String,
    pub os: String,
    pub user_id: i64,
    pub online: bool,
    pub ipv4: Option<Ipv4Addr>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TailscaleSnapshot {
    pub backend_state: String,
    pub self_node: Option<SelfInfo>,
    pub peers: Vec<PeerInfo>,
}

impl TailscaleSnapshot {
    /// Checks whether the incoming IPv4 belongs to a peer owned by the same Tailnet UserID.
    pub fn is_authorized_peer_ip(&self, ip: IpAddr, allow_loopback: bool) -> bool {
        if allow_loopback && ip.is_loopback() {
            return true;
        }
        let IpAddr::V4(v4) = ip else {
            return false;
        };
        let Some(self_node) = &self.self_node else {
            return false;
        };
        self.peers
            .iter()
            .any(|p| p.user_id == self_node.user_id && p.ipv4 == Some(v4))
    }

    /// Returns online peers owned by the same user after applying allow/ignore filters.
    pub fn filter_sync_targets(&self, config: &Config) -> Vec<PeerInfo> {
        let Some(self_node) = &self.self_node else {
            return Vec::new();
        };
        self.peers
            .iter()
            .filter(|peer| {
                peer.online
                    && peer.user_id == self_node.user_id
                    && peer.ipv4.is_some()
                    && peer_allowed(peer, config)
            })
            .cloned()
            .collect()
    }
}

fn peer_allowed(peer: &PeerInfo, config: &Config) -> bool {
    let matches_entry = |list: &[String]| {
        list.iter().any(|entry| {
            entry.eq_ignore_ascii_case(&peer.id) || entry.eq_ignore_ascii_case(&peer.host_name)
        })
    };
    if !config.allow_devices.is_empty() && !matches_entry(&config.allow_devices) {
        return false;
    }
    if matches_entry(&config.ignore_devices) {
        return false;
    }
    true
}

#[derive(Debug, Deserialize)]
struct RawStatus {
    #[serde(rename = "BackendState", default)]
    backend_state: String,
    #[serde(rename = "Self")]
    self_node: Option<RawNode>,
    #[serde(rename = "Peer", default)]
    peer: HashMap<String, RawNode>,
}

#[derive(Debug, Deserialize)]
struct RawNode {
    #[serde(rename = "ID", default)]
    id: String,
    #[serde(rename = "HostName", default)]
    host_name: String,
    #[serde(rename = "OS", default)]
    os: String,
    #[serde(rename = "UserID", default)]
    user_id: i64,
    #[serde(rename = "TailscaleIPs", default)]
    tailscale_ips: Vec<String>,
    #[serde(rename = "Online", default)]
    online: bool,
}

fn first_ipv4(ips: &[String]) -> Option<Ipv4Addr> {
    ips.iter().find_map(|s| s.parse::<Ipv4Addr>().ok())
}

pub fn parse_status_json(raw: &str) -> Result<TailscaleSnapshot, String> {
    let parsed: RawStatus =
        serde_json::from_str(raw).map_err(|e| format!("failed to parse tailscale status json: {e}"))?;

    let self_node = parsed.self_node.map(|n| SelfInfo {
        id: n.id,
        host_name: n.host_name,
        user_id: n.user_id,
        ipv4: first_ipv4(&n.tailscale_ips),
    });

    let peers = parsed
        .peer
        .into_values()
        .map(|n| PeerInfo {
            id: n.id,
            host_name: n.host_name,
            os: n.os,
            user_id: n.user_id,
            online: n.online,
            ipv4: first_ipv4(&n.tailscale_ips),
        })
        .collect();

    Ok(TailscaleSnapshot {
        backend_state: parsed.backend_state,
        self_node,
        peers,
    })
}

fn find_tailscale_exe() -> &'static str {
    if Path::new(TAILSCALE_FALLBACK_PATH).exists() {
        // Prefer PATH first if available, else fallback; Command::new("tailscale") checks PATH.
        // We try "tailscale" first at runtime and fall back if NotFound.
    }
    "tailscale"
}

pub fn query_status_blocking() -> Result<TailscaleSnapshot, String> {
    let exe = find_tailscale_exe();
    let output = match Command::new(exe)
        .args(["status", "--json"])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
    {
        Ok(out) => out,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound && Path::new(TAILSCALE_FALLBACK_PATH).exists() => {
            Command::new(TAILSCALE_FALLBACK_PATH)
                .args(["status", "--json"])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
                .map_err(|e| format!("failed to execute tailscale.exe: {e}"))?
        }
        Err(err) => return Err(format!("failed to execute tailscale: {err}")),
    };

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("tailscale status failed ({}): {}", output.status, stderr.trim()));
    }

    let stdout = String::from_utf8(output.stdout)
        .map_err(|e| format!("tailscale status output is not valid UTF-8: {e}"))?;
    parse_status_json(&stdout)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE_JSON: &str = r#"{
      "BackendState": "Running",
      "Self": {
        "ID": "nrwmzDS4MF11CNTRL",
        "HostName": "DESKTOP-JFRDKVR",
        "OS": "windows",
        "UserID": 934588759259719,
        "TailscaleIPs": ["100.102.238.116", "fd7a:115c:a1e0::1"],
        "Online": true
      },
      "Peer": {
        "nodekey:1": {
          "ID": "nLN8jc1Jj221CNTRL",
          "HostName": "lenovo-tb522fu",
          "OS": "android",
          "UserID": 934588759259719,
          "TailscaleIPs": ["100.108.80.84", "fd7a:115c:a1e0::2"],
          "Online": true
        },
        "nodekey:2": {
          "ID": "nP6vsvVCA921CNTRL",
          "HostName": "armbian-router",
          "OS": "linux",
          "UserID": 934588759259719,
          "TailscaleIPs": ["100.81.69.82"],
          "Online": true
        },
        "nodekey:3": {
          "ID": "nOffline",
          "HostName": "oneplus-13",
          "OS": "android",
          "UserID": 934588759259719,
          "TailscaleIPs": ["100.113.112.126"],
          "Online": false
        },
        "nodekey:4": {
          "ID": "nForeign",
          "HostName": "friend-pc",
          "OS": "windows",
          "UserID": 111111111,
          "TailscaleIPs": ["100.99.99.99"],
          "Online": true
        }
      }
    }"#;

    #[test]
    fn parses_status_and_filters_peers() {
        let snap = parse_status_json(SAMPLE_JSON).expect("valid json");
        let self_node = snap.self_node.as_ref().unwrap();
        assert_eq!(self_node.id, "nrwmzDS4MF11CNTRL");
        assert_eq!(self_node.ipv4, Some(Ipv4Addr::new(100, 102, 238, 116)));

        assert!(snap.is_authorized_peer_ip(IpAddr::V4(Ipv4Addr::new(100, 108, 80, 84)), false));
        assert!(!snap.is_authorized_peer_ip(IpAddr::V4(Ipv4Addr::new(100, 99, 99, 99)), false));
        assert!(!snap.is_authorized_peer_ip(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)), false));
        assert!(snap.is_authorized_peer_ip(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)), true));

        let mut cfg = Config::default();
        let targets = snap.filter_sync_targets(&cfg);
        assert_eq!(targets.len(), 2);

        cfg.ignore_devices = vec!["armbian-router".to_string()];
        let filtered = snap.filter_sync_targets(&cfg);
        assert_eq!(filtered.len(), 1);
        assert_eq!(filtered[0].host_name, "lenovo-tb522fu");
    }
}
