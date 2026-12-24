//! Lightweight zero-dependency HTTP/1.1 management & OTA server for `radxa-bt-hud` v3.
//!
//! Binds on `0.0.0.0:8765` (reachable over Radxa's local WPA2 `aa-proxy` 5 GHz Wi-Fi AP at
//! `http://10.0.0.1:8765`) so OpenZeekr on the phone can:
//!   - `GET /status` — live health, RK3566 CPU temp, version/git SHA, running `binary_sha256`,
//!     BT link state, FPS/kbps/drops, and last OTA outcome.
//!   - `GET /logs?max_bytes=200000` — tail `/data/radxa-bt-hud.log` directly into Debug Bundles.
//!   - `POST /ota` — receive a new static ARM64 binary with `X-Sha256` verification, AArch64 ELF
//!     check, `--version` pre-swap smoke test, atomic swap, and detached 10-second health
//!     watchdog with automatic rollback to `/data/radxa-bt-hud.prev`.

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU8, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::protocol::ControlMode;

pub const DEFAULT_MGMT_PORT: u16 = 8765;
pub const DEFAULT_MGMT_KEY: &str = "oz-radxa-hud-v3";
pub const DEFAULT_MGMT_KEY_FILE: &str = "/data/radxa-mgmt.key";
pub const DEFAULT_LOG_PATH: &str = "/data/radxa-bt-hud.log";
pub const DEFAULT_BINARY_PATH: &str = "/data/radxa-bt-hud";
pub const DEFAULT_INIT_SCRIPT: &str = "/etc/init.d/S99radxa-bt-hud";
pub const DEFAULT_OTA_STATUS_PATH: &str = "/data/radxa-ota.status";
pub const DEFAULT_MIN_OTA_BYTES: usize = 512 * 1024;
pub const DEFAULT_MAX_OTA_BYTES: usize = 12 * 1024 * 1024;
pub const MAX_LOG_TAIL_BYTES: usize = 512 * 1024;
pub const DEFAULT_LOG_TAIL_BYTES: usize = 200 * 1024;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const GIT_SHA: &str = env!("RADXA_GIT_SHA");

#[derive(Clone)]
pub struct MgmtConfig {
    pub bind_addr: String,
    pub port: u16,
    pub auth_key: String,
    pub log_path: PathBuf,
    pub binary_path: PathBuf,
    pub init_script: PathBuf,
    pub ota_status_path: PathBuf,
    pub min_ota_bytes: usize,
    pub max_ota_bytes: usize,
}

