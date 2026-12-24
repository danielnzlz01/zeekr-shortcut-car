//! Minimal pure-Rust MPEG-TS -> H.264 Annex-B demuxer for `aa-proxy-rs`'s local TCP tap.
//!
//! Skips `PID 0x1FFF` null stuffing packets (so Bluetooth stays idle when AA is inactive),
//! discovers the H.264 video ES PID from PAT/PMT (with mid-stream fallback), reassembles PES
//! payloads, and delivers complete Annex-B access units.

pub const TS_PACKET_SIZE: usize = 188;
pub const TS_SYNC_BYTE: u8 = 0x47;
pub const PID_PAT: u16 = 0x0000;
pub const PID_NULL: u16 = 0x1FFF;
const STREAM_TYPE_H264: u8 = 0x1B;
const MAX_PES_BYTES: usize = 2 * 1024 * 1024;

pub struct MpegTsDemuxer {
    staging: Vec<u8>,
    pmt_pid: Option<u16>,
    video_pid: Option<u16>,
    pes_buf: Vec<u8>,
    in_pes: bool,
}

impl Default for MpegTsDemuxer {
    fn default() -> Self {
        Self::new()
    }
}

impl MpegTsDemuxer {
    pub fn new() -> Self {
        Self {
            staging: Vec::with_capacity(TS_PACKET_SIZE * 64),
            pmt_pid: None,
            video_pid: None,
            pes_buf: Vec::with_capacity(64 * 1024),
            in_pes: false,
        }
    }

    #[cfg(test)]
    pub fn pmt_pid(&self) -> Option<u16> {
        self.pmt_pid
    }

    #[cfg(test)]
    pub fn video_pid(&self) -> Option<u16> {
        self.video_pid
    }

    /// Feeds arbitrary bytes from the TCP socket and calls `on_access_unit` for every
    /// completed H.264 Annex-B access unit. Returns `true` if any active (non-null) video
    /// packet was observed in this batch.
    pub fn feed<F>(&mut self, data: &[u8], mut on_access_unit: F) -> bool
    where
        F: FnMut(&[u8]),
    {
        if !data.is_empty() {
            self.staging.extend_from_slice(data);
        }
        let mut saw_active_video = false;
        let mut off = 0usize;

        while self.staging.len() - off >= TS_PACKET_SIZE {
            if self.staging[off] != TS_SYNC_BYTE {
                if let Some(pos) = self.staging[off + 1..].iter().position(|&b| b == TS_SYNC_BYTE) {
                    off += 1 + pos;
                    if self.staging.len() - off < TS_PACKET_SIZE {
                        break;
                    }
                } else {
                    off = self.staging.len();
                    break;
                }
            }
            let mut pkt = [0u8; TS_PACKET_SIZE];
            pkt.copy_from_slice(&self.staging[off..off + TS_PACKET_SIZE]);
            off += TS_PACKET_SIZE;

            if self.process_packet(&pkt, &mut on_access_unit) {
                saw_active_video = true;
            }
        }

        if off > 0 {
            self.staging.drain(..off);
        }
        saw_active_video
    }

    /// Flushes any pending PES buffer as a final Annex-B access unit.
    #[cfg(test)]
    pub fn flush<F>(&mut self, mut on_access_unit: F)
    where
        F: FnMut(&[u8]),
    {
        self.emit_pending_pes(&mut on_access_unit);
    }

