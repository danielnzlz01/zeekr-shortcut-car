/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Lightweight, allocation-conscious pure-Java MPEG-TS -> H.264 Annex-B demuxer tailored for
 * {@code aa-proxy-rs}'s live TCP media tap stream ({@code tcp://<radxa-ip>:12346}).
 *
 * <ul>
 *   <li>Aligns on 188-byte TS packets ({@code 0x47} sync byte) and skips null packets
 *       ({@code PID 0x1FFF}) with zero heap allocation so idle connections stay silent.</li>
 *   <li>Parses PAT ({@code PID 0x0000}) -> PMT -> H.264 elementary stream ({@code stream_type 0x1B}),
 *       with mid-stream fallback locking onto PES video start code {@code 00 00 01 E0..EF}.</li>
 *   <li>Reassembles PES access units, converts 90 kHz 33-bit PTS to microseconds, extracts
 *       SPS ({@code nalType=7}) + PPS ({@code nalType=8}) for {@link Listener#onVideoConfig},
 *       and delivers each VCL access unit to {@link Listener#onVideoFrame}.</li>
 * </ul>
 */
public final class MpegTsH264Demuxer {

    public static final int TS_PACKET_SIZE = 188;
    public static final byte TS_SYNC_BYTE = 0x47;
    private static final int PID_PAT = 0x0000;
    private static final int PID_NULL = 0x1FFF;
    private static final int STREAM_TYPE_H264 = 0x1B;
    private static final int MAX_PES_BYTES = 2 * 1024 * 1024;

    public interface Listener {
        void onVideoConfig(int width, int height, byte[] spsPps);

        void onVideoFrame(long ptsUs, byte[] accessUnit);
    }

    private final Listener listener;
    private final int defaultWidth;
    private final int defaultHeight;

    // Ring-like staging buffer for partial TS packets (up to 4 packets so resync can look ahead).
    private final byte[] tsBuf = new byte[TS_PACKET_SIZE * 4];
    private int tsBufLen = 0;

    private int pmtPid = -1;
    private int videoPid = -1;

    private final ByteArrayOutputStream pesBuf = new ByteArrayOutputStream(32 * 1024);
    private boolean inPes = false;
    private long currentPtsUs = 0L;
    private long fallbackPtsUs = 0L;

    private byte[] latestSps;
    private byte[] latestPps;
    private byte[] lastEmittedCsd;

    public MpegTsH264Demuxer(Listener listener, int defaultWidth, int defaultHeight) {
        this.listener = listener;
        this.defaultWidth = defaultWidth > 0 ? defaultWidth : 800;
        this.defaultHeight = defaultHeight > 0 ? defaultHeight : 480;
    }

    /** Resets stream framing and codec state (e.g. on TCP reconnect). */
    public void reset() {
        tsBufLen = 0;
        pmtPid = -1;
        videoPid = -1;
        pesBuf.reset();
        inPes = false;
        currentPtsUs = 0L;
        fallbackPtsUs = 0L;
        latestSps = null;
        latestPps = null;
        lastEmittedCsd = null;
    }

    /** Feeds an arbitrary chunk of TCP bytes from the MPEG-TS stream. */
    public void feed(byte[] data, int offset, int length) {
        if (data == null || length <= 0 || offset < 0 || offset + length > data.length) {
            return;
        }
        int pos = offset;
        int end = offset + length;
        while (pos < end) {
            int space = tsBuf.length - tsBufLen;
            int copy = Math.min(space, end - pos);
            System.arraycopy(data, pos, tsBuf, tsBufLen, copy);
            tsBufLen += copy;
            pos += copy;
            drainTsBuffer();
        }
    }

    /** Flushes any buffered PES access unit at end-of-stream. */
    public void flush() {
        flushCurrentPes();
    }

    int getPmtPid() {
        return pmtPid;
    }

    int getVideoPid() {
        return videoPid;
    }

    private void drainTsBuffer() {
        int off = 0;
        while (tsBufLen - off >= TS_PACKET_SIZE) {
            if (tsBuf[off] != TS_SYNC_BYTE) {
                int sync = findSyncOffset(tsBuf, off + 1, tsBufLen);
                if (sync < 0) {
                    tsBufLen = 0;
                    return;
                }
                off = sync;
                if (tsBufLen - off < TS_PACKET_SIZE) {
                    break;
                }
            }
            // If we have a second packet buffered, verify sync alignment before consuming.
            if (tsBufLen - off >= TS_PACKET_SIZE * 2 && tsBuf[off + TS_PACKET_SIZE] != TS_SYNC_BYTE) {
                off++;
                continue;
            }
            processTsPacket(tsBuf, off);
            off += TS_PACKET_SIZE;
        }
        if (off > 0) {
            int rem = tsBufLen - off;
            if (rem > 0) {
                System.arraycopy(tsBuf, off, tsBuf, 0, rem);
            }
            tsBufLen = rem;
        }
    }

    private static int findSyncOffset(byte[] buf, int from, int end) {
        for (int i = from; i < end; i++) {
            if (buf[i] == TS_SYNC_BYTE) {
                return i;
            }
        }
        return -1;
    }

    private void processTsPacket(byte[] pkt, int off) {
        int b1 = pkt[off + 1] & 0xFF;
        int b2 = pkt[off + 2] & 0xFF;
        int b3 = pkt[off + 3] & 0xFF;

        boolean tei = (b1 & 0x80) != 0;
        if (tei) {
            return;
        }
        boolean pusi = (b1 & 0x40) != 0;
        int pid = ((b1 & 0x1F) << 8) | b2;
        if (pid == PID_NULL) {
            return;
        }
        int afc = (b3 >> 4) & 0x03;
        if (afc == 0 || afc == 2) {
            return; // no payload
        }
        int payloadStart = off + 4;
        if (afc == 3) {
            int afLen = pkt[off + 4] & 0xFF;
            payloadStart = off + 5 + afLen;
        }
        int packetEnd = off + TS_PACKET_SIZE;
        if (payloadStart >= packetEnd) {
            return;
        }

        if (pid == PID_PAT) {
            if (pusi) {
                parsePat(pkt, payloadStart, packetEnd);
            }
            return;
        }
        if (pmtPid >= 0 && pid == pmtPid) {
            if (pusi) {
                parsePmt(pkt, payloadStart, packetEnd);
            }
            return;
        }

        // Mid-stream fallback: lock onto PES H.264 video stream (00 00 01 E0..EF) if PAT/PMT hasn't arrived yet.
        if (videoPid < 0 && pusi && isVideoPesStart(pkt, payloadStart, packetEnd)) {
            videoPid = pid;
        }

        if (pid != videoPid) {
            return;
        }

        if (pusi) {
            flushCurrentPes();
            startNewPes(pkt, payloadStart, packetEnd);
        } else if (inPes) {
            int len = packetEnd - payloadStart;
            if (pesBuf.size() + len <= MAX_PES_BYTES) {
                pesBuf.write(pkt, payloadStart, len);
            } else {
                // Defensive cap against corrupted/unbounded garbage.
                pesBuf.reset();
                inPes = false;
            }
        }
    }

    private void parsePat(byte[] pkt, int start, int end) {
        if (start >= end) return;
        int pointer = pkt[start] & 0xFF;
        int sec = start + 1 + pointer;
        if (sec + 8 > end) return;
        if ((pkt[sec] & 0xFF) != 0x00) return; // table_id != PAT
        int sectionLen = ((pkt[sec + 1] & 0x0F) << 8) | (pkt[sec + 2] & 0xFF);
        int secEnd = Math.min(end, sec + 3 + sectionLen - 4); // exclude 4-byte CRC32
        int pos = sec + 8;
        while (pos + 4 <= secEnd) {
            int programNum = ((pkt[pos] & 0xFF) << 8) | (pkt[pos + 1] & 0xFF);
            int pid = ((pkt[pos + 2] & 0x1F) << 8) | (pkt[pos + 3] & 0xFF);
            if (programNum != 0 && pid != PID_PAT && pid != PID_NULL) {
                pmtPid = pid;
                return;
            }
            pos += 4;
        }
    }

    private void parsePmt(byte[] pkt, int start, int end) {
        if (start >= end) return;
        int pointer = pkt[start] & 0xFF;
        int sec = start + 1 + pointer;
        if (sec + 12 > end) return;
        if ((pkt[sec] & 0xFF) != 0x02) return; // table_id != PMT
        int sectionLen = ((pkt[sec + 1] & 0x0F) << 8) | (pkt[sec + 2] & 0xFF);
        int secEnd = Math.min(end, sec + 3 + sectionLen - 4); // exclude CRC32
        int progInfoLen = ((pkt[sec + 10] & 0x0F) << 8) | (pkt[sec + 11] & 0xFF);
        int pos = sec + 12 + progInfoLen;
        while (pos + 5 <= secEnd) {
            int streamType = pkt[pos] & 0xFF;
            int elemPid = ((pkt[pos + 1] & 0x1F) << 8) | (pkt[pos + 2] & 0xFF);
            int esInfoLen = ((pkt[pos + 3] & 0x0F) << 8) | (pkt[pos + 4] & 0xFF);
            if (streamType == STREAM_TYPE_H264 && elemPid != PID_NULL) {
                videoPid = elemPid;
                return;
            }
            pos += 5 + esInfoLen;
        }
    }

    private static boolean isVideoPesStart(byte[] buf, int start, int end) {
        if (end - start < 9) return false;
        return buf[start] == 0x00
                && buf[start + 1] == 0x00
                && buf[start + 2] == 0x01
                && (buf[start + 3] & 0xF0) == 0xE0;
    }

    private void startNewPes(byte[] pkt, int start, int end) {
        if (!isVideoPesStart(pkt, start, end)) {
            inPes = false;
            pesBuf.reset();
            return;
        }
        int flags2 = pkt[start + 7] & 0xFF;
        int hdrDataLen = pkt[start + 8] & 0xFF;
        int esStart = start + 9 + hdrDataLen;
        if (esStart > end) {
            inPes = false;
            pesBuf.reset();
            return;
        }
        if ((flags2 & 0x80) != 0 && hdrDataLen >= 5 && start + 14 <= end) {
            long pts90k = decodePts90k(pkt, start + 9);
            currentPtsUs = (pts90k * 1000L) / 90L;
            fallbackPtsUs = currentPtsUs;
        } else {
            fallbackPtsUs += 33_333L;
            currentPtsUs = fallbackPtsUs;
        }
        pesBuf.reset();
        inPes = true;
        int esLen = end - esStart;
        if (esLen > 0) {
            pesBuf.write(pkt, esStart, esLen);
        }
    }

    static long decodePts90k(byte[] buf, int off) {
        long p0 = buf[off] & 0xFFL;
        long p1 = buf[off + 1] & 0xFFL;
        long p2 = buf[off + 2] & 0xFFL;
        long p3 = buf[off + 3] & 0xFFL;
        long p4 = buf[off + 4] & 0xFFL;
        return ((p0 & 0x0EL) << 29)
                | (p1 << 22)
                | ((p2 & 0xFEL) << 14)
                | (p3 << 7)
                | ((p4 & 0xFEL) >>> 1);
    }

    private void flushCurrentPes() {
        if (!inPes || pesBuf.size() == 0) {
            inPes = false;
            pesBuf.reset();
            return;
        }
        byte[] au = pesBuf.toByteArray();
        long ptsUs = currentPtsUs;
        inPes = false;
        pesBuf.reset();

        boolean hasVcl = scanAndExtractConfig(au);
        if (hasVcl && listener != null) {
            listener.onVideoFrame(ptsUs, au);
        }
    }

    /**
     * Scans Annex-B NAL units inside {@code au}:
     * <ul>
     *   <li>Extracts SPS (type 7) and PPS (type 8) and emits {@link Listener#onVideoConfig}
     *       whenever both are known and differ from the last emitted CSD.</li>
     *   <li>Returns {@code true} when the access unit contains at least one VCL slice
     *       (type 1 non-IDR or type 5 IDR).</li>
     * </ul>
     */
    private boolean scanAndExtractConfig(byte[] au) {
        int n = au.length;
        int pos = findStartCode(au, 0, n);
        if (pos < 0) return false;

        boolean hasVcl = false;
        boolean configUpdated = false;

        while (pos >= 0 && pos < n) {
            int scLen = (pos + 3 < n && au[pos] == 0 && au[pos + 1] == 0 && au[pos + 2] == 0 && au[pos + 3] == 1)
                    ? 4 : 3;
            int nalStart = pos + scLen;
            if (nalStart >= n) break;
            int nextSc = findStartCode(au, nalStart, n);
            int nalEnd = nextSc >= 0 ? nextSc : n;
            // Trim trailing zero padding bytes before the next start code.
            while (nalEnd > nalStart && au[nalEnd - 1] == 0) {
                nalEnd--;
            }

            int nalType = au[nalStart] & 0x1F;
            if (nalType == 7) {
                byte[] sps = copyWithAnnexB4(au, nalStart, nalEnd - nalStart);
                if (!Arrays.equals(sps, latestSps)) {
                    latestSps = sps;
                    configUpdated = true;
                }
            } else if (nalType == 8) {
                byte[] pps = copyWithAnnexB4(au, nalStart, nalEnd - nalStart);
                if (!Arrays.equals(pps, latestPps)) {
                    latestPps = pps;
                    configUpdated = true;
                }
            } else if (nalType == 1 || nalType == 5) {
                hasVcl = true;
            }

            pos = nextSc;
        }

        if (configUpdated && latestSps != null && latestPps != null) {
            byte[] csd = new byte[latestSps.length + latestPps.length];
            System.arraycopy(latestSps, 0, csd, 0, latestSps.length);
            System.arraycopy(latestPps, 0, csd, latestSps.length, latestPps.length);
            if (!Arrays.equals(csd, lastEmittedCsd)) {
                lastEmittedCsd = csd;
                if (listener != null) {
                    listener.onVideoConfig(defaultWidth, defaultHeight, csd);
                }
            }
        }
        return hasVcl;
    }

    private static byte[] copyWithAnnexB4(byte[] src, int off, int len) {
        byte[] out = new byte[4 + len];
        out[0] = 0x00;
        out[1] = 0x00;
        out[2] = 0x00;
        out[3] = 0x01;
        System.arraycopy(src, off, out, 4, len);
        return out;
    }

    private static int findStartCode(byte[] buf, int from, int end) {
        for (int i = from; i + 2 < end; i++) {
            if (buf[i] == 0 && buf[i + 1] == 0) {
                if (buf[i + 2] == 1) {
                    return i;
                }
                if (i + 3 < end && buf[i + 2] == 0 && buf[i + 3] == 1) {
                    return i;
                }
            }
        }
        return -1;
    }
}
