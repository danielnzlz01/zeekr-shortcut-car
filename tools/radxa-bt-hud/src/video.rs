//! Video processing pipeline for Radxa Zero 3W:
//! 1. Crop off Zeekr 7X's 167 px dead right cluster bar (`800x480` -> active `633x480`) and
//!    bilinearly downscale planar YUV420 -> `480x368` (16-px macroblock aligned, ~1.30:1 aspect).
//! 2. Direct planar YUV420 -> full-range JFIF JPEG encoder (`jpeg-encoder`) with adaptive Q55..Q80
//!    and TV->full range LUT so dark Waze map pixels encode cleanly to `#000000` (transparent on HUD).
//! 3. `rusty_h264::Encoder` Constrained Baseline H.264 encoder (`Preset::Fast`, zero lookahead,
//!    2 s GOP, ABR + SPS/PPS extraction, immediate IDR on live mode switch, GOP-safe drop guard).

use jpeg_encoder::{Encoder as JpegEncoder, ImageBuffer, JpegColorType, SamplingFactor};
use rusty_h264::{Encoder as H264Encoder, EncoderConfig, YuvFrame};

/// Output HUD video dimensions (multiples of 16 for H.264 macroblocks & 8 for JPEG MCUs).
pub const OUT_W: usize = 480;
pub const OUT_H: usize = 368;

/// Zeekr 7X native cluster SDR right dead-bar fraction (`167 / 800 = 20.875%`).
const ZEEKR_RIGHT_TRIM_NUM: usize = 167;
const ZEEKR_RIGHT_TRIM_DEN: usize = 800;

/// Target H.264 framerate (15 fps @ 2 s GOP = 30 frames per IDR).
pub const H264_TARGET_FPS: f32 = 15.0;
pub const H264_GOP_FRAMES: u32 = 30;

/// Precomputed TV/limited-range (16..235) -> full-range (0..255) luma LUT for JFIF JPEG.
const fn build_tv_to_full_y_lut() -> [u8; 256] {
    let mut lut = [0u8; 256];
    let mut i = 0usize;
    while i < 256 {
        let v = if i <= 16 {
            0
        } else if i >= 235 {
            255
        } else {
            ((i - 16) * 255 + 109) / 219
        };
        lut[i] = v as u8;
        i += 1;
    }
    lut
}

/// Precomputed TV/limited-range (16..240) -> full-range (0..255) chroma LUT for JFIF JPEG.
const fn build_tv_to_full_uv_lut() -> [u8; 256] {
    let mut lut = [0u8; 256];
    let mut i = 0usize;
    while i < 256 {
        let centered = (i as i32) - 128;
        let scaled = (centered * 255) / 224 + 128;
        lut[i] = if scaled < 0 {
            0
        } else if scaled > 255 {
            255
        } else {
            scaled as u8
        };
        i += 1;
    }
    lut
}

static TV_TO_FULL_Y: [u8; 256] = build_tv_to_full_y_lut();
static TV_TO_FULL_UV: [u8; 256] = build_tv_to_full_uv_lut();

/// Computes the cropped active source width after removing Zeekr's 167/800 right dead bar.
pub fn compute_active_crop_width(src_w: usize) -> usize {
    if src_w < 16 {
        return src_w;
    }
    let trim = (src_w * ZEEKR_RIGHT_TRIM_NUM + ZEEKR_RIGHT_TRIM_DEN / 2) / ZEEKR_RIGHT_TRIM_DEN;
    // Keep even so YUV420 chroma plane aligns cleanly
    (src_w.saturating_sub(trim) & !1).max(16)
}

/// Crops the right dead bar (`167/800`) from `src` and bilinearly downscales planar I420
/// into a `OUT_W x OUT_H` (`480x368`) `YuvFrame`.
pub fn crop_and_scale_yuv420(src: &YuvFrame) -> YuvFrame {
    let active_w = compute_active_crop_width(src.width);
    let active_h = src.height;

    let mut y_out = vec![16u8; OUT_W * OUT_H];
    let mut u_out = vec![128u8; (OUT_W / 2) * (OUT_H / 2)];
    let mut v_out = vec![128u8; (OUT_W / 2) * (OUT_H / 2)];

    if src.width >= 2 && src.height >= 2 {
        bilinear_scale_plane(
            &src.y,
            src.width,
            active_w,
            active_h,
            &mut y_out,
            OUT_W,
            OUT_H,
        );
        let src_cw = src.width / 2;
        let src_ch = src.height / 2;
        let active_cw = (active_w / 2).max(1).min(src_cw);
        bilinear_scale_plane(
            &src.u,
            src_cw,
            active_cw,
            src_ch,
            &mut u_out,
            OUT_W / 2,
            OUT_H / 2,
        );
        bilinear_scale_plane(
            &src.v,
            src_cw,
            active_cw,
            src_ch,
            &mut v_out,
            OUT_W / 2,
            OUT_H / 2,
        );
    }

    YuvFrame {
        width: OUT_W,
        height: OUT_H,
        y: y_out,
        u: u_out,
        v: v_out,
    }
}

