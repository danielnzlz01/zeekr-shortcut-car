//! Full-duplex wire protocol (`RXFD\x02\x00` + 5-byte `CMD` back-channel) and strict
//! token-bucket bitrate pacer for Classic Bluetooth RFCOMM coexistence.

use std::time::{Duration, Instant};

/// 6-byte stream preamble sent by Radxa immediately after RFCOMM connect.
pub const RXFD_PREAMBLE: [u8; 6] = [b'R', b'X', b'F', b'D', 0x02, 0x00];

/// 5-byte car -> Radxa control command magic prefix.
pub const CMD_MAGIC: [u8; 3] = [b'C', b'M', b'D'];

/// Bitrate clamp bounds (in kbps) matching the car app's 150..=750 kbps slider.
pub const MIN_BITRATE_KBPS: u16 = 150;
pub const MAX_BITRATE_KBPS: u16 = 750;
pub const DEFAULT_BITRATE_KBPS: u16 = 350;

/// Small RFCOMM write size (matches CarBtBridgeServer.WRITE_CHUNK_BYTES) so HCI TX
/// queues never starve HFP calls or OpenZeekr telemetry.
pub const RFCOMM_PACED_CHUNK_BYTES: usize = 512;

/// Maximum token-bucket burst (2 KB) to prevent dumping multi-frame bursts into HCI.
pub const TOKEN_BUCKET_MAX_BURST_BYTES: f64 = 2048.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum FrameType {
    /// Independent 480x368 JPEG frame (167 px Zeekr cluster right bar already cropped).
    Jpeg = 0x01,
    /// H.264 Annex-B codec config (SPS + PPS).
    H264Config = 0x02,
    /// H.264 Annex-B Access Unit (`flags & FLAG_KEYFRAME` = IDR).
    H264Au = 0x03,
    /// Lightweight keepalive / Radxa telemetry payload.
    Stats = 0x04,
}

pub const FLAG_KEYFRAME: u8 = 0x01;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ControlMode {
    /// Auto-yield during OpenZeekr bulk BT transfer: hold socket open, send 0 video bytes.
    Pause = 0x00,
    /// Independent paced JPEG frames (safe, immune to BT corruption).
    Jpeg = 0x01,
    /// Re-encoded Constrained Baseline H.264 (smooth, 2 s GOP, GOP-safe drops).
    H264 = 0x02,
}

