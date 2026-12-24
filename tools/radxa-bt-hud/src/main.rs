//! `radxa-bt-hud` v2 — Dual-mode JPEG / H.264 Classic Bluetooth RFCOMM AR-HUD transcoder
//! for Radxa Zero 3W (`aa-proxy-rs` -> `zeekr-shortcut-car`).
//!
//! 2-Thread Zero-Drift Pipeline:
//! 1. **TCP Decode Thread**: Reads `aa-proxy-rs`'s lossless local cluster MPEG-TS tap
//!    (`127.0.0.1:12346`), skips idle `PID 0x1FFF` null packets, decodes H.264 via `rusty_h264`,
//!    crops off Zeekr's dead right 167 px bar (`633x480` -> `480x368`), and overwrites a single-slot
//!    `LatestFrame` mailbox (never blocks on Bluetooth, never drops TCP packets).
//! 2. **BT Encode & Pacer Thread** (+ tiny RFCOMM `CMD` reader thread):
//!    Lazily connects RFCOMM to `RadxaHudStream` once real frames arrive, sends `"RXFD\x02\x00"`,
//!    obeys live 5-byte `CMD` commands (`PAUSE` / `JPEG` / `H.264` + `150..750 kbps` cap), and
//!    strictly token-bucket paces `512 B` RFCOMM writes so Classic BT phone calls and OpenZeekr
//!    telemetry never starve.

mod bt;
mod http_mgmt;
mod mpegts;
mod protocol;
mod video;

use std::env;
use std::io::{self, Read};
use std::net::{SocketAddr, TcpStream};
use std::os::unix::io::RawFd;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use rusty_h264::{Decoder, YuvFrame};

use crate::bt::{
    close_fd, dial_rfcomm, parse_bdaddr, parse_uuid128, run_cmd_reader, sdp_find_rfcomm_channel,
    shutdown_fd, write_all_fd, write_paced_fd,
};
use crate::http_mgmt::{
    compute_self_sha256, probe_status, spawn_http_server, MgmtConfig, SharedMetrics,
    DEFAULT_BINARY_PATH, DEFAULT_INIT_SCRIPT, DEFAULT_LOG_PATH, DEFAULT_MAX_OTA_BYTES,
    DEFAULT_MGMT_PORT, DEFAULT_MIN_OTA_BYTES, DEFAULT_OTA_STATUS_PATH, GIT_SHA, VERSION,
};
use crate::mpegts::MpegTsDemuxer;
use crate::protocol::{
    encode_frame_into, encode_stats_payload, ControlCmd, ControlMode, FrameType, TokenBucket,
    FLAG_KEYFRAME, RXFD_PREAMBLE,
};
use crate::video::{crop_and_scale_yuv420, AdaptiveJpegEncoder, H264Transcoder, H264_TARGET_FPS};

const DEFAULT_MAC: &str = "2C:F8:EC:6F:10:65";
const DEFAULT_UUID: &str = "9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f";
const DEFAULT_SRC: &str = "127.0.0.1:12346";
const IDLE_CLOSE_AFTER: Duration = Duration::from_secs(5);
const BT_RETRY_BACKOFF: Duration = Duration::from_secs(3);
const H264_LAG_DROP_THRESHOLD_MS: u64 = 500;
const ACTIVE_STATS_INTERVAL: Duration = Duration::from_secs(2);
const PAUSED_KEEPALIVE_INTERVAL: Duration = Duration::from_secs(5);

struct Config {
    mac: String,
    bdaddr: [u8; 6],
    uuid_str: String,
    uuid_bytes: [u8; 16],
    src_addr: String,
    fixed_channel: u8,
    mgmt_port: u16,
    mgmt_key: String,
    log_path: PathBuf,
}

struct LatestFrame {
    seq: u64,
    frame: Arc<YuvFrame>,
}

struct SharedMailbox {
    latest: Mutex<Option<LatestFrame>>,
    cv: Condvar,
    /// Monotonic epoch-ms of the last decoded video frame (used to close BT after 5 s idle).
    last_active_ms: AtomicU64,
    /// Packed `ControlCmd` (updated live by RFCOMM CMD reader thread).
    packed_cmd: AtomicU32,
    /// Bumped whenever a new CMD arrives so the encoder wakes immediately from PAUSE/sleep.
    cmd_seq: AtomicU64,
    /// Signals BT worker to terminate on shutdown.
    shutdown: AtomicBool,
}