/// Fast 16.16 fixed-point bilinear scaler for a single planar channel.
fn bilinear_scale_plane(
    src: &[u8],
    src_stride: usize,
    crop_w: usize,
    crop_h: usize,
    dst: &mut [u8],
    dst_w: usize,
    dst_h: usize,
) {
    if crop_w == 0 || crop_h == 0 || dst_w == 0 || dst_h == 0 || src_stride == 0 {
        return;
    }
    let max_x = crop_w - 1;
    let max_y = crop_h - 1;
    // Map pixel centers cleanly using 16.16 fixed point
    let x_step: u32 = if dst_w > 1 {
        (((max_x as u64) << 16) / ((dst_w - 1) as u64)) as u32
    } else {
        0
    };
    let y_step: u32 = if dst_h > 1 {
        (((max_y as u64) << 16) / ((dst_h - 1) as u64)) as u32
    } else {
        0
    };

    // Precompute horizontal coords/weights once per plane (480 entries = fits in L1 cache)
    let mut x0s = [0usize; OUT_W];
    let mut x1s = [0usize; OUT_W];
    let mut wxs = [0u32; OUT_W];
    for dx in 0..dst_w {
        let fx = (dx as u32) * x_step;
        let x0 = (fx >> 16) as usize;
        let x1 = (x0 + 1).min(max_x);
        x0s[dx] = x0;
        x1s[dx] = x1;
        wxs[dx] = (fx & 0xFFFF) >> 8; // 0..255
    }

    for dy in 0..dst_h {
        let fy = (dy as u32) * y_step;
        let y0 = (fy >> 16) as usize;
        let y1 = (y0 + 1).min(max_y);
        let wy = (fy & 0xFFFF) >> 8; // 0..255
        let inv_wy = 256 - wy;

        let row0 = y0 * src_stride;
        let row1 = y1 * src_stride;
        let dst_row = dy * dst_w;

        if row1 + max_x >= src.len() {
            break;
        }
        let s0 = &src[row0..row0 + crop_w];
        let s1 = &src[row1..row1 + crop_w];
        let out = &mut dst[dst_row..dst_row + dst_w];

        for dx in 0..dst_w {
            let x0 = x0s[dx];
            let x1 = x1s[dx];
            let wx = wxs[dx];
            let inv_wx = 256 - wx;

            let p00 = u32::from(s0[x0]);
            let p10 = u32::from(s0[x1]);
            let p01 = u32::from(s1[x0]);
            let p11 = u32::from(s1[x1]);

            let top = p00 * inv_wx + p10 * wx;
            let bot = p01 * inv_wx + p11 * wx;
            let val = (top * inv_wy + bot * wy + 32768) >> 16;
            out[dx] = val.min(255) as u8;
        }
    }
}

/// Zero-copy planar I420 -> `jpeg_encoder::ImageBuffer` adapter with TV->full range LUT.
struct PlanarI420JpegView<'a> {
    frame: &'a YuvFrame,
}

impl<'a> ImageBuffer for PlanarI420JpegView<'a> {
    fn get_jpeg_color_type(&self) -> JpegColorType {
        JpegColorType::Ycbcr
    }

    fn width(&self) -> u16 {
        self.frame.width as u16
    }

    fn height(&self) -> u16 {
        self.frame.height as u16
    }

