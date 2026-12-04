use crate::config::DaemonConfig;
use serde::Deserialize;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr};
use std::path::Path;

pub const DEFAULT_SOCKET_PATHS: &[&str] = &[
    "/data/adb/shellscaled/run/tailscaled.sock",
    "/data/adb/tailscale/run/tailscaled.sock",
    "/data/adb/tailscale/tmp/tailscaled.sock",
    "/var/run/tailscale/tailscaled.sock",
];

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

    pub fn same_user_peers(&self) -> Vec<PeerInfo> {
        let Some(self_node) = &self.self_node else {
            return Vec::new();
        };
        self.peers
            .iter()
            .filter(|p| p.user_id == self_node.user_id)
            .cloned()
            .collect()
    }

    pub fn filter_sync_targets(&self, config: &DaemonConfig) -> Vec<PeerInfo> {
        let Some(self_node) = &self.self_node else {
            return Vec::new();
        };
        self.peers
            .iter()
            .filter(|peer| {
                peer.online
                    && peer.user_id == self_node.user_id
                    && peer.ipv4.is_some()
                    && !is_ignored(peer, config)
            })
            .cloned()
            .collect()
    }
}

fn is_ignored(peer: &PeerInfo, config: &DaemonConfig) -> bool {
    config.ignored_devices.iter().any(|entry| {
        entry.eq_ignore_ascii_case(&peer.id) || entry.eq_ignore_ascii_case(&peer.host_name)
    })
}

#[derive(Debug, Deserialize)]
struct RawStatus {
    #[serde(rename = "BackendState", default)]
    backend_state: String,
    #[serde(rename = "TailscaleIPs", default)]
    tailscale_ips: Vec<String>,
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
        serde_json::from_str(raw).map_err(|e| format!("failed to parse status json: {e}"))?;
    let fallback_ips = parsed.tailscale_ips;
    let self_node = parsed.self_node.map(|n| SelfInfo {
        id: n.id,
        host_name: n.host_name,
        user_id: n.user_id,
        ipv4: first_ipv4(&n.tailscale_ips).or_else(|| first_ipv4(&fallback_ips)),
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

pub fn detect_socket_path(custom: &str) -> Option<String> {
    if !custom.trim().is_empty() && Path::new(custom.trim()).exists() {
        return Some(custom.trim().to_string());
    }
    DEFAULT_SOCKET_PATHS
        .iter()
        .find(|p| Path::new(p).exists())
        .map(|p| (*p).to_string())
}

/// Parses a complete HTTP/1.1 response supporting `Content-Length`, `Transfer-Encoding: chunked`,
/// and `Connection: close` EOF bodies.
pub fn parse_http_response(raw: &[u8]) -> Result<(u16, Vec<u8>), String> {
    let header_end = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or_else(|| "incomplete HTTP response headers".to_string())?;
    let head = std::str::from_utf8(&raw[..header_end])
        .map_err(|e| format!("invalid UTF-8 HTTP header: {e}"))?;
    let body_raw = &raw[header_end + 4..];

    let mut lines = head.split("\r\n");
    let status_line = lines.next().ok_or_else(|| "missing status line".to_string())?;
    let status_code = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .ok_or_else(|| format!("malformed status line: {status_line}"))?;

    let mut content_length: Option<usize> = None;
    let mut is_chunked = false;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim();
            if key == "content-length" {
                content_length = val.parse::<usize>().ok();
            } else if key == "transfer-encoding" && val.to_ascii_lowercase().contains("chunked") {
                is_chunked = true;
            }
        }
    }

    let decoded = if is_chunked {
        decode_chunked(body_raw)?
    } else if let Some(len) = content_length {
        if body_raw.len() < len {
            return Err(format!("truncated body: expected {len}, got {}", body_raw.len()));
        }
        body_raw[..len].to_vec()
    } else {
        body_raw.to_vec()
    };

    Ok((status_code, decoded))
}

fn decode_chunked(mut data: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    loop {
        let crlf = data
            .windows(2)
            .position(|w| w == b"\r\n")
            .ok_or_else(|| "malformed chunk header".to_string())?;
        let size_line = std::str::from_utf8(&data[..crlf])
            .map_err(|e| format!("invalid chunk size line: {e}"))?;
        let hex_len = size_line.split(';').next().unwrap_or("").trim();
        let chunk_len = usize::from_str_radix(hex_len, 16)
            .map_err(|e| format!("invalid hex chunk size '{hex_len}': {e}"))?;
        data = &data[crlf + 2..];
        if chunk_len == 0 {
            break;
        }
        if data.len() < chunk_len + 2 {
            return Err("truncated chunk payload".to_string());
        }
        out.extend_from_slice(&data[..chunk_len]);
        data = &data[chunk_len + 2..];
    }
    Ok(out)
}

#[cfg(unix)]
pub async fn query_status_uds(socket_path: &str) -> Result<TailscaleSnapshot, String> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::UnixStream;