impl SharedMailbox {
    fn new() -> Self {
        Self {
            latest: Mutex::new(None),
            cv: Condvar::new(),
            last_active_ms: AtomicU64::new(0),
            packed_cmd: AtomicU32::new(ControlCmd::default().pack_u32()),
            cmd_seq: AtomicU64::new(0),
            shutdown: AtomicBool::new(false),
        }
    }

    fn publish_frame(&self, frame: YuvFrame) {
        let mut guard = self.latest.lock().unwrap();
        let next_seq = guard.as_ref().map_or(1, |f| f.seq.wrapping_add(1));
        *guard = Some(LatestFrame {
            seq: next_seq,
            frame: Arc::new(frame),
        });
        self.last_active_ms.store(now_ms(), Ordering::Relaxed);
        self.cv.notify_all();
    }

    fn clear_active(&self) {
        self.last_active_ms.store(0, Ordering::Relaxed);
        self.cv.notify_all();
    }

    fn is_stream_active(&self) -> bool {
        let last = self.last_active_ms.load(Ordering::Relaxed);
        if last == 0 {
            return false;
        }
        now_ms().saturating_sub(last) < IDLE_CLOSE_AFTER.as_millis() as u64
    }

    fn current_cmd(&self) -> ControlCmd {
        ControlCmd::unpack_u32(self.packed_cmd.load(Ordering::Relaxed))
    }

    fn update_cmd(&self, cmd: ControlCmd) {
        let packed = cmd.pack_u32();
        let prev = self.packed_cmd.swap(packed, Ordering::Relaxed);
        self.cmd_seq.fetch_add(1, Ordering::Relaxed);
        if prev != packed {
            log_msg(&format!(
                "CMD rx: mode={} cap={} kbps",
                cmd.mode.name(),
                cmd.bitrate_kbps
            ));
        }
        self.cv.notify_all();
    }

    /// Waits for a frame newer than `last_seq`, a CMD change, or `timeout`.
    fn wait_next_frame(
        &self,
        last_seq: u64,
        last_cmd_seq: u64,
        timeout: Duration,
    ) -> Option<(u64, Arc<YuvFrame>)> {
        let guard = self.latest.lock().unwrap();
        if let Some(ref cur) = *guard {
            if cur.seq != last_seq {
                return Some((cur.seq, Arc::clone(&cur.frame)));
            }
        }
        if self.cmd_seq.load(Ordering::Relaxed) != last_cmd_seq
            || self.shutdown.load(Ordering::Relaxed)
        {
            return None;
        }
        let (guard, _) = self.cv.wait_timeout(guard, timeout).unwrap();
        guard.as_ref().and_then(|cur| {
            if cur.seq != last_seq {
                Some((cur.seq, Arc::clone(&cur.frame)))
            } else {
                None
            }
        })
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as u64)
}

fn log_msg(msg: &str) {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_secs());
    let hh = (secs / 3600) % 24;
    let mm = (secs / 60) % 60;
    let ss = secs % 60;
    eprintln!("{:02}:{:02}:{:02} {}", hh, mm, ss, msg);
}