    fn fill_buffers(&self, y: u16, buffers: &mut [Vec<u8>; 4]) {
        let w = self.frame.width;
        let cw = w / 2;
        let row = usize::from(y);
        let y_row = &self.frame.y[row * w..(row + 1) * w];
        let c_row = (row / 2) * cw;
        let u_row = &self.frame.u[c_row..c_row + cw];
        let v_row = &self.frame.v[c_row..c_row + cw];

        buffers[0].reserve(w);
        buffers[1].reserve(w);
        buffers[2].reserve(w);

        for &yv in y_row {
            buffers[0].push(TV_TO_FULL_Y[usize::from(yv)]);
        }
        for i in 0..cw {
            let cb = TV_TO_FULL_UV[usize::from(u_row[i])];
            let cr = TV_TO_FULL_UV[usize::from(v_row[i])];
            buffers[1].push(cb);
            buffers[1].push(cb);
            buffers[2].push(cr);
            buffers[2].push(cr);
        }
    }
}

/// Adaptive-quality JPEG encoder targeting crisp ~6-9 KB frames for smooth BT pacing.
pub struct AdaptiveJpegEncoder {
    quality: u8,
}

impl Default for AdaptiveJpegEncoder {
    fn default() -> Self {
        Self::new()
    }
}

impl AdaptiveJpegEncoder {
    pub fn new() -> Self {
        Self { quality: 62 }
    }

    pub fn quality(&self) -> u8 {
        self.quality
    }

    pub fn encode_into(
        &mut self,
        frame: &YuvFrame,
        bitrate_kbps: u16,
        out: &mut Vec<u8>,
    ) -> Result<(), String> {
        out.clear();
        let mut enc = JpegEncoder::new(&mut *out, self.quality);
        enc.set_sampling_factor(SamplingFactor::R_4_2_0);
        enc.encode_image(PlanarI420JpegView { frame })
            .map_err(|e| format!("jpeg encode: {:?}", e))?;

        // Target ~6.5 KB at 350 kbps (~6.7 fps) up to ~9.5 KB at 750 kbps (~10 fps).
        // Floor Q38 keeps Waze road lines & street banners crisp while doubling fps on dense city maps.
        let target_bytes = (5000usize + usize::from(bitrate_kbps.saturating_sub(150)) * 7)
            .clamp(5000, 9500);
        let len = out.len();
        if len > target_bytes + 2500 && self.quality > 38 {
            self.quality = self.quality.saturating_sub(5).max(38);
        } else if len > target_bytes + 1000 && self.quality > 38 {
            self.quality = self.quality.saturating_sub(3).max(38);
        } else if len + 1200 < target_bytes && self.quality < 80 {
            self.quality = (self.quality + 2).min(80);
        }
        Ok(())
    }
}

/// Encoded H.264 access unit split cleanly into optional SPS+PPS config and slice payload.
#[derive(Debug, Clone)]
pub struct EncodedH264Au {
    /// Concatenated Annex-B SPS + PPS NALUs (present on IDR / config refresh).
    pub sps_pps: Option<Vec<u8>>,
    /// Annex-B slice NALU(s) (non-SPS/PPS).
    pub slice_au: Vec<u8>,
    /// True if `slice_au` contains an IDR slice (NAL unit type 5).
    pub is_idr: bool,
}

/// Constrained Baseline H.264 encoder with zero lookahead, immediate SPS+PPS+IDR on live
/// mode switch, ABR rate control, and GOP-safe drop state machine.
pub struct H264Transcoder {
    encoder: H264Encoder,
    configured_kbps: u16,
    cached_sps_pps: Option<Vec<u8>>,
    awaiting_idr: bool,
    force_next_idr: bool,
}

impl H264Transcoder {
    pub fn new(bitrate_kbps: u16) -> Result<Self, String> {
        let encoder = Self::build_encoder(bitrate_kbps)?;
        Ok(Self {
            encoder,
            configured_kbps: bitrate_kbps,
            cached_sps_pps: None,
            awaiting_idr: true,
            force_next_idr: true,
        })
    }

    fn build_encoder(bitrate_kbps: u16) -> Result<H264Encoder, String> {
        let mut cfg = EncoderConfig::baseline(OUT_W, OUT_H);
        cfg.gop_size = H264_GOP_FRAMES;
        cfg.min_keyint = 15;
        cfg.framerate = H264_TARGET_FPS;
        // Target ~85% of the BT token-bucket cap to leave clean headroom for framing + ABR swings
        cfg.bitrate = u32::from(bitrate_kbps) * 850;
        cfg.qp = 32;
        H264Encoder::new(cfg).map_err(|e| format!("h264 encoder init: {:?}", e))
    }