impl MgmtConfig {
    pub fn resolve_auth_key(cli_override: Option<String>) -> String {
        if let Some(k) = cli_override {
            let trimmed = k.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
        if let Ok(content) = fs::read_to_string(DEFAULT_MGMT_KEY_FILE) {
            let trimmed = content.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
        DEFAULT_MGMT_KEY.to_string()
    }
}

pub struct SharedMetrics {
    pub version: String,
    pub git_sha: String,
    pub binary_sha256: String,
    pub started_at: Instant,
    pub bt_connected: AtomicBool,
    pub stream_active: AtomicBool,
    pub mode: AtomicU8,
    pub bitrate_kbps: AtomicU16,
    pub fps_x10: AtomicU16,
    pub kbps: AtomicU16,
    pub drops: AtomicU32,
    pub jpeg_quality: AtomicU8,
}

impl SharedMetrics {
    pub fn new(binary_sha256: String) -> Self {
        Self {
            version: VERSION.to_string(),
            git_sha: GIT_SHA.to_string(),
            binary_sha256,
            started_at: Instant::now(),
            bt_connected: AtomicBool::new(false),
            stream_active: AtomicBool::new(false),
            mode: AtomicU8::new(ControlMode::Jpeg as u8),
            bitrate_kbps: AtomicU16::new(350),
            fps_x10: AtomicU16::new(0),
            kbps: AtomicU16::new(0),
            drops: AtomicU32::new(0),
            jpeg_quality: AtomicU8::new(0),
        }
    }

    pub fn update_bt_connected(&self, connected: bool) {
        self.bt_connected.store(connected, Ordering::Relaxed);
        if !connected {
            self.fps_x10.store(0, Ordering::Relaxed);
            self.kbps.store(0, Ordering::Relaxed);
        }
    }

    pub fn update_stream_active(&self, active: bool) {
        self.stream_active.store(active, Ordering::Relaxed);
    }

    pub fn update_stats(
        &self,
        mode: ControlMode,
        bitrate_kbps: u16,
        fps_x10: u16,
        kbps: u16,
        drops: u32,
        jpeg_quality: u8,
    ) {
        self.mode.store(mode as u8, Ordering::Relaxed);
        self.bitrate_kbps.store(bitrate_kbps, Ordering::Relaxed);
        self.fps_x10.store(fps_x10, Ordering::Relaxed);
        self.kbps.store(kbps, Ordering::Relaxed);
        self.drops.store(drops, Ordering::Relaxed);
        self.jpeg_quality.store(jpeg_quality, Ordering::Relaxed);
    }

    fn mode_name(&self) -> &'static str {
        match self.mode.load(Ordering::Relaxed) {
            0 => "pause",
            2 => "h264",
            _ => "jpeg",
        }
    }
}

/// Computes the SHA-256 hex digest of the currently executing binary (`/proc/self/exe`).
pub fn compute_self_sha256() -> String {
    let path = std::env::current_exe().unwrap_or_else(|_| PathBuf::from("/proc/self/exe"));
    sha256_file(&path).unwrap_or_else(|_| "unknown".to_string())
}

/// Reads RK3566 SoC temperature in °C from `/sys/class/thermal/thermal_zone0/temp`.
pub fn read_cpu_temp_c() -> Option<f32> {
    for zone in [
        "/sys/class/thermal/thermal_zone0/temp",
        "/sys/class/thermal/thermal_zone1/temp",
    ] {
        if let Ok(raw) = fs::read_to_string(zone) {
            if let Ok(milli) = raw.trim().parse::<i64>() {
                if milli > -50_000 && milli < 150_000 {
                    let c = if milli.abs() > 1000 {
                        (milli as f32) / 1000.0
                    } else {
                        milli as f32
                    };
                    return Some((c * 10.0).round() / 10.0);
                }
            }
        }
    }
    None
}

/// Validates that `header` begins with a 64-bit little-endian AArch64 ELF header.
pub fn validate_aarch64_elf_header(header: &[u8]) -> Result<(), String> {
    if header.len() < 20 {
        return Err("binary too short for ELF header".to_string());
    }
    if &header[0..4] != b"\x7fELF" {
        return Err("invalid ELF magic".to_string());
    }
    if header[4] != 2 {
        return Err(format!("expected 64-bit ELF (class=2), got {}", header[4]));
    }
    if header[5] != 1 {
        return Err(format!(
            "expected little-endian ELF (data=1), got {}",
            header[5]
        ));
    }
    let e_machine = u16::from_le_bytes([header[18], header[19]]);
    if e_machine != 183 {
        return Err(format!(
            "expected EM_AARCH64 (183), got machine={}",
            e_machine
        ));
    }
    Ok(())
}

/// Spawns the lightweight background HTTP management server on `cfg.bind_addr`.
pub fn spawn_http_server(
    cfg: Arc<MgmtConfig>,
    metrics: Arc<SharedMetrics>,
    log_fn: fn(&str),
) -> thread::JoinHandle<()> {
    thread::Builder::new()
        .name("http-mgmt".to_string())
        .spawn(move || {
            let listener = match TcpListener::bind(&cfg.bind_addr) {
                Ok(l) => {
                    log_fn(&format!(
                        "HTTP management server listening on {} (v{} sha={})",
                        cfg.bind_addr, metrics.version, metrics.git_sha
                    ));
                    l
                }
                Err(e) => {
                    log_fn(&format!(
                        "HTTP management bind {} failed: {}",
                        cfg.bind_addr, e
                    ));
                    return;
                }
            };

            for incoming in listener.incoming() {
                match incoming {
                    Ok(stream) => {
                        let c = Arc::clone(&cfg);
                        let m = Arc::clone(&metrics);
                        let _ = thread::Builder::new()
                            .name("http-req".to_string())
                            .spawn(move || {
                                let _ = handle_connection(stream, &c, &m, log_fn);
                            });
                    }
                    Err(e) => {
                        log_fn(&format!("HTTP accept error: {}", e));
                        thread::sleep(Duration::from_millis(100));
                    }
                }
            }
        })
        .expect("spawn http-mgmt")
}

/// Client probe used by `--probe-status <addr> <key> <expected_sha>` inside the OTA rollback watchdog.
pub fn probe_status(addr: &str, key: &str, expected_sha: &str) -> bool {
    let sock_addr: SocketAddr = match addr.parse() {
        Ok(a) => a,
        Err(_) => return false,
    };
    let mut stream = match TcpStream::connect_timeout(&sock_addr, Duration::from_secs(2)) {
        Ok(s) => s,
        Err(_) => return false,
    };
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
    let req = format!(
        "GET /status HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Radxa-Key: {}\r\nConnection: close\r\n\r\n",
        key
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut resp = String::new();
    if stream.read_to_string(&mut resp).is_err() {
        return false;
    }
    resp.starts_with("HTTP/1.1 200")
        && (expected_sha.is_empty() || resp.contains(&expected_sha.to_ascii_lowercase()))
}

fn handle_connection(
    stream: TcpStream,
    cfg: &MgmtConfig,
    metrics: &SharedMetrics,
    log_fn: fn(&str),
) -> io::Result<()> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));

    let mut reader = BufReader::new(stream.try_clone()?);
    let mut request_line = String::new();
    if reader.read_line(&mut request_line)? == 0 {
        return Ok(());
    }
    let parts: Vec<&str> = request_line.trim_end().split_whitespace().collect();
    if parts.len() < 2 {
        return write_json(
            stream,
            400,
            "Bad Request",
            r#"{"ok":false,"error":"malformed request line"}"#,
        );
    }
    let method = parts[0];
    let target = parts[1];

    let mut headers: HashMap<String, String> = HashMap::new();
    let mut header_count = 0usize;
    loop {
        let mut line = String::new();
        let n = reader.read_line(&mut line)?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        header_count += 1;
        if header_count > 64 {
            return write_json(
                stream,
                431,
                "Request Header Fields Too Large",
                r#"{"ok":false,"error":"too many headers"}"#,
            );
        }
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    let provided_key = headers.get("x-radxa-key").map(|s| s.as_str()).unwrap_or("");
    if provided_key != cfg.auth_key {
        return write_json(
            stream,
            401,
            "Unauthorized",
            r#"{"ok":false,"error":"invalid X-Radxa-Key"}"#,
        );
    }

    let (path, query) = match target.split_once('?') {
        Some((p, q)) => (p, q),
        None => (target, ""),
    };

    match (method, path) {
        ("GET", "/status") => {
            let body = build_status_json(cfg, metrics);
            write_json(stream, 200, "OK", &body)
        }
        ("GET", "/logs") => {
            let max_bytes = parse_query_usize(query, "max_bytes")
                .unwrap_or(DEFAULT_LOG_TAIL_BYTES)
                .clamp(1024, MAX_LOG_TAIL_BYTES);
            let bytes = read_file_tail(&cfg.log_path, max_bytes).unwrap_or_default();
            write_plain_bytes(stream, 200, "OK", &bytes)
        }
        ("POST", "/ota") => handle_ota(stream, &mut reader, &headers, cfg, log_fn),
        _ => write_json(
            stream,
            404,
            "Not Found",
            r#"{"ok":false,"error":"not found"}"#,
        ),
    }
}