impl ControlMode {
    pub fn from_byte(b: u8) -> Option<Self> {
        match b {
            0x00 => Some(Self::Pause),
            0x01 => Some(Self::Jpeg),
            0x02 => Some(Self::H264),
            _ => None,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::Pause => "PAUSE",
            Self::Jpeg => "JPEG",
            Self::H264 => "H.264",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ControlCmd {
    pub mode: ControlMode,
    pub bitrate_kbps: u16,
}

impl Default for ControlCmd {
    fn default() -> Self {
        Self {
            mode: ControlMode::Jpeg,
            bitrate_kbps: DEFAULT_BITRATE_KBPS,
        }
    }
}

impl ControlCmd {
    /// Encodes into the 5-byte wire packet `['C','M','D', mode, rate_kbps_div10]`.
    #[cfg(test)]
    pub fn encode(self) -> [u8; 5] {
        let clamped = self.bitrate_kbps.clamp(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS);
        let div10 = ((clamped + 5) / 10).clamp(15, 75) as u8;
        [CMD_MAGIC[0], CMD_MAGIC[1], CMD_MAGIC[2], self.mode as u8, div10]
    }

    /// Parses a 5-byte `CMD` packet. Returns `None` if magic or mode byte is invalid.
    pub fn decode(buf: &[u8]) -> Option<Self> {
        if buf.len() < 5 || buf[0..3] != CMD_MAGIC {
            return None;
        }
        let mode = ControlMode::from_byte(buf[3])?;
        let kbps = (u16::from(buf[4]) * 10).clamp(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS);
        Some(Self {
            mode,
            bitrate_kbps: kbps,
        })
    }

    /// Packs mode + bitrate into a single u32 for lock-free atomic sharing across threads.
    pub fn pack_u32(self) -> u32 {
        ((self.mode as u32) << 16) | u32::from(self.bitrate_kbps)
    }

    pub fn unpack_u32(v: u32) -> Self {
        let mode = ControlMode::from_byte(((v >> 16) & 0xFF) as u8).unwrap_or(ControlMode::Jpeg);
        let kbps = ((v & 0xFFFF) as u16).clamp(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS);
        Self {
            mode,
            bitrate_kbps: kbps,
        }
    }
}

/// Encodes a framed `RXFD` packet: `[1B type][1B flags][4B big-endian length][payload]`.
pub fn encode_frame_into(out: &mut Vec<u8>, ftype: FrameType, flags: u8, payload: &[u8]) {
    out.clear();
    out.reserve(6 + payload.len());
    out.push(ftype as u8);
    out.push(flags);
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
}

/// Encodes a compact 8-byte `FrameType::Stats` payload:
/// `[u16 encode_fps_x10][u16 dropped_frames][u16 actual_kbps][u8 active_mode][u8 flags]`.
pub fn encode_stats_payload(
    encode_fps_x10: u16,
    dropped_frames: u16,
    actual_kbps: u16,
    mode: ControlMode,
) -> [u8; 8] {
    let mut out = [0u8; 8];
    out[0..2].copy_from_slice(&encode_fps_x10.to_be_bytes());
    out[2..4].copy_from_slice(&dropped_frames.to_be_bytes());
    out[4..6].copy_from_slice(&actual_kbps.to_be_bytes());
    out[6] = mode as u8;
    out[7] = 0;
    out
}

/// Strict token-bucket pacer operating in bytes/sec with bounded burst capacity.
#[derive(Debug, Clone)]
pub struct TokenBucket {
    bytes_per_sec: f64,
    max_burst: f64,
    tokens: f64,
    last_refill: Instant,
}

impl TokenBucket {
    pub fn new(bitrate_kbps: u16, now: Instant) -> Self {
        let rate = Self::kbps_to_bytes_per_sec(bitrate_kbps);
        Self {
            bytes_per_sec: rate,
            max_burst: TOKEN_BUCKET_MAX_BURST_BYTES,
            tokens: TOKEN_BUCKET_MAX_BURST_BYTES,
            last_refill: now,
        }
    }

    #[inline]
    pub fn kbps_to_bytes_per_sec(bitrate_kbps: u16) -> f64 {
        let clamped = bitrate_kbps.clamp(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS);
        (f64::from(clamped) * 1000.0) / 8.0
    }

    pub fn set_bitrate_kbps(&mut self, bitrate_kbps: u16, now: Instant) {
        self.refill(now);
        self.bytes_per_sec = Self::kbps_to_bytes_per_sec(bitrate_kbps);
    }

    pub fn reset(&mut self, now: Instant) {
        self.tokens = self.max_burst;
        self.last_refill = now;
    }

    pub fn refill(&mut self, now: Instant) {
        let dt = now.saturating_duration_since(self.last_refill).as_secs_f64();
        if dt > 0.0 {
            self.tokens = (self.tokens + dt * self.bytes_per_sec).min(self.max_burst);
            self.last_refill = now;
        }
    }

    /// Consumes `bytes` tokens and returns how long the caller must wait before sending
    /// (zero when tokens are immediately available). Allows controlled negative debt for
    /// a chunk so callers pace accurately without spinning.
    pub fn take_and_wait(&mut self, bytes: usize, now: Instant) -> Duration {
        self.refill(now);
        self.tokens -= bytes as f64;
        if self.tokens >= 0.0 {
            Duration::ZERO
        } else {
            let deficit = -self.tokens;
            Duration::from_secs_f64(deficit / self.bytes_per_sec)
        }
    }

    /// Returns how far behind schedule the bucket currently is (in milliseconds).
    pub fn lag_ms(&mut self, now: Instant) -> u64 {
        self.refill(now);
        if self.tokens >= 0.0 {
            0
        } else {
            ((-self.tokens / self.bytes_per_sec) * 1000.0) as u64
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cmd_roundtrip_and_clamping() {
        let cmd = ControlCmd {
            mode: ControlMode::H264,
            bitrate_kbps: 350,
        };
        let raw = cmd.encode();
        assert_eq!(raw, [b'C', b'M', b'D', 0x02, 35]);
        assert_eq!(ControlCmd::decode(&raw), Some(cmd));

        // Clamp low/high out-of-range rates cleanly
        assert_eq!(
            ControlCmd::decode(&[b'C', b'M', b'D', 0x01, 5]),
            Some(ControlCmd {
                mode: ControlMode::Jpeg,
                bitrate_kbps: MIN_BITRATE_KBPS
            })
        );
        assert_eq!(
            ControlCmd::decode(&[b'C', b'M', b'D', 0x00, 200]),
            Some(ControlCmd {
                mode: ControlMode::Pause,
                bitrate_kbps: MAX_BITRATE_KBPS
            })
        );
        assert_eq!(ControlCmd::decode(&[b'B', b'A', b'D', 0x01, 35]), None);
        assert_eq!(ControlCmd::decode(&[b'C', b'M', b'D', 0x09, 35]), None);
    }

    #[test]
    fn frame_encoding_header_matches_spec() {
        let mut buf = Vec::new();
        encode_frame_into(&mut buf, FrameType::H264Au, FLAG_KEYFRAME, &[1, 2, 3, 4]);
        assert_eq!(buf, vec![0x03, 0x01, 0x00, 0x00, 0x00, 0x04, 1, 2, 3, 4]);
    }

    #[test]
    fn token_bucket_paces_strictly_at_target_kbps() {
        let t0 = Instant::now();
        // 320 kbps = 40,000 B/s
        let mut tb = TokenBucket::new(320, t0);
        // Initial burst of 2048 B is immediate
        assert_eq!(tb.take_and_wait(2048, t0), Duration::ZERO);
        // Next 4000 B must wait exactly 100 ms at 40,000 B/s
        let wait = tb.take_and_wait(4000, t0);
        assert!(
            (wait.as_millis() as i64 - 100).abs() <= 2,
            "expected ~100ms wait, got {:?}",
            wait
        );
        // After advancing 100 ms, lag returns to 0
        assert_eq!(tb.lag_ms(t0 + Duration::from_millis(100)), 0);
    }
}
