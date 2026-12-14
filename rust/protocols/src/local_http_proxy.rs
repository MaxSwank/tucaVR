//! Loopback HTTP/1.1 Range proxy (`127.0.0.1:<ephemeral-port>`) backed by [`RangeSource`].
//!
//! Used by Grid Mode so Android's `Media3 ExoPlayer` can stream multiple simultaneous videos
//! from SMB, SFTP, FTP, NFS, and WebDAV shares over standard HTTP Range requests while reusing
//! tucaVR's pure-Rust protocol implementations.

use crate::download::{default_source_opener, SourceOpener};
use crate::prefetch::RangeSource;
use std::collections::HashMap;
use std::io::{self, BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, RwLock};
use std::time::Duration;

const STREAM_CHUNK_BYTES: usize = 256 * 1024;
const SOCKET_IO_TIMEOUT: Duration = Duration::from_secs(15);

struct ProxyEntry {
    uri: String,
    opener: SourceOpener,
    source: Mutex<Option<Box<dyn RangeSource>>>,
    mime: &'static str,
}

impl ProxyEntry {
    fn new(uri: String, opener: SourceOpener) -> Self {
        let mime = guess_mime_type(&uri);
        Self {
            uri,
            opener,
            source: Mutex::new(None),
            mime,
        }
    }

    /// Ensures the underlying `RangeSource` is open and returns its total length in bytes.
    fn ensure_open_and_len(&self) -> Result<u64, String> {
        let mut guard = self
            .source
            .lock()
            .map_err(|_| "LocalHttpProxy: source mutex poisoned".to_string())?;
        if guard.is_none() {
            let opened = (self.opener)(&self.uri)?;
            *guard = Some(opened);
        }
        let len = guard
            .as_ref()
            .and_then(|s| s.len())
            .ok_or_else(|| "LocalHttpProxy: remote source length is unknown".to_string())?;
        Ok(len)
    }

    fn read_chunk(&self, offset: u64, buf: &mut [u8]) -> io::Result<usize> {
        let mut guard = self
            .source
            .lock()
            .map_err(|_| io::Error::other("LocalHttpProxy: source mutex poisoned"))?;
        let source = guard
            .as_mut()
            .ok_or_else(|| io::Error::other("LocalHttpProxy: source not open"))?;
        source.read_range(offset, buf)
    }
}

pub struct LocalHttpProxy {
    port: u16,
    entries: Arc<RwLock<HashMap<String, Arc<ProxyEntry>>>>,
    next_id: AtomicU64,
    opener: SourceOpener,
}

impl LocalHttpProxy {
    /// Starts a new loopback HTTP proxy bound to `127.0.0.1:0` with a custom `SourceOpener`.
    pub fn start_with_opener(opener: SourceOpener) -> io::Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let port = listener.local_addr()?.port();
        let entries: Arc<RwLock<HashMap<String, Arc<ProxyEntry>>>> =
            Arc::new(RwLock::new(HashMap::new()));
        let accept_entries = Arc::clone(&entries);

        std::thread::Builder::new()
            .name(format!("tucavr-http-proxy-{port}"))
            .spawn(move || {
                for stream in listener.incoming() {
                    match stream {
                        Ok(client) => {
                            let map = Arc::clone(&accept_entries);
                            let _ = std::thread::Builder::new()
                                .name("tucavr-proxy-conn".to_string())
                                .spawn(move || {
                                    handle_connection(client, &map);
                                });
                        }
                        Err(e) => {
                            log::warn!("LocalHttpProxy accept error: {e}");
                        }
                    }
                }
            })?;

        Ok(Self {
            port,
            entries,
            next_id: AtomicU64::new(1),
            opener,
        })
    }

    /// Registers a remote URI and returns its `http://127.0.0.1:<port>/stream/<token>` URL.
    pub fn register(&self, uri: &str) -> String {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let token = format!("s{id}");
        let entry = Arc::new(ProxyEntry::new(uri.to_string(), Arc::clone(&self.opener)));
        if let Ok(mut map) = self.entries.write() {
            map.insert(token.clone(), entry);
        }
        format!("http://127.0.0.1:{}/stream/{token}", self.port)
    }

    /// Unregisters a previously registered stream URL or token.
    pub fn unregister(&self, url_or_token: &str) {
        let token = url_or_token
            .rsplit('/')
            .next()
            .unwrap_or(url_or_token)
            .split('?')
            .next()
            .unwrap_or(url_or_token);
        if let Ok(mut map) = self.entries.write() {
            map.remove(token);
        }
    }

    /// Removes all registered streams and drops their underlying network sources.
    pub fn clear_all(&self) {
        if let Ok(mut map) = self.entries.write() {
            map.clear();
        }
    }
}

static GLOBAL_PROXY: LazyLock<Result<LocalHttpProxy, String>> = LazyLock::new(|| {
    LocalHttpProxy::start_with_opener(Arc::new(default_source_opener)).map_err(|e| e.to_string())
});