    fn process_packet<F>(&mut self, pkt: &[u8; TS_PACKET_SIZE], on_au: &mut F) -> bool
    where
        F: FnMut(&[u8]),
    {
        let pusi = (pkt[1] & 0x40) != 0;
        let pid = (u16::from(pkt[1] & 0x1F) << 8) | u16::from(pkt[2]);
        if pid == PID_NULL {
            return false;
        }

        let afc = (pkt[3] >> 4) & 0x03;
        if afc == 0 || afc == 2 {
            return false; // No payload
        }
        let mut pos = 4usize;
        if afc == 3 {
            let af_len = usize::from(pkt[4]);
            pos = 5 + af_len;
        }
        if pos >= TS_PACKET_SIZE {
            return false;
        }
        let payload = &pkt[pos..];

        if pid == PID_PAT {
            if pusi {
                if let Some(pmt) = parse_pat_pmt_pid(payload) {
                    self.pmt_pid = Some(pmt);
                }
            }
            return false;
        }

        if Some(pid) == self.pmt_pid {
            if pusi {
                if let Some(vpid) = parse_pmt_h264_pid(payload) {
                    self.video_pid = Some(vpid);
                }
            }
            return false;
        }

        // Mid-stream join fallback: detect video PES start code 00 00 01 E0..EF
        if self.video_pid.is_none()
            && pusi
            && payload.len() >= 4
            && payload[0] == 0x00
            && payload[1] == 0x00
            && payload[2] == 0x01
            && (payload[3] & 0xF0) == 0xE0
        {
            self.video_pid = Some(pid);
        }

        if Some(pid) != self.video_pid {
            return false;
        }

        if pusi {
            self.emit_pending_pes(on_au);
            self.pes_buf.clear();
            self.in_pes = true;
        }
        if self.in_pes {
            if self.pes_buf.len() + payload.len() <= MAX_PES_BYTES {
                self.pes_buf.extend_from_slice(payload);
            } else {
                // Guard against corrupted unbounded PES
                self.pes_buf.clear();
                self.in_pes = false;
            }
        }
        true
    }

    fn emit_pending_pes<F>(&mut self, on_au: &mut F)
    where
        F: FnMut(&[u8]),
    {
        if !self.in_pes || self.pes_buf.len() < 9 {
            self.pes_buf.clear();
            self.in_pes = false;
            return;
        }
        if self.pes_buf[0] == 0x00
            && self.pes_buf[1] == 0x00
            && self.pes_buf[2] == 0x01
            && (self.pes_buf[3] & 0xF0) == 0xE0
        {
            let hdr_data_len = usize::from(self.pes_buf[8]);
            let es_start = 9 + hdr_data_len;
            if es_start < self.pes_buf.len() {
                on_au(&self.pes_buf[es_start..]);
            }
        }
        self.pes_buf.clear();
        self.in_pes = false;
    }
}

fn parse_pat_pmt_pid(payload: &[u8]) -> Option<u16> {
    if payload.is_empty() {
        return None;
    }
    let ptr = usize::from(payload[0]);
    let sec = 1 + ptr;
    if sec + 12 > payload.len() || payload[sec] != 0x00 {
        return None;
    }
    let sec_len = (usize::from(payload[sec + 1] & 0x0F) << 8) | usize::from(payload[sec + 2]);
    let sec_end = (sec + 3 + sec_len.saturating_sub(4)).min(payload.len());
    let mut p = sec + 8;
    while p + 4 <= sec_end {
        let prog = (u16::from(payload[p]) << 8) | u16::from(payload[p + 1]);
        let pid = (u16::from(payload[p + 2] & 0x1F) << 8) | u16::from(payload[p + 3]);
        if prog != 0 && pid != 0 && pid != PID_NULL {
            return Some(pid);
        }
        p += 4;
    }
    None
}