    let mut stream = UnixStream::connect(socket_path)
        .await
        .map_err(|e| format!("failed to connect to {socket_path}: {e}"))?;

    let req = b"GET /localapi/v0/status HTTP/1.1\r\nHost: local-tailscaled.sock\r\nConnection: close\r\n\r\n";
    stream
        .write_all(req)
        .await
        .map_err(|e| format!("failed to write localapi request: {e}"))?;

    let mut buf = Vec::with_capacity(16 * 1024);
    stream
        .read_to_end(&mut buf)
        .await
        .map_err(|e| format!("failed to read localapi response: {e}"))?;

    let (status, body) = parse_http_response(&buf)?;
    if !(200..300).contains(&status) {
        return Err(format!("localapi /status returned HTTP {status}"));
    }
    let body_str =
        std::str::from_utf8(&body).map_err(|e| format!("localapi status not UTF-8: {e}"))?;
    parse_status_json(body_str)
}

#[cfg(not(unix))]
pub async fn query_status_uds(_socket_path: &str) -> Result<TailscaleSnapshot, String> {
    Err("Unix domain socket Tailscale query is only supported on Unix/Android".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_chunked_and_content_length_http_responses() {
        let cl = b"HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\n{\"a\":123}";
        let (s1, b1) = parse_http_response(cl).unwrap();
        assert_eq!(s1, 200);
        assert_eq!(b1, b"{\"a\":123}");

        let chunked = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
        let (s2, b2) = parse_http_response(chunked).unwrap();
        assert_eq!(s2, 200);
        assert_eq!(b2, b"hello world");
    }

    #[test]
    fn parses_status_and_filters_ignored_devices() {
        let raw = r#"{
          "BackendState": "Running",
          "Self": {
            "ID": "nSelf",
            "HostName": "lenovo-tb522fu",
            "OS": "android",
            "UserID": 77,
            "TailscaleIPs": ["100.108.80.84"],
            "Online": true
          },
          "Peer": {
            "p1": {
              "ID": "nWin",
              "HostName": "DESKTOP-JFRDKVR",
              "OS": "windows",
              "UserID": 77,
              "TailscaleIPs": ["100.102.238.116"],
              "Online": true
            },
            "p2": {
              "ID": "nRouter",
              "HostName": "armbian-router",
              "OS": "linux",
              "UserID": 77,
              "TailscaleIPs": ["100.81.69.82"],
              "Online": true
            }
          }
        }"#;
        let snap = parse_status_json(raw).unwrap();
        assert!(snap.is_authorized_peer_ip(IpAddr::V4(Ipv4Addr::new(100, 102, 238, 116)), false));
        let mut cfg = DaemonConfig::default();
        assert_eq!(snap.filter_sync_targets(&cfg).len(), 2);
        cfg.ignored_devices.push("armbian-router".to_string());
        let targets = snap.filter_sync_targets(&cfg);
        assert_eq!(targets.len(), 1);
        assert_eq!(targets[0].id, "nWin");
    }
}