/// Registers a remote network URI (`smb://`, `sftp://`, `ftp://`, `nfs://`, `webdav://`, etc.)
/// with the global loopback HTTP Range proxy and returns the local HTTP URL.
pub fn register_global(uri: &str) -> Result<String, String> {
    let proxy = GLOBAL_PROXY.as_ref().map_err(|e| e.clone())?;
    Ok(proxy.register(uri))
}

/// Unregisters a stream URL or token from the global loopback HTTP proxy.
pub fn unregister_global(url_or_token: &str) {
    if let Ok(proxy) = GLOBAL_PROXY.as_ref() {
        proxy.unregister(url_or_token);
    }
}

/// Clears all registered streams from the global loopback HTTP proxy.
pub fn clear_global() {
    if let Ok(proxy) = GLOBAL_PROXY.as_ref() {
        proxy.clear_all();
    }
}

fn handle_connection(
    mut stream: TcpStream,
    entries: &Arc<RwLock<HashMap<String, Arc<ProxyEntry>>>>,
) {
    let _ = stream.set_read_timeout(Some(SOCKET_IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(SOCKET_IO_TIMEOUT));
    let _ = stream.set_nodelay(true);

    let reader_stream = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = BufReader::new(reader_stream);

    let mut request_line = String::new();
    if reader.read_line(&mut request_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        let _ = write_status(&mut stream, "400 Bad Request");
        return;
    }
    let method = parts[0];
    let path = parts[1].split('?').next().unwrap_or(parts[1]);

    if method != "GET" && method != "HEAD" {
        let _ = write_status(&mut stream, "405 Method Not Allowed");
        return;
    }

    let mut range_header: Option<String> = None;
    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) | Err(_) => break,
            Ok(_) => {
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    break;
                }
                if let Some((name, value)) = trimmed.split_once(':') {
                    if name.trim().eq_ignore_ascii_case("range") {
                        range_header = Some(value.trim().to_string());
                    }
                }
            }
        }
    }

    let Some(token) = path.strip_prefix("/stream/") else {
        let _ = write_status(&mut stream, "404 Not Found");
        return;
    };

    let entry = entries.read().ok().and_then(|map| map.get(token).cloned());
    let Some(entry) = entry else {
        let _ = write_status(&mut stream, "404 Not Found");
        return;
    };

    let total_len = match entry.ensure_open_and_len() {
        Ok(len) => len,
        Err(e) => {
            log::warn!("LocalHttpProxy failed to open stream {token}: {e}");
            let _ = write_status(&mut stream, "502 Bad Gateway");
            return;
        }
    };

    if total_len == 0 {
        let header = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: 0\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
            entry.mime
        );
        let _ = stream.write_all(header.as_bytes());
        return;
    }

    let (is_partial, start, end) = match range_header.as_deref() {
        Some(raw) => match parse_byte_range(raw, total_len) {
            Some((s, e)) => (true, s, e),
            None => {
                let header = format!(
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total_len}\r\nConnection: close\r\n\r\n"
                );
                let _ = stream.write_all(header.as_bytes());
                return;
            }
        },
        None => (false, 0, total_len - 1),
    };

    let content_len = end - start + 1;
    let header = if is_partial {
        format!(
            "HTTP/1.1 206 Partial Content\r\nContent-Type: {}\r\nContent-Length: {content_len}\r\nContent-Range: bytes {start}-{end}/{total_len}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
            entry.mime
        )
    } else {
        format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {content_len}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n",
            entry.mime
        )
    };

    if stream.write_all(header.as_bytes()).is_err() {
        return;
    }
    if method == "HEAD" {
        return;
    }

    let mut buf = vec![0u8; STREAM_CHUNK_BYTES];
    let mut offset = start;
    let mut remaining = content_len;
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        match entry.read_chunk(offset, &mut buf[..to_read]) {
            Ok(0) => break,
            Ok(n) => {
                if stream.write_all(&buf[..n]).is_err() {
                    break;
                }
                offset += n as u64;
                remaining = remaining.saturating_sub(n as u64);
            }
            Err(e) => {
                log::warn!("LocalHttpProxy read error on {token} at offset {offset}: {e}");
                break;
            }
        }
    }
}

