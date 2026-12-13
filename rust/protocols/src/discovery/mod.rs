//! Automatic local network server discovery combining mDNS, SSDP, and Windows WS-Discovery.

pub mod mdns;
pub mod ssdp;
pub mod wsdd;

use std::time::Duration;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredServer {
    pub protocol: String,
    pub name: String,
    pub host: String,
    pub port: u16,
    pub path: String,
}

/// Runs concurrent local network scans to discover SMB (mDNS + Windows WS-Discovery),
/// NFS, FTP, SFTP, WebDAV, and DLNA servers.
pub fn scan_local_network(timeout_ms: u64) -> Vec<DiscoveredServer> {
    let timeout = Duration::from_millis(timeout_ms.max(500));

    let t_ssdp = std::thread::spawn(move || ssdp::scan_ssdp(timeout));
    let t_mdns = std::thread::spawn(move || mdns::scan_mdns(timeout));
    let t_wsdd = std::thread::spawn(move || wsdd::scan_wsdd(timeout));

    let mut all = Vec::new();
    if let Ok(ssdp_res) = t_ssdp.join() {
        all.extend(ssdp_res);
    }
    if let Ok(mdns_res) = t_mdns.join() {
        all.extend(mdns_res);
    }
    if let Ok(wsdd_res) = t_wsdd.join() {
        all.extend(wsdd_res);
    }

    // Deduplica por (protocolo, host, porta)
    let mut seen = std::collections::HashSet::new();
    let mut unique = Vec::new();
    for s in all {
        let key = (s.protocol.clone(), s.host.clone(), s.port);
        if seen.insert(key) {
            unique.push(s);
        }
    }

    unique.sort_by_key(|a| a.name.to_lowercase());
    unique
}