fn parse_args() -> Result<Config, String> {
    let mut mac = DEFAULT_MAC.to_string();
    let mut uuid_str = DEFAULT_UUID.to_string();
    let mut src_addr = DEFAULT_SRC.to_string();
    let mut fixed_channel: u8 = 0;
    let mut mgmt_port: u16 = DEFAULT_MGMT_PORT;
    let mut mgmt_key_override: Option<String> = None;
    let mut log_path = PathBuf::from(DEFAULT_LOG_PATH);

    let args: Vec<String> = env::args().skip(1).collect();
    if args.first().map(|s| s.as_str()) == Some("--version")
        || args.first().map(|s| s.as_str()) == Some("-version")
    {
        println!("radxa-bt-hud {} ({})", VERSION, GIT_SHA);
        std::process::exit(0);
    }
    if args.first().map(|s| s.as_str()) == Some("--probe-status") {
        let addr = args.get(1).map(|s| s.as_str()).unwrap_or("127.0.0.1:8765");
        let key = args.get(2).map(|s| s.as_str()).unwrap_or("");
        let expected_sha = args.get(3).map(|s| s.as_str()).unwrap_or("");
        std::process::exit(if probe_status(addr, key, expected_sha) {
            0
        } else {
            1
        });
    }

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        let trimmed = arg.trim_start_matches('-');
        let (key, val_opt) = match trimmed.split_once('=') {
            Some((k, v)) => (k, Some(v.to_string())),
            None => (trimmed, None),
        };
        let next_val = |idx: &mut usize, inline: Option<String>| -> Result<String, String> {
            if let Some(v) = inline {
                return Ok(v);
            }
            *idx += 1;
            args.get(*idx)
                .cloned()
                .ok_or_else(|| format!("missing value for -{}", key))
        };
        match key {
            "mac" => mac = next_val(&mut i, val_opt)?,
            "uuid" => uuid_str = next_val(&mut i, val_opt)?,
            "src" => src_addr = next_val(&mut i, val_opt)?,
            "channel" => {
                let s = next_val(&mut i, val_opt)?;
                fixed_channel = s
                    .parse::<u8>()
                    .map_err(|_| format!("invalid -channel {:?}", s))?;
            }
            "mgmt-port" => {
                let s = next_val(&mut i, val_opt)?;
                mgmt_port = s
                    .parse::<u16>()
                    .map_err(|_| format!("invalid -mgmt-port {:?}", s))?;
            }
            "mgmt-key" => mgmt_key_override = Some(next_val(&mut i, val_opt)?),
            "log-path" => log_path = PathBuf::from(next_val(&mut i, val_opt)?),
            "version" => {
                println!("radxa-bt-hud {} ({})", VERSION, GIT_SHA);
                std::process::exit(0);
            }
            "h" | "help" => {
                eprintln!(
                    "Usage: radxa-bt-hud [-mac MAC] [-uuid UUID] [-src HOST:PORT] [-channel 0..30] [-mgmt-port 8765] [-mgmt-key KEY] [-log-path PATH] [--version]"
                );
                std::process::exit(0);
            }
            other => return Err(format!("unknown flag: -{}", other)),
        }
        i += 1;
    }

    let bdaddr = parse_bdaddr(&mac).map_err(|e| format!("invalid -mac {:?}: {}", mac, e))?;
    let uuid_bytes =
        parse_uuid128(&uuid_str).map_err(|e| format!("invalid -uuid {:?}: {}", uuid_str, e))?;
    let mgmt_key = MgmtConfig::resolve_auth_key(mgmt_key_override);
    Ok(Config {
        mac: mac.to_uppercase(),
        bdaddr,
        uuid_str,
        uuid_bytes,
        src_addr,
        fixed_channel,
        mgmt_port,
        mgmt_key,
        log_path,
    })
}

