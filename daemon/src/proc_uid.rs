use std::fs;

const SYSTEM_UID: u32 = 1000;
const ROOT_UID: u32 = 0;

fn is_loopback_hex(ip_hex: &str) -> bool {
    ip_hex.eq_ignore_ascii_case("0100007F")
        || ip_hex.eq_ignore_ascii_case("0000000000000000FFFF00000100007F")
        || ip_hex.eq_ignore_ascii_case("00000000000000000000000001000000")
        || ip_hex.eq_ignore_ascii_case("00000000000000000000000000000001")
}

/// Parses `/proc/net/tcp` or `/proc/net/tcp6` content to find the UID owning the loopback
/// client socket connected from `client_port` to `server_port`.
pub fn find_loopback_peer_uid(
    proc_net_content: &str,
    client_port: u16,
    server_port: u16,
) -> Option<u32> {
    let client_port_hex = format!("{:04X}", client_port);
    let server_port_hex = format!("{:04X}", server_port);

    for line in proc_net_content.lines().skip(1) {
        let cols: Vec<&str> = line.split_whitespace().collect();
        if cols.len() < 8 {
            continue;
        }
        let Some((local_ip, local_port)) = cols[1].split_once(':') else {
            continue;
        };
        let Some((rem_ip, rem_port)) = cols[2].split_once(':') else {
            continue;
        };
        if is_loopback_hex(local_ip)
            && is_loopback_hex(rem_ip)
            && local_port.eq_ignore_ascii_case(&client_port_hex)
            && rem_port.eq_ignore_ascii_case(&server_port_hex)
        {
            if let Ok(uid) = cols[7].parse::<u32>() {
                return Some(uid);
            }
        }
    }
    None
}

/// Looks up the UID of a local loopback TCP client in `/proc/net/tcp` and `/proc/net/tcp6`.
pub fn lookup_loopback_peer_uid(client_port: u16, server_port: u16) -> Option<u32> {
    for path in ["/proc/net/tcp", "/proc/net/tcp6"] {
        if let Ok(content) = fs::read_to_string(path) {
            if let Some(uid) = find_loopback_peer_uid(&content, client_port, server_port) {
                return Some(uid);
            }
        }
    }
    None
}

/// Returns true if the connecting loopback socket belongs to `system_server` (UID 1000) or root (UID 0).
pub fn is_authorized_ipc_uid(uid: Option<u32>) -> bool {
    matches!(uid, Some(SYSTEM_UID) | Some(ROOT_UID))
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE_PROC_NET_TCP: &str = "\
  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0100007F:4DA5 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1001 1 0000000000000000 100 0 0 10 0
   1: 0100007F:C350 0100007F:4DA5 01 00000000:00000000 00:00000000 00000000  1000        0 2002 1 0000000000000000 20 4 30 10 -1
   2: 0100007F:C351 0100007F:4DA5 01 00000000:00000000 00:00000000 00000000 10328        0 2003 1 0000000000000000 20 4 30 10 -1
";

    const SAMPLE_PROC_NET_TCP6: &str = "\
  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0000000000000000FFFF00000100007F:BC02 0000000000000000FFFF00000100007F:4DA5 01 00000000:00000000 00:00000000 00000000  1000        0 15192000 1 0000000000000000 20 4 30 10 -1
   1: 0000000000000000FFFF00000100007F:BC03 0000000000000000FFFF00000100007F:4DA5 01 00000000:00000000 00:00000000 00000000 10328        0 15192001 1 0000000000000000 20 4 30 10 -1
";

    #[test]
    fn extracts_uid_from_tcp_and_ipv4_mapped_tcp6() {
        // 0xC350 = 50000, 0x4DA5 = 19877
        assert_eq!(find_loopback_peer_uid(SAMPLE_PROC_NET_TCP, 50000, 19877), Some(1000));
        assert_eq!(find_loopback_peer_uid(SAMPLE_PROC_NET_TCP, 50001, 19877), Some(10328));
        assert_eq!(find_loopback_peer_uid(SAMPLE_PROC_NET_TCP, 50002, 19877), None);

        // 0xBC02 = 48130 (Android dual-stack IPv6 loopback)
        let uid_sys = find_loopback_peer_uid(SAMPLE_PROC_NET_TCP6, 48130, 19877);
        assert_eq!(uid_sys, Some(1000));
        assert!(is_authorized_ipc_uid(uid_sys));

        let uid_app = find_loopback_peer_uid(SAMPLE_PROC_NET_TCP6, 48131, 19877);
        assert_eq!(uid_app, Some(10328));
        assert!(!is_authorized_ipc_uid(uid_app));
    }
}