    /// Re-initializes the encoder on live mode switch into H.264 (or significant bitrate change)
    /// so the very next `encode()` call emits fresh Annex-B SPS + PPS + IDR immediately (<0.5 s).
    pub fn reset(&mut self, bitrate_kbps: u16) -> Result<(), String> {
        self.encoder = Self::build_encoder(bitrate_kbps)?;
        self.configured_kbps = bitrate_kbps;
        self.cached_sps_pps = None;
        self.awaiting_idr = true;
        self.force_next_idr = true;
        Ok(())
    }

    /// Updates target bitrate live when the user drags the car bitrate cap slider.
    pub fn update_bitrate(&mut self, bitrate_kbps: u16) -> Result<(), String> {
        if self.configured_kbps != bitrate_kbps {
            self.reset(bitrate_kbps)?;
        }
        Ok(())
    }

    /// Marks the current GOP as dropped (e.g. BT write lagged >500 ms). All subsequent P-frames
    /// are skipped cleanly until the next IDR arrives (never drops mid-frame!).
    pub fn notify_bt_lag_drop(&mut self) {
        self.awaiting_idr = true;
        self.force_next_idr = true;
        self.encoder.request_keyframe();
    }

    pub fn is_awaiting_idr(&self) -> bool {
        self.awaiting_idr
    }

    /// Encodes one `480x368` frame. Returns `None` if a P-frame was cleanly skipped while waiting
    /// for the next IDR after a BT lag event (never returns corrupted partial frames).
    pub fn encode_frame(&mut self, frame: &YuvFrame) -> Option<EncodedH264Au> {
        if self.force_next_idr {
            self.encoder.request_keyframe();
            self.force_next_idr = false;
        }
        let raw = self.encoder.encode(frame);
        if raw.is_empty() {
            return None;
        }

        let (sps_pps, slice_au, is_idr) = split_annex_b_config_and_slices(&raw);
        if let Some(cfg) = sps_pps {
            self.cached_sps_pps = Some(cfg);
        }

        if self.awaiting_idr && !is_idr {
            return None;
        }
        if is_idr {
            self.awaiting_idr = false;
        }

        if slice_au.is_empty() {
            return None;
        }

        Some(EncodedH264Au {
            sps_pps: if is_idr {
                self.cached_sps_pps.clone()
            } else {
                None
            },
            slice_au,
            is_idr,
        })
    }
}

/// Splits an Annex-B bitstream into `(Option<sps_pps_bytes>, slice_nalus_bytes, contains_idr)`.
pub fn split_annex_b_config_and_slices(annex_b: &[u8]) -> (Option<Vec<u8>>, Vec<u8>, bool) {
    let starts = find_annex_b_starts(annex_b);
    if starts.is_empty() {
        return (None, Vec::new(), false);
    }

    let mut cfg = Vec::new();
    let mut slices = Vec::new();
    let mut is_idr = false;

    for (idx, &(sc_pos, sc_len)) in starts.iter().enumerate() {
        let end = if idx + 1 < starts.len() {
            starts[idx + 1].0
        } else {
            annex_b.len()
        };
        let nalu_start = sc_pos + sc_len;
        if nalu_start >= end {
            continue;
        }
        let nalu_type = annex_b[nalu_start] & 0x1F;
        let full_nalu = &annex_b[sc_pos..end];
        match nalu_type {
            7 | 8 => {
                // Normalize to 4-byte start code for Qualcomm MediaCodec CSD
                cfg.extend_from_slice(&[0x00, 0x00, 0x00, 0x01]);
                cfg.extend_from_slice(&annex_b[nalu_start..end]);
            }
            5 => {
                is_idr = true;
                slices.extend_from_slice(full_nalu);
            }
            _ => {
                slices.extend_from_slice(full_nalu);
            }
        }
    }

    let cfg_opt = if cfg.is_empty() { None } else { Some(cfg) };
    (cfg_opt, slices, is_idr)
}