fn parse_pmt_h264_pid(payload: &[u8]) -> Option<u16> {
    if payload.is_empty() {
        return None;
    }
    let ptr = usize::from(payload[0]);
    let sec = 1 + ptr;
    if sec + 12 > payload.len() || payload[sec] != 0x02 {
        return None;
    }
    let sec_len = (usize::from(payload[sec + 1] & 0x0F) << 8) | usize::from(payload[sec + 2]);
    let sec_end = (sec + 3 + sec_len.saturating_sub(4)).min(payload.len());
    let prog_info_len =
        (usize::from(payload[sec + 10] & 0x0F) << 8) | usize::from(payload[sec + 11]);
    let mut p = sec + 12 + prog_info_len;
    while p + 5 <= sec_end {
        let stream_type = payload[p];
        let es_pid = (u16::from(payload[p + 1] & 0x1F) << 8) | u16::from(payload[p + 2]);
        let es_info_len = (usize::from(payload[p + 3] & 0x0F) << 8) | usize::from(payload[p + 4]);
        if stream_type == STREAM_TYPE_H264 && es_pid != 0 && es_pid != PID_NULL {
            return Some(es_pid);
        }
        p += 5 + es_info_len;
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_ts(pid: u16, pusi: bool, payload: &[u8], cc: u8) -> [u8; 188] {
        let mut pkt = [0xFFu8; 188];
        pkt[0] = TS_SYNC_BYTE;
        pkt[1] = (if pusi { 0x40 } else { 0x00 }) | ((pid >> 8) as u8 & 0x1F);
        pkt[2] = (pid & 0xFF) as u8;
        let stuff = 184 - payload.len();
        if stuff == 0 {
            pkt[3] = 0x10 | (cc & 0x0F);
            pkt[4..4 + payload.len()].copy_from_slice(payload);
        } else {
            pkt[3] = 0x30 | (cc & 0x0F);
            pkt[4] = (stuff - 1) as u8;
            if stuff > 1 {
                pkt[5] = 0x00;
            }
            pkt[4 + stuff..4 + stuff + payload.len()].copy_from_slice(payload);
        }
        pkt
    }

    #[test]
    fn demuxes_pat_pmt_nulls_and_multi_packet_pes() {
        let mut stream = Vec::new();
        // Null packet
        let mut null_pkt = [0xFFu8; 188];
        null_pkt[0] = 0x47;
        null_pkt[1] = 0x1F;
        null_pkt[2] = 0xFF;
        null_pkt[3] = 0x10;
        stream.extend_from_slice(&null_pkt);

        // PAT -> PMT PID 0x1000
        let pat_sec: [u8; 17] = [
            0x00, 0x00, 0xB0, 0x0D, 0x00, 0x01, 0xC1, 0x00, 0x00, 0x00, 0x01, 0xF0, 0x00, 0x00,
            0x00, 0x00, 0x00,
        ];
        stream.extend_from_slice(&make_ts(PID_PAT, true, &pat_sec, 0));

        // PMT -> H.264 ES PID 0x0100
        let pmt_sec: [u8; 22] = [
            0x00, 0x02, 0xB0, 0x12, 0x00, 0x01, 0xC1, 0x00, 0x00, 0xE1, 0x00, 0xF0, 0x00, 0x1B,
            0xE1, 0x00, 0xF0, 0x00, 0x00, 0x00, 0x00, 0x00,
        ];
        stream.extend_from_slice(&make_ts(0x1000, true, &pmt_sec, 0));

        // PES with 300-byte Annex-B payload spanning 2 TS packets
        let mut pes = vec![0x00, 0x00, 0x01, 0xE0, 0x00, 0x00, 0x84, 0x00, 0x00];
        let mut au = vec![0x00, 0x00, 0x00, 0x01, 0x65];
        au.extend(std::iter::repeat_n(0xAB, 295));
        pes.extend_from_slice(&au);

        let mut cc = 0u8;
        for (i, chunk) in pes.chunks(184).enumerate() {
            stream.extend_from_slice(&make_ts(0x0100, i == 0, chunk, cc));
            cc = cc.wrapping_add(1);
        }

        let mut demux = MpegTsDemuxer::new();
        let mut out = Vec::new();
        // Feed in awkward 23-byte slices to verify resync/reassembly
        for slice in stream.chunks(23) {
            demux.feed(slice, |u| out.push(u.to_vec()));
        }
        demux.flush(|u| out.push(u.to_vec()));

        assert_eq!(demux.pmt_pid(), Some(0x1000));
        assert_eq!(demux.video_pid(), Some(0x0100));
        assert_eq!(out.len(), 1);
        assert_eq!(out[0], au);
    }
}