fn build_status_json(cfg: &MgmtConfig, m: &SharedMetrics) -> String {
    let uptime_sec = m.started_at.elapsed().as_secs();
    let temp_json = match read_cpu_temp_c() {
        Some(t) => format!("{:.1}", t),
        None => "null".to_string(),
    };
    let last_ota = fs::read_to_string(&cfg.ota_status_path)
        .ok()
        .map(|s| s.trim().to_string())
        .unwrap_or_default();
    let fps = (m.fps_x10.load(Ordering::Relaxed) as f32) / 10.0;
    format!(
        concat!(
            "{{\"ok\":true,\"version\":\"{}\",\"git_sha\":\"{}\",\"binary_sha256\":\"{}\",",
            "\"uptime_sec\":{},\"cpu_temp_c\":{},\"bt_connected\":{},\"stream_active\":{},",
            "\"mode\":\"{}\",\"bitrate_kbps\":{},\"fps\":{:.1},\"kbps\":{},\"drops\":{},",
            "\"jpeg_quality\":{},\"last_ota_status\":\"{}\"}}"
        ),
        json_escape(&m.version),
        json_escape(&m.git_sha),
        json_escape(&m.binary_sha256),
        uptime_sec,
        temp_json,
        m.bt_connected.load(Ordering::Relaxed),
        m.stream_active.load(Ordering::Relaxed),
        m.mode_name(),
        m.bitrate_kbps.load(Ordering::Relaxed),
        fps,
        m.kbps.load(Ordering::Relaxed),
        m.drops.load(Ordering::Relaxed),
        m.jpeg_quality.load(Ordering::Relaxed),
        json_escape(&last_ota),
    )
}