fn find_annex_b_starts(data: &[u8]) -> Vec<(usize, usize)> {
    let mut out = Vec::new();
    let mut i = 0usize;
    while i + 3 < data.len() {
        if data[i] == 0x00 && data[i + 1] == 0x00 {
            if data[i + 2] == 0x01 {
                out.push((i, 3));
                i += 3;
                continue;
            } else if i + 3 < data.len() && data[i + 2] == 0x00 && data[i + 3] == 0x01 {
                out.push((i, 4));
                i += 4;
                continue;
            }
        }
        i += 1;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use rusty_h264::Decoder;

    fn make_test_800x480_frame(offset: u8) -> YuvFrame {
        let w = 800;
        let h = 480;
        let mut y = vec![16u8; w * h];
        let mut u = vec![128u8; (w / 2) * (h / 2)];
        let mut v = vec![128u8; (w / 2) * (h / 2)];
        // Draw colored active Waze region on left 633 px, pure black bar on right 167 px
        for row in 0..h {
            for col in 0..633 {
                y[row * w + col] = ((col.wrapping_add(row).wrapping_add(usize::from(offset))) % 180 + 30) as u8;
            }
        }
        for row in 0..h / 2 {
            for col in 0..316 {
                u[row * (w / 2) + col] = 160;
                v[row * (w / 2) + col] = 110;
            }
        }
        YuvFrame {
            width: w,
            height: h,
            y,
            u,
            v,
        }
    }

    #[test]
    fn crop_and_scale_removes_167px_bar_and_hits_480x368() {
        assert_eq!(compute_active_crop_width(800), 632);
        let src = make_test_800x480_frame(0);
        let scaled = crop_and_scale_yuv420(&src);
        assert_eq!(scaled.width, OUT_W);
        assert_eq!(scaled.height, OUT_H);
        assert_eq!(scaled.y.len(), OUT_W * OUT_H);
        assert_eq!(scaled.u.len(), (OUT_W / 2) * (OUT_H / 2));
        assert_eq!(scaled.v.len(), (OUT_W / 2) * (OUT_H / 2));
        // Rightmost column of scaled frame must reflect active map content (not dead black Y=16)
        assert!(scaled.y[100 * OUT_W + (OUT_W - 1)] > 25);
        // TV black (16) maps to JFIF full-range black (0)
        assert_eq!(TV_TO_FULL_Y[16], 0);
        assert_eq!(TV_TO_FULL_Y[235], 255);
    }

    #[test]
    fn jpeg_encoder_produces_valid_jfif_from_planar_i420() {
        let src = make_test_800x480_frame(7);
        let scaled = crop_and_scale_yuv420(&src);
        let mut enc = AdaptiveJpegEncoder::new();
        let mut buf = Vec::new();
        enc.encode_into(&scaled, 350, &mut buf).unwrap();
        assert!(buf.len() > 500 && buf.len() < 40_000, "unexpected jpeg len {}", buf.len());
        assert_eq!(&buf[0..2], &[0xFF, 0xD8]); // SOI
        assert_eq!(&buf[buf.len() - 2..], &[0xFF, 0xD9]); // EOI
    }

    #[test]
    fn h264_transcoder_emits_immediate_sps_pps_idr_and_roundtrips() {
        let mut tx = H264Transcoder::new(350).unwrap();
        let f0 = crop_and_scale_yuv420(&make_test_800x480_frame(0));
        let f1 = crop_and_scale_yuv420(&make_test_800x480_frame(12));

        // First frame immediately after init / mode switch MUST emit SPS+PPS + IDR
        let au0 = tx.encode_frame(&f0).expect("first frame must emit immediately");
        assert!(au0.is_idr, "first frame must be IDR");
        let sps_pps = au0.sps_pps.expect("first IDR must include SPS+PPS");
        assert!(sps_pps.len() >= 12);

        // Second frame is a P-frame
        let au1 = tx.encode_frame(&f1).expect("second frame must emit");
        assert!(!au1.is_idr);

        // Round-trip decode with rusty_h264::Decoder
        let mut bitstream = Vec::new();
        bitstream.extend_from_slice(&sps_pps);
        bitstream.extend_from_slice(&au0.slice_au);
        bitstream.extend_from_slice(&au1.slice_au);
        let decoded = Decoder::new().decode_stream(&bitstream).unwrap();
        assert_eq!(decoded.len(), 2);
        assert_eq!((decoded[0].width, decoded[0].height), (OUT_W, OUT_H));

        // After BT lag drop notification, next frame forces clean IDR + SPS/PPS immediately
        tx.notify_bt_lag_drop();
        let au2 = tx.encode_frame(&f0).expect("recovery frame must emit IDR");
        assert!(au2.is_idr);
        assert!(au2.sps_pps.is_some());
    }
}