fn main() {
    let cfg = match parse_args() {
        Ok(c) => Arc::new(c),
        Err(e) => {
            eprintln!("error: {}", e);
            std::process::exit(2);
        }
    };

    let self_sha = compute_self_sha256();
    log_msg(&format!(
        "radxa-bt-hud v{} ({}) starting: src={} target={} uuid={} mgmt_port={} sha={}",
        VERSION,
        GIT_SHA,
        cfg.src_addr,
        cfg.mac,
        cfg.uuid_str,
        cfg.mgmt_port,
        &self_sha[..self_sha.len().min(12)]
    ));

    let mailbox = Arc::new(SharedMailbox::new());
    let metrics = Arc::new(SharedMetrics::new(self_sha));

    if cfg.mgmt_port > 0 {
        let mgmt_cfg = Arc::new(MgmtConfig {
            bind_addr: format!("0.0.0.0:{}", cfg.mgmt_port),
            port: cfg.mgmt_port,
            auth_key: cfg.mgmt_key.clone(),
            log_path: cfg.log_path.clone(),
            binary_path: PathBuf::from(DEFAULT_BINARY_PATH),
            init_script: PathBuf::from(DEFAULT_INIT_SCRIPT),
            ota_status_path: PathBuf::from(DEFAULT_OTA_STATUS_PATH),
            min_ota_bytes: DEFAULT_MIN_OTA_BYTES,
            max_ota_bytes: DEFAULT_MAX_OTA_BYTES,
        });
        let _http_handle = spawn_http_server(mgmt_cfg, Arc::clone(&metrics), log_msg);
    }

    // Thread 2: BT Encode + Token-Bucket Pacer worker (lazily opens RFCOMM while video is active)
    let bt_cfg = Arc::clone(&cfg);
    let bt_mailbox = Arc::clone(&mailbox);
    let bt_metrics = Arc::clone(&metrics);
    let _bt_handle = thread::Builder::new()
        .name("bt-pacer-enc".to_string())
        .spawn(move || run_bt_worker(bt_cfg, bt_mailbox, bt_metrics))
        .expect("spawn bt worker");

    // Thread 1 (main): TCP MPEG-TS reader + H.264 decoder + crop/downscale -> single-slot mailbox
    loop {
        if let Err(err) = run_tcp_decode_loop(&cfg.src_addr, &mailbox, &metrics) {
            log_msg(&format!("TCP source loop ended: {}", err));
        }
        mailbox.clear_active();
        metrics.update_stream_active(false);
        thread::sleep(Duration::from_secs(2));
    }
}

fn run_tcp_decode_loop(
    src_addr: &str,
    mailbox: &SharedMailbox,
    metrics: &SharedMetrics,
) -> io::Result<()> {
    let sock_addr: SocketAddr = src_addr
        .parse()
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, format!("bad src: {}", e)))?;
    let mut conn = TcpStream::connect_timeout(&sock_addr, Duration::from_secs(3))?;
    conn.set_read_timeout(Some(Duration::from_secs(2)))?;
    let _ = conn.set_nodelay(true);

    let mut demux = MpegTsDemuxer::new();
    let mut decoder = Decoder::new();
    let mut buf = [0u8; mpegts::TS_PACKET_SIZE * 32];
    let mut decoded_count: u64 = 0;

    loop {
        match conn.read(&mut buf) {
            Ok(0) => return Ok(()),
            Ok(n) => {
                demux.feed(&buf[..n], |au| {
                    match decoder.decode(au) {
                        Ok(Some(raw_frame)) => {
                            let scaled = crop_and_scale_yuv420(&raw_frame);
                            decoder.recycle_frame(raw_frame);
                            mailbox.publish_frame(scaled);
                            metrics.update_stream_active(true);
                            decoded_count += 1;
                            if decoded_count == 1 {
                                log_msg("decoded first Waze cluster frame -> mailbox active");
                            }
                        }
                        Ok(None) => {}
                        Err(_) => {
                            // Ignore mid-stream join pre-IDR errors until first keyframe arrives
                        }
                    }
                });
            }
            Err(ref e)
                if e.kind() == io::ErrorKind::WouldBlock
                    || e.kind() == io::ErrorKind::TimedOut =>
            {
                metrics.update_stream_active(mailbox.is_stream_active());
                continue;
            }
            Err(e) => return Err(e),
        }
    }
}

fn run_bt_worker(cfg: Arc<Config>, mailbox: Arc<SharedMailbox>, metrics: Arc<SharedMetrics>) {
    let mut last_attempt = Instant::now() - BT_RETRY_BACKOFF;

    while !mailbox.shutdown.load(Ordering::Relaxed) {
        if !mailbox.is_stream_active() {
            metrics.update_stream_active(false);
            let guard = mailbox.latest.lock().unwrap();
            let _ = mailbox
                .cv
                .wait_timeout(guard, Duration::from_millis(500))
                .unwrap();
            continue;
        }

        if last_attempt.elapsed() < BT_RETRY_BACKOFF {
            thread::sleep(Duration::from_millis(250));
            continue;
        }
        last_attempt = Instant::now();

        match open_rfcomm_session(&cfg) {
            Ok((fd, ch)) => {
                log_msg(&format!("BT RFCOMM connected (ch={}, proto=RXFD v2)", ch));
                metrics.update_bt_connected(true);
                run_bt_session(fd, &mailbox, &metrics);
                metrics.update_bt_connected(false);
                log_msg("BT RFCOMM session closed");
            }
            Err(e) => {
                log_msg(&format!("BT RFCOMM connect failed: {}", e));
            }
        }
    }
}