fn handle_ota(
    mut stream: TcpStream,
    reader: &mut BufReader<TcpStream>,
    headers: &HashMap<String, String>,
    cfg: &MgmtConfig,
    log_fn: fn(&str),
) -> io::Result<()> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(45)));
    let _ = reader
        .get_ref()
        .set_read_timeout(Some(Duration::from_secs(45)));

    let expected_sha = headers
        .get("x-sha256")
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
    if expected_sha.len() != 64 || !expected_sha.chars().all(|c| c.is_ascii_hexdigit()) {
        return write_json(
            stream,
            400,
            "Bad Request",
            r#"{"ok":false,"error":"missing or malformed X-Sha256 header"}"#,
        );
    }

    let content_len: usize = match headers
        .get("content-length")
        .and_then(|s| s.parse::<usize>().ok())
    {
        Some(n) => n,
        None => {
            return write_json(
                stream,
                411,
                "Length Required",
                r#"{"ok":false,"error":"Content-Length required"}"#,
            );
        }
    };

    if content_len < cfg.min_ota_bytes || content_len > cfg.max_ota_bytes {
        let msg = format!(
            "{{\"ok\":false,\"error\":\"OTA size {} outside allowed range {}..{}\"}}",
            content_len, cfg.min_ota_bytes, cfg.max_ota_bytes
        );
        return write_json(stream, 400, "Bad Request", &msg);
    }

    let new_path = PathBuf::from(format!("{}.new", cfg.binary_path.display()));
    let prev_path = PathBuf::from(format!("{}.prev", cfg.binary_path.display()));

    let mut out_file = match OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(&new_path)
    {
        Ok(f) => f,
        Err(e) => {
            let msg = format!(
                "{{\"ok\":false,\"error\":\"open staging file failed: {}\"}}",
                json_escape(&e.to_string())
            );
            return write_json(stream, 500, "Internal Server Error", &msg);
        }
    };

    let mut hasher = Sha256::new();
    let mut header_prefix = [0u8; 20];
    let mut header_filled = 0usize;
    let mut remaining = content_len;
    let mut buf = [0u8; 16 * 1024];

    while remaining > 0 {
        let to_read = remaining.min(buf.len());
        let n = match reader.read(&mut buf[..to_read]) {
            Ok(0) => {
                drop(out_file);
                let _ = fs::remove_file(&new_path);
                return write_json(
                    stream,
                    400,
                    "Bad Request",
                    r#"{"ok":false,"error":"truncated OTA upload body"}"#,
                );
            }
            Ok(n) => n,
            Err(e) => {
                drop(out_file);
                let _ = fs::remove_file(&new_path);
                let msg = format!(
                    "{{\"ok\":false,\"error\":\"read OTA body failed: {}\"}}",
                    json_escape(&e.to_string())
                );
                return write_json(stream, 400, "Bad Request", &msg);
            }
        };
        if header_filled < header_prefix.len() {
            let take = (header_prefix.len() - header_filled).min(n);
            header_prefix[header_filled..header_filled + take].copy_from_slice(&buf[..take]);
            header_filled += take;
        }
        hasher.update(&buf[..n]);
        if let Err(e) = out_file.write_all(&buf[..n]) {
            drop(out_file);
            let _ = fs::remove_file(&new_path);
            let msg = format!(
                "{{\"ok\":false,\"error\":\"write staging file failed: {}\"}}",
                json_escape(&e.to_string())
            );
            return write_json(stream, 500, "Internal Server Error", &msg);
        }
        remaining -= n;
    }
    let _ = out_file.sync_all();
    drop(out_file);

    let actual_sha = hasher.finalize_hex();
    if actual_sha != expected_sha {
        let _ = fs::remove_file(&new_path);
        let msg = format!(
            "{{\"ok\":false,\"error\":\"sha256 mismatch: expected {} got {}\"}}",
            expected_sha, actual_sha
        );
        return write_json(stream, 400, "Bad Request", &msg);
    }

    if let Err(e) = validate_aarch64_elf_header(&header_prefix[..header_filled]) {
        let _ = fs::remove_file(&new_path);
        let msg = format!(
            "{{\"ok\":false,\"error\":\"ELF check failed: {}\"}}",
            json_escape(&e)
        );
        return write_json(stream, 400, "Bad Request", &msg);
    }

    if let Err(e) = fs::set_permissions(&new_path, fs::Permissions::from_mode(0o755)) {
        let _ = fs::remove_file(&new_path);
        let msg = format!(
            "{{\"ok\":false,\"error\":\"chmod staging binary failed: {}\"}}",
            json_escape(&e.to_string())
        );
        return write_json(stream, 500, "Internal Server Error", &msg);
    }

    // Smoke-test the new binary before swapping so corrupt/incompatible binaries never replace live one.
    match Command::new(&new_path).arg("--version").output() {
        Ok(out) => {
            let combined = format!(
                "{}{}",
                String::from_utf8_lossy(&out.stdout),
                String::from_utf8_lossy(&out.stderr)
            );
            if !out.status.success() || !combined.contains("radxa-bt-hud") {
                let _ = fs::remove_file(&new_path);
                let msg = format!(
                    "{{\"ok\":false,\"error\":\"--version smoke test failed (exit={:?})\"}}",
                    out.status.code()
                );
                return write_json(stream, 400, "Bad Request", &msg);
            }
        }
        Err(e) => {
            let _ = fs::remove_file(&new_path);
            let msg = format!(
                "{{\"ok\":false,\"error\":\"failed executing staging binary: {}\"}}",
                json_escape(&e.to_string())
            );
            return write_json(stream, 400, "Bad Request", &msg);
        }
    }

    if cfg.binary_path.exists() {
        if let Err(e) = fs::copy(&cfg.binary_path, &prev_path) {
            let _ = fs::remove_file(&new_path);
            let msg = format!(
                "{{\"ok\":false,\"error\":\"backup current binary failed: {}\"}}",
                json_escape(&e.to_string())
            );
            return write_json(stream, 500, "Internal Server Error", &msg);
        }
        let _ = fs::set_permissions(&prev_path, fs::Permissions::from_mode(0o755));
    }

    if let Err(e) = fs::rename(&new_path, &cfg.binary_path) {
        let _ = fs::remove_file(&new_path);
        let msg = format!(
            "{{\"ok\":false,\"error\":\"atomic swap failed: {}\"}}",
            json_escape(&e.to_string())
        );
        return write_json(stream, 500, "Internal Server Error", &msg);
    }

    let _ = fs::write(&cfg.ota_status_path, format!("pending:{}\n", actual_sha));
    log_fn(&format!(
        "OTA verified & staged ({} bytes, sha256={}) — spawning restart + 10s rollback watchdog",
        content_len,
        &actual_sha[..12]
    ));

    let resp = format!(
        "{{\"ok\":true,\"status\":\"restarting\",\"new_sha256\":\"{}\"}}",
        actual_sha
    );
    write_json(stream.try_clone()?, 200, "OK", &resp)?;
    let _ = stream.flush();
    let _ = stream.shutdown(std::net::Shutdown::Both);

    spawn_ota_restart_watchdog(cfg, &prev_path, &actual_sha, log_fn);
    Ok(())
}

