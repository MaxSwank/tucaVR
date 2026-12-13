//! Windows / Samba SMB discovery via WS-Discovery (UDP multicast 239.255.255.250:3702)
//! paired with a fast TCP port 445 reachability check.

use super::DiscoveredServer;
use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr, TcpStream, UdpSocket};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const WSDD_MULTICAST_ADDR: &str = "239.255.255.250:3702";
const SMB_PORT: u16 = 445;

fn build_probe_message(msg_id: &str, types_xml: &str) -> String {
    format!(
        r#"<?xml version="1.0" encoding="utf-8"?>
<soap:Envelope
    xmlns:soap="http://www.w3.org/2003/05/soap-envelope"
    xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing"
    xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery"
    xmlns:wsdp="http://schemas.xmlsoap.org/ws/2006/02/devprof"
    xmlns:pub="http://schemas.microsoft.com/windows/pub/2005/07">
  <soap:Header>
    <wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To>
    <wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action>
    <wsa:MessageID>urn:uuid:{msg_id}</wsa:MessageID>
  </soap:Header>
  <soap:Body>
    <wsd:Probe>{types_xml}</wsd:Probe>
  </soap:Body>
</soap:Envelope>"#
    )
}

fn generate_probe_id(salt: u64) -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let hi = (nanos >> 64) as u64 ^ salt;
    let lo = (nanos as u64).wrapping_add(salt.wrapping_mul(0x9e37_79b9_7f4a_7c15));
    format!(
        "{:08x}-{:04x}-4{:03x}-8{:03x}-{:012x}",
        (hi >> 32) as u32,
        ((hi >> 16) & 0xffff) as u16,
        (hi & 0x0fff) as u16,
        ((lo >> 48) & 0x0fff) as u16,
        lo & 0x0000_ffff_ffff_ffff
    )
}

/// Scans the local network for Windows / Samba SMB servers via WS-Discovery (UDP 3702)
/// and verifies that TCP port 445 is reachable before returning them as SMB servers.
pub fn scan_wsdd(timeout: Duration) -> Vec<DiscoveredServer> {
    let socket = match UdpSocket::bind("0.0.0.0:0") {
        Ok(s) => s,
        Err(e) => {
            log::warn!("Failed to create UDP socket for WS-Discovery: {e}");
            return Vec::new();
        }
    };

    let _ = socket.set_read_timeout(Some(Duration::from_millis(200)));
    let _ = socket.set_broadcast(true);

    let target_addr: SocketAddr = match WSDD_MULTICAST_ADDR.parse() {
        Ok(a) => a,
        Err(_) => return Vec::new(),
    };

    // Send both a Windows Computer probe and a generic wsdp:Device probe for broad compatibility
    // with Windows 10/11 (Function Discovery Provider Host) and Linux/NAS wsdd daemons.
    let probe_computer = build_probe_message(
        &generate_probe_id(1),
        "<wsd:Types>pub:Computer</wsd:Types>",
    );
    let probe_device = build_probe_message(
        &generate_probe_id(2),
        "<wsd:Types>wsdp:Device</wsd:Types>",
    );

    if let Err(e) = socket.send_to(probe_computer.as_bytes(), target_addr) {
        log::warn!("Failed to send WS-Discovery computer probe: {e}");
        return Vec::new();
    }
    let _ = socket.send_to(probe_device.as_bytes(), target_addr);

    let mut candidates: HashMap<IpAddr, Option<String>> = HashMap::new();
    let mut buf = [0u8; 4096];
    // Reserve ~350ms at the end for parallel TCP 445 verification.
    let listen_duration = timeout.saturating_sub(Duration::from_millis(350)).max(Duration::from_millis(400));
    let deadline = Instant::now() + listen_duration;

    while Instant::now() < deadline {
        match socket.recv_from(&mut buf) {
            Ok((len, src_addr)) => {
                let text = String::from_utf8_lossy(&buf[..len]);
                if text.contains("ProbeMatch") {
                    let parsed_name = extract_wsdd_computer_name(&text);
                    let entry = candidates.entry(src_addr.ip()).or_insert(None);
                    if entry.is_none() && parsed_name.is_some() {
                        *entry = parsed_name;
                    }
                }
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut => {}
            Err(e) => {
                log::debug!("Error receiving WS-Discovery response: {e}");
            }
        }
    }

    if candidates.is_empty() {
        return Vec::new();
    }

    // Verify TCP 445 concurrently so printers/routers/TVs that answer WS-Discovery are filtered out.
    let mut handles = Vec::with_capacity(candidates.len());
    for (ip, maybe_name) in candidates {
        handles.push(std::thread::spawn(move || {
            let smb_addr = SocketAddr::new(ip, SMB_PORT);
            if TcpStream::connect_timeout(&smb_addr, Duration::from_millis(300)).is_ok() {
                let host = ip.to_string();
                let name = maybe_name.unwrap_or_else(|| format!("Windows PC ({host})"));
                Some(DiscoveredServer {
                    protocol: "SMB".to_string(),
                    name,
                    host,
                    port: SMB_PORT,
                    path: String::new(),
                })
            } else {
                None
            }
        }));
    }

    let mut results = Vec::new();
    for handle in handles {
        if let Ok(Some(server)) = handle.join() {
            results.push(server);
        }
    }

    results
}

/// Extracts the Windows/Samba computer name from a WS-Discovery `ProbeMatches` XML payload.
/// Windows typically formats it as `<pub:Computer>HOSTNAME/Workgroup:WORKGROUP</pub:Computer>`.
pub(crate) fn extract_wsdd_computer_name(xml: &str) -> Option<String> {
    let lower = xml.to_ascii_lowercase();
    let tag_pos = lower.find("computer>")?;
    let start = tag_pos + "computer>".len();
    let rest = &xml[start..];
    let end = rest.find('<')?;
    let raw = rest[..end].trim();
    if raw.is_empty() {
        return None;
    }
    let host_part = raw.split('/').next().unwrap_or(raw).trim();
    if host_part.is_empty() {
        None
    } else {
        Some(host_part.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_windows_workgroup_computer_name() {
        let xml = r#"<soap:Envelope><soap:Body><wsd:ProbeMatches><wsd:ProbeMatch>
            <pub:Computer>GAMING-PC/Workgroup:WORKGROUP</pub:Computer>
        </wsd:ProbeMatch></wsd:ProbeMatches></soap:Body></soap:Envelope>"#;
        assert_eq!(
            extract_wsdd_computer_name(xml),
            Some("GAMING-PC".to_string())
        );
    }

    #[test]
    fn extracts_domain_computer_name() {
        let xml = r#"<Computer>MEDIA-SERVER/Domain:HOME.LAN</Computer>"#;
        assert_eq!(
            extract_wsdd_computer_name(xml),
            Some("MEDIA-SERVER".to_string())
        );
    }

    #[test]
    fn returns_none_when_computer_tag_missing() {
        let xml = r#"<wsd:ProbeMatches><wsd:ProbeMatch><wsd:Types>wsdp:Device</wsd:Types></wsd:ProbeMatch></wsd:ProbeMatches>"#;
        assert_eq!(extract_wsdd_computer_name(xml), None);
    }
}