fn open_rfcomm_session(cfg: &Config) -> io::Result<(RawFd, u8)> {
    let ch = if cfg.fixed_channel > 0 {
        cfg.fixed_channel
    } else {
        let resolved = sdp_find_rfcomm_channel(cfg.bdaddr, cfg.uuid_bytes)?;
        log_msg(&format!(
            "SDP resolved RadxaHudStream -> RFCOMM channel {}",
            resolved
        ));
        resolved
    };

    let fd = dial_rfcomm(cfg.bdaddr, ch)?;
    if let Err(e) = write_all_fd(fd, &RXFD_PREAMBLE) {
        close_fd(fd);
        return Err(io::Error::new(
            e.kind(),
            format!("write RXFD preamble: {}", e),
        ));
    }
    Ok((fd, ch))
}

fn run_bt_session(fd: RawFd, mailbox: &Arc<SharedMailbox>, metrics: &SharedMetrics) {
    let session_closed = Arc::new(AtomicBool::new(false));

    // Spawn lightweight RFCOMM CMD back-channel reader thread
    let reader_closed = Arc::clone(&session_closed);
    let reader_mailbox = Arc::clone(mailbox);
    let reader_handle = thread::Builder::new()
        .name("bt-cmd-rx".to_string())
        .spawn(move || {
            run_cmd_reader(
                fd,
                || reader_closed.load(Ordering::Relaxed),
                |cmd| reader_mailbox.update_cmd(cmd),
            );
            reader_closed.store(true, Ordering::Relaxed);
            reader_mailbox.cv.notify_all();
        })
        .expect("spawn cmd reader");

    // Brief 120 ms grace wait for car's initial 5-byte CMD so we start in the user's chosen codec immediately
    let initial_cmd_seq = mailbox.cmd_seq.load(Ordering::Relaxed);
    {
        let guard = mailbox.latest.lock().unwrap();
        let _ = mailbox
            .cv
            .wait_timeout(guard, Duration::from_millis(120))
            .unwrap();
    }

    let mut cur_cmd = mailbox.current_cmd();
    let mut last_cmd_seq = mailbox.cmd_seq.load(Ordering::Relaxed);
    if last_cmd_seq == initial_cmd_seq {
        log_msg(&format!(
            "No initial CMD within 120ms -> defaulting to {} @ {} kbps",
            cur_cmd.mode.name(),
            cur_cmd.bitrate_kbps
        ));
    }

    let mut bucket = TokenBucket::new(cur_cmd.bitrate_kbps, Instant::now());
    let mut jpeg_enc = AdaptiveJpegEncoder::new();
    let mut h264_enc: Option<H264Transcoder> = None;
    let mut jpeg_buf = Vec::with_capacity(16 * 1024);
    let mut wire_buf = Vec::with_capacity(24 * 1024);

    let mut last_frame_seq: u64 = 0;
    let mut prev_mode = cur_cmd.mode;
    let mut last_h264_encode = Instant::now() - Duration::from_secs(1);
    let h264_frame_interval = Duration::from_secs_f32(1.0 / H264_TARGET_FPS);

    // Telemetry window (15 s log, 2 s RXFD stats packet)
    let mut win_bytes: u64 = 0;
    let mut win_frames: u64 = 0;
    let mut win_drops: u64 = 0;
    let mut win_start = Instant::now();
    let mut last_stats_sent = Instant::now();
    let mut last_log_at = Instant::now();

    let abort_check = || session_closed.load(Ordering::Relaxed);

    while !session_closed.load(Ordering::Relaxed) && mailbox.is_stream_active() {
        // React immediately to any live CMD update (codec toggle, bitrate slider, or PAUSE/RESUME)
        let cmd_seq = mailbox.cmd_seq.load(Ordering::Relaxed);
        if cmd_seq != last_cmd_seq {
            let next_cmd = mailbox.current_cmd();
            last_cmd_seq = cmd_seq;
            if next_cmd.bitrate_kbps != cur_cmd.bitrate_kbps {
                bucket.set_bitrate_kbps(next_cmd.bitrate_kbps, Instant::now());
                if let Some(ref mut enc) = h264_enc {
                    let _ = enc.update_bitrate(next_cmd.bitrate_kbps);
                }
            }
            if next_cmd.mode != cur_cmd.mode {
                bucket.reset(Instant::now());
                if next_cmd.mode == ControlMode::H264 {
                    // Force fresh SPS+PPS + IDR immediately on switch into H.264 (<0.5 s)
                    match h264_enc {
                        Some(ref mut enc) => {
                            let _ = enc.reset(next_cmd.bitrate_kbps);
                        }
                        None => match H264Transcoder::new(next_cmd.bitrate_kbps) {
                            Ok(enc) => h264_enc = Some(enc),
                            Err(e) => log_msg(&format!("H264 encoder init error: {}", e)),
                        },
                    }
                    // Allow re-encoding the latest cached frame right away even if Waze is stationary!
                    last_frame_seq = 0;
                } else if next_cmd.mode == ControlMode::Jpeg {
                    last_frame_seq = 0;
                }
                prev_mode = cur_cmd.mode;
            }
            cur_cmd = next_cmd;
        }

        // PAUSE mode (OpenZeekr bulk BT yield): hold socket open idle, 0 video bytes sent
        if cur_cmd.mode == ControlMode::Pause {
            if last_stats_sent.elapsed() >= PAUSED_KEEPALIVE_INTERVAL {
                let payload = encode_stats_payload(0, 0, 0, ControlMode::Pause);
                encode_frame_into(&mut wire_buf, FrameType::Stats, 0, &payload);
                if write_all_fd(fd, &wire_buf).is_err() {
                    break;
                }
                last_stats_sent = Instant::now();
            }
            let guard = mailbox.latest.lock().unwrap();
            let _ = mailbox
                .cv
                .wait_timeout(guard, Duration::from_millis(100))
                .unwrap();
            continue;
        }

        // If we just resumed from PAUSE into H.264, force immediate SPS+PPS + IDR
        if prev_mode == ControlMode::Pause && cur_cmd.mode == ControlMode::H264 {
            if let Some(ref mut enc) = h264_enc {
                let _ = enc.reset(cur_cmd.bitrate_kbps);
            }
            prev_mode = cur_cmd.mode;
        }

        // In H.264 mode, pace frame sampling cleanly to ~15 fps
        if cur_cmd.mode == ControlMode::H264 {
            let since = last_h264_encode.elapsed();
            if since < h264_frame_interval {
                let wait = (h264_frame_interval - since).min(Duration::from_millis(40));
                thread::sleep(wait);
                continue;
            }
        }

        let Some((seq, frame)) =
            mailbox.wait_next_frame(last_frame_seq, last_cmd_seq, Duration::from_millis(200))
        else {
            // Send lightweight keepalive if Waze is stationary (0 delta frames) so car idle watchdog stays happy
            if last_stats_sent.elapsed() >= ACTIVE_STATS_INTERVAL {
                let payload = encode_stats_payload(0, 0, 0, cur_cmd.mode);
                encode_frame_into(&mut wire_buf, FrameType::Stats, 0, &payload);
                if write_all_fd(fd, &wire_buf).is_err() {
                    break;
                }
                last_stats_sent = Instant::now();
            }
            continue;
        };
        last_frame_seq = seq;

        match cur_cmd.mode {
            ControlMode::Jpeg => {
                if let Err(e) = jpeg_enc.encode_into(&frame, cur_cmd.bitrate_kbps, &mut jpeg_buf) {
                    log_msg(&format!("JPEG encode err: {}", e));
                    continue;
                }
                encode_frame_into(&mut wire_buf, FrameType::Jpeg, 0, &jpeg_buf);
                match write_paced_fd(fd, &wire_buf, &mut bucket, abort_check) {
                    Ok(_) => {
                        win_bytes += wire_buf.len() as u64;
                        win_frames += 1;
                    }
                    Err(e) => {
                        log_msg(&format!("BT RFCOMM JPEG write ended: {}", e));
                        break;
                    }
                }
            }
            ControlMode::H264 => {
                if h264_enc.is_none() {
                    match H264Transcoder::new(cur_cmd.bitrate_kbps) {
                        Ok(enc) => h264_enc = Some(enc),
                        Err(e) => {
                            log_msg(&format!("H264 encoder init error: {}", e));
                            continue;
                        }
                    }
                }
                let enc = h264_enc.as_mut().unwrap();

                // GOP-safe lag guard: if BT is >500 ms behind budget, drop remaining P-frames cleanly
                if bucket.lag_ms(Instant::now()) > H264_LAG_DROP_THRESHOLD_MS
                    && !enc.is_awaiting_idr()
                {
                    enc.notify_bt_lag_drop();
                    win_drops += 1;
                    continue;
                }

                last_h264_encode = Instant::now();
                let Some(au) = enc.encode_frame(&frame) else {
                    win_drops += 1;
                    continue;
                };

                // Always emit explicit SPS+PPS (type 0x02) right before every IDR
                if let Some(ref cfg_bytes) = au.sps_pps {
                    encode_frame_into(&mut wire_buf, FrameType::H264Config, 0, cfg_bytes);
                    match write_paced_fd(fd, &wire_buf, &mut bucket, abort_check) {
                        Ok(_) => win_bytes += wire_buf.len() as u64,
                        Err(e) => {
                            log_msg(&format!("BT RFCOMM SPS/PPS write ended: {}", e));
                            break;
                        }
                    }
                }

                let flags = if au.is_idr { FLAG_KEYFRAME } else { 0 };
                encode_frame_into(&mut wire_buf, FrameType::H264Au, flags, &au.slice_au);
                match write_paced_fd(fd, &wire_buf, &mut bucket, abort_check) {
                    Ok(kernel_write_stall) => {
                        win_bytes += wire_buf.len() as u64;
                        win_frames += 1;
                        if !au.is_idr
                            && kernel_write_stall.as_millis() as u64 > H264_LAG_DROP_THRESHOLD_MS
                        {
                            enc.notify_bt_lag_drop();
                        }
                    }
                    Err(e) => {
                        log_msg(&format!("BT RFCOMM H264 write ended: {}", e));
                        break;
                    }
                }
            }
            ControlMode::Pause => {}
        }

        // Emit periodic 8-byte RXFD stats packet every 2 s + human log every 15 s
        if last_stats_sent.elapsed() >= ACTIVE_STATS_INTERVAL {
            let secs = win_start.elapsed().as_secs_f64().max(0.1);
            let fps = (win_frames as f64) / secs;
            let kbps = ((win_bytes as f64) * 8.0) / (secs * 1000.0);
            let fps_x10 = (fps * 10.0).round().min(600.0) as u16;
            let kbps_u16 = kbps.round().min(u16::MAX as f64) as u16;
            metrics.update_stats(
                cur_cmd.mode,
                cur_cmd.bitrate_kbps,
                fps_x10,
                kbps_u16,
                win_drops.min(u32::MAX as u64) as u32,
                jpeg_enc.quality(),
            );
            let payload = encode_stats_payload(
                fps_x10,
                win_drops.min(u16::MAX as u64) as u16,
                kbps_u16,
                cur_cmd.mode,
            );
            encode_frame_into(&mut wire_buf, FrameType::Stats, 0, &payload);
            if write_all_fd(fd, &wire_buf).is_err() {
                break;
            }
            last_stats_sent = Instant::now();

            if last_log_at.elapsed() >= Duration::from_secs(15) {
                log_msg(&format!(
                    "BT HUD [{} cap={}k]: {:.1} fps, {:.0} kbps, drops={}, jpegQ={}",
                    cur_cmd.mode.name(),
                    cur_cmd.bitrate_kbps,
                    fps,
                    kbps,
                    win_drops,
                    jpeg_enc.quality()
                ));
                win_bytes = 0;
                win_frames = 0;
                win_drops = 0;
                win_start = Instant::now();
                last_log_at = Instant::now();
            }
        }
    }

    session_closed.store(true, Ordering::Relaxed);
    shutdown_fd(fd);
    let _ = reader_handle.join();
    close_fd(fd);
}