fn spawn_ota_restart_watchdog(
    cfg: &MgmtConfig,
    prev_path: &Path,
    new_sha: &str,
    log_fn: fn(&str),
) {
    // Runs in a detached session (setsid) so stopping the old daemon does not kill the watchdog.
    // Uses `$PREV --probe-status` (falling back to `$BIN --probe-status`) so zero BusyBox tools
    // (curl/wget/nc) are required to verify HTTP /status + binary_sha256 after restart.
    let script = r#"
sleep 1
"$INIT" restart >/dev/null 2>&1 || true
OK=0
PROBE="$PREV"
[ -x "$PROBE" ] || PROBE="$BIN"
for i in 1 2 3 4 5 6 7 8 9 10; do
  sleep 1
  if "$PROBE" --probe-status "127.0.0.1:$PORT" "$KEY" "$NEW_SHA" >/dev/null 2>&1; then
    OK=1
    break
  fi
done
if [ "$OK" = "1" ]; then
  printf 'ok:%s\n' "$NEW_SHA" > "$STATUS_FILE"
else
  if [ -f "$PREV" ]; then
    mv -f "$PREV" "$BIN"
    chmod 755 "$BIN"
    "$INIT" restart >/dev/null 2>&1 || true
  fi
  printf 'rolled_back:%s\n' "$NEW_SHA" > "$STATUS_FILE"
fi
"#;

    let mut cmd = Command::new("/bin/sh");
    cmd.arg("-c")
        .arg(script)
        .env("INIT", &cfg.init_script)
        .env("BIN", &cfg.binary_path)
        .env("PREV", prev_path)
        .env("PORT", cfg.port.to_string())
        .env("KEY", &cfg.auth_key)
        .env("NEW_SHA", new_sha)
        .env("STATUS_FILE", &cfg.ota_status_path)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

    // SAFETY: setsid() is async-signal-safe and detaches the watchdog into its own session.
    unsafe {
        cmd.pre_exec(|| {
            libc::setsid();
            Ok(())
        });
    }

    if let Err(e) = cmd.spawn() {
        log_fn(&format!("OTA watchdog spawn failed: {}", e));
    }
}