fn write_status(stream: &mut TcpStream, status: &str) -> io::Result<()> {
    let resp = format!("HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    stream.write_all(resp.as_bytes())
}

fn parse_byte_range(header: &str, total_len: u64) -> Option<(u64, u64)> {
    let spec = header.strip_prefix("bytes=")?.split(',').next()?.trim();
    let (start_str, end_str) = spec.split_once('-')?;
    if start_str.is_empty() {
        let suffix: u64 = end_str.parse().ok()?;
        if suffix == 0 {
            return None;
        }
        let start = total_len.saturating_sub(suffix);
        return Some((start, total_len - 1));
    }
    let start: u64 = start_str.parse().ok()?;
    if start >= total_len {
        return None;
    }
    let end = if end_str.is_empty() {
        total_len - 1
    } else {
        end_str.parse::<u64>().ok()?.min(total_len - 1)
    };
    if end < start {
        return None;
    }
    Some((start, end))
}

fn guess_mime_type(uri: &str) -> &'static str {
    let path = uri.split('?').next().unwrap_or(uri).to_ascii_lowercase();
    if path.ends_with(".mp4") || path.ends_with(".m4v") {
        "video/mp4"
    } else if path.ends_with(".mkv") {
        "video/x-matroska"
    } else if path.ends_with(".webm") {
        "video/webm"
    } else if path.ends_with(".mov") {
        "video/quicktime"
    } else if path.ends_with(".avi") {
        "video/x-msvideo"
    } else if path.ends_with(".ts") || path.ends_with(".m2ts") {
        "video/mp2t"
    } else {
        "application/octet-stream"
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;

    struct MemRangeSource {
        data: Vec<u8>,
    }

    impl RangeSource for MemRangeSource {
        fn read_range(&mut self, offset: u64, buf: &mut [u8]) -> io::Result<usize> {
            let start = offset as usize;
            if start >= self.data.len() {
                return Ok(0);
            }
            let n = buf.len().min(self.data.len() - start);
            buf[..n].copy_from_slice(&self.data[start..start + n]);
            Ok(n)
        }

        fn len(&self) -> Option<u64> {
            Some(self.data.len() as u64)
        }
    }

    fn send_raw_http(port: u16, req: &str) -> String {
        let mut sock = TcpStream::connect(("127.0.0.1", port)).expect("connect proxy");
        sock.write_all(req.as_bytes()).expect("write request");
        let mut resp = Vec::new();
        sock.read_to_end(&mut resp).expect("read response");
        String::from_utf8(resp).expect("utf8 response")
    }

    #[test]
    fn serves_head_full_get_and_byte_ranges() {
        let payload = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".to_vec();
        let data_clone = payload.clone();
        let proxy = LocalHttpProxy::start_with_opener(Arc::new(move |_uri| {
            Ok(Box::new(MemRangeSource {
                data: data_clone.clone(),
            }))
        }))
        .expect("start proxy");

        let url = proxy.register("smb://192.168.1.10/share/sample.mp4");
        let path = url.split("127.0.0.1").nth(1).unwrap().split('/').skip(1).collect::<Vec<_>>().join("/");
        let path = format!("/{path}");

        // HEAD
        let head = send_raw_http(
            proxy.port,
            &format!("HEAD {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"),
        );
        assert!(head.starts_with("HTTP/1.1 200 OK\r\n"));
        assert!(head.contains("Content-Type: video/mp4\r\n"));
        assert!(head.contains(&format!("Content-Length: {}\r\n", payload.len())));
        assert!(head.contains("Accept-Ranges: bytes\r\n"));

        // Full GET
        let full = send_raw_http(
            proxy.port,
            &format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"),
        );
        let (_, body) = full.split_once("\r\n\r\n").unwrap();
        assert_eq!(body.as_bytes(), payload.as_slice());

        // Range GET (closed)
        let partial = send_raw_http(
            proxy.port,
            &format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=10-15\r\n\r\n"),
        );
        assert!(partial.starts_with("HTTP/1.1 206 Partial Content\r\n"));
        assert!(partial.contains(&format!("Content-Range: bytes 10-15/{}\r\n", payload.len())));
        let (_, pbody) = partial.split_once("\r\n\r\n").unwrap();
        assert_eq!(pbody, "ABCDEF");

        // Range GET (open-ended)
        let tail = send_raw_http(
            proxy.port,
            &format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=30-\r\n\r\n"),
        );
        assert!(tail.starts_with("HTTP/1.1 206 Partial Content\r\n"));
        let (_, tbody) = tail.split_once("\r\n\r\n").unwrap();
        assert_eq!(tbody, "UVWXYZ");

        // Clear invalidates token
        proxy.clear_all();
        let after_clear = send_raw_http(
            proxy.port,
            &format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"),
        );
        assert!(after_clear.starts_with("HTTP/1.1 404 Not Found\r\n"));
    }

    #[test]
    fn parse_byte_range_handles_edge_cases() {
        assert_eq!(parse_byte_range("bytes=0-0", 100), Some((0, 0)));
        assert_eq!(parse_byte_range("bytes=50-", 100), Some((50, 99)));
        assert_eq!(parse_byte_range("bytes=-10", 100), Some((90, 99)));
        assert_eq!(parse_byte_range("bytes=0-9999", 100), Some((0, 99)));
        assert_eq!(parse_byte_range("bytes=100-", 100), None);
        assert_eq!(parse_byte_range("bytes=20-10", 100), None);
    }
}