fn parse_query_usize(query: &str, key: &str) -> Option<usize> {
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return v.parse::<usize>().ok();
            }
        }
    }
    None
}

fn read_file_tail(path: &Path, max_bytes: usize) -> io::Result<Vec<u8>> {
    let mut f = File::open(path)?;
    let len = f.metadata()?.len();
    let max_u64 = max_bytes as u64;
    if len > max_u64 {
        f.seek(SeekFrom::Start(len - max_u64))?;
    }
    let mut out = Vec::with_capacity((len.min(max_u64)) as usize);
    f.read_to_end(&mut out)?;
    Ok(out)
}

fn write_json(mut stream: TcpStream, code: u16, reason: &str, body: &str) -> io::Result<()> {
    let header = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        code,
        reason,
        body.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(body.as_bytes())?;
    stream.flush()
}

fn write_plain_bytes(
    mut stream: TcpStream,
    code: u16,
    reason: &str,
    body: &[u8],
) -> io::Result<()> {
    let header = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        code,
        reason,
        body.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(body)?;
    stream.flush()
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push(' '),
            c => out.push(c),
        }
    }
    out
}

// =========================================================================
// Pure-Rust RFC 6234 SHA-256 (zero external crate dependencies)
// =========================================================================

const K256: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

pub struct Sha256 {
    state: [u32; 8],
    buf: [u8; 64],
    buf_len: usize,
    total_bytes: u64,
}

impl Sha256 {
    pub fn new() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
                0x5be0cd19,
            ],
            buf: [0u8; 64],
            buf_len: 0,
            total_bytes: 0,
        }
    }

    pub fn update(&mut self, mut data: &[u8]) {
        self.total_bytes = self.total_bytes.wrapping_add(data.len() as u64);
        if self.buf_len > 0 {
            let take = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + take].copy_from_slice(&data[..take]);
            self.buf_len += take;
            data = &data[take..];
            if self.buf_len == 64 {
                let block = self.buf;
                self.compress(&block);
                self.buf_len = 0;
            }
        }
        while data.len() >= 64 {
            let mut block = [0u8; 64];
            block.copy_from_slice(&data[..64]);
            self.compress(&block);
            data = &data[64..];
        }
        if !data.is_empty() {
            self.buf[..data.len()].copy_from_slice(data);
            self.buf_len = data.len();
        }
    }

    pub fn finalize(mut self) -> [u8; 32] {
        let total_bits = self.total_bytes.wrapping_mul(8);
        self.update(&[0x80]);
        if self.buf_len > 56 {
            let zeros = [0u8; 64];
            let pad = 64 - self.buf_len;
            self.update(&zeros[..pad]);
        }
        if self.buf_len < 56 {
            let zeros = [0u8; 56];
            let pad = 56 - self.buf_len;
            self.update(&zeros[..pad]);
        }
        let len_bytes = total_bits.to_be_bytes();
        self.buf[56..64].copy_from_slice(&len_bytes);
        let block = self.buf;
        self.compress(&block);

        let mut out = [0u8; 32];
        for (i, word) in self.state.iter().enumerate() {
            out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
        }
        out
    }

    pub fn finalize_hex(self) -> String {
        let digest = self.finalize();
        let mut s = String::with_capacity(64);
        for b in digest {
            s.push_str(&format!("{:02x}", b));
        }
        s
    }

    fn compress(&mut self, block: &[u8; 64]) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                block[i * 4],
                block[i * 4 + 1],
                block[i * 4 + 2],
                block[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }

        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = self.state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K256[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);

            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }

        self.state[0] = self.state[0].wrapping_add(a);
        self.state[1] = self.state[1].wrapping_add(b);
        self.state[2] = self.state[2].wrapping_add(c);
        self.state[3] = self.state[3].wrapping_add(d);
        self.state[4] = self.state[4].wrapping_add(e);
        self.state[5] = self.state[5].wrapping_add(f);
        self.state[6] = self.state[6].wrapping_add(g);
        self.state[7] = self.state[7].wrapping_add(h);
    }
}

#[cfg(test)]
pub fn sha256_hex(data: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(data);
    h.finalize_hex()
}

pub fn sha256_file(path: &Path) -> io::Result<String> {
    let mut f = File::open(path)?;
    let mut h = Sha256::new();
    let mut buf = [0u8; 16 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(h.finalize_hex())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn noop_log(_: &str) {}

    #[test]
    fn sha256_matches_nist_vectors() {
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            sha256_hex(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
    }

    #[test]
    fn elf_validator_checks_aarch64_header() {
        let mut valid = [0u8; 20];
        valid[0..4].copy_from_slice(b"\x7fELF");
        valid[4] = 2; // 64-bit
        valid[5] = 1; // little-endian
        valid[18..20].copy_from_slice(&183u16.to_le_bytes()); // EM_AARCH64
        assert!(validate_aarch64_elf_header(&valid).is_ok());

        let mut x86 = valid;
        x86[18..20].copy_from_slice(&62u16.to_le_bytes()); // EM_X86_64
        assert!(validate_aarch64_elf_header(&x86).is_err());

        assert!(validate_aarch64_elf_header(b"#!/bin/sh\necho hi").is_err());
    }

    fn send_raw_http(addr: SocketAddr, req: &[u8]) -> String {
        let mut s = TcpStream::connect(addr).unwrap();
        s.write_all(req).unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();
        resp
    }

    #[test]
    fn http_status_logs_auth_and_ota_rejections() {
        let tmp = std::env::temp_dir().join(format!("radxa-http-test-{}", std::process::id()));
        let _ = fs::create_dir_all(&tmp);
        let log_path = tmp.join("radxa.log");
        fs::write(&log_path, "line1\nline2\nradxa-log-tail\n").unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let cfg = Arc::new(MgmtConfig {
            bind_addr: addr.to_string(),
            port: addr.port(),
            auth_key: "test-secret".to_string(),
            log_path: log_path.clone(),
            binary_path: tmp.join("radxa-bin"),
            init_script: tmp.join("init"),
            ota_status_path: tmp.join("ota.status"),
            min_ota_bytes: 32,
            max_ota_bytes: 4096,
        });
        let fake_sha = "a".repeat(64);
        let metrics = Arc::new(SharedMetrics::new(fake_sha.clone()));
        metrics.update_bt_connected(true);
        metrics.update_stats(ControlMode::H264, 350, 145, 312, 2, 0);

        let c2 = Arc::clone(&cfg);
        let m2 = Arc::clone(&metrics);
        let srv = thread::spawn(move || {
            for incoming in listener.incoming().take(5) {
                if let Ok(s) = incoming {
                    let _ = handle_connection(s, &c2, &m2, noop_log);
                }
            }
        });

        // 1) Missing auth -> 401
        let r1 = send_raw_http(
            addr,
            b"GET /status HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
        );
        assert!(r1.starts_with("HTTP/1.1 401"));

        // 2) Valid /status -> 200 JSON with live metrics
        let r2 = send_raw_http(
            addr,
            b"GET /status HTTP/1.1\r\nHost: localhost\r\nX-Radxa-Key: test-secret\r\nConnection: close\r\n\r\n",
        );
        assert!(r2.starts_with("HTTP/1.1 200"));
        assert!(r2.contains("\"mode\":\"h264\""));
        assert!(r2.contains("\"fps\":14.5"));
        assert!(r2.contains(&fake_sha));

        // 3) probe_status matches expected sha
        assert!(probe_status(&addr.to_string(), "test-secret", &fake_sha));

        // 4) Valid /logs -> returns log tail
        let r4 = send_raw_http(
            addr,
            b"GET /logs?max_bytes=2048 HTTP/1.1\r\nHost: localhost\r\nX-Radxa-Key: test-secret\r\nConnection: close\r\n\r\n",
        );
        assert!(r4.starts_with("HTTP/1.1 200"));
        assert!(r4.contains("radxa-log-tail"));

        // 5) POST /ota with bad sha256 -> 400
        let payload = vec![0x42u8; 64];
        let bad_sha = "0".repeat(64);
        let mut req5 = format!(
            "POST /ota HTTP/1.1\r\nHost: localhost\r\nX-Radxa-Key: test-secret\r\nX-Sha256: {}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            bad_sha,
            payload.len()
        )
        .into_bytes();
        req5.extend_from_slice(&payload);
        let r5 = send_raw_http(addr, &req5);
        assert!(r5.starts_with("HTTP/1.1 400"));
        assert!(r5.contains("sha256 mismatch"));

        let _ = srv.join();
        let _ = fs::remove_dir_all(&tmp);
    }
}
