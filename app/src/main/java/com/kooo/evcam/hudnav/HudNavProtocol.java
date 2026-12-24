/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Pure wire-protocol framing shared between OpenZeekr's {@code WindshieldHudStreamer}
 * and Zeekr Shortcut Car's {@link HudNavServer} over the car's 5 GHz AA Wi-Fi link.
 *
 * <pre>
 * Stream preamble:  4 bytes "OZHD" + 1 byte version (1)
 * Packet frame:     1 byte type + 4 byte big-endian length + payload[length]
 * </pre>
 */
public final class HudNavProtocol {

    public static final int PORT = 19783;
    public static final byte[] MAGIC = new byte[]{'O', 'Z', 'H', 'D'};
    public static final byte VERSION = 1;

    public static final byte TYPE_AUTH = 1;
    public static final byte TYPE_VIDEO_CONFIG = 2;
    public static final byte TYPE_VIDEO_FRAME = 3;
    public static final byte TYPE_TELEMETRY = 4;
    public static final byte TYPE_CONFIG = 5;
    public static final byte TYPE_STATUS = 6;
    /** Clean disconnect signal sent by OpenZeekr right before closing the HUD stream. */
    public static final byte TYPE_STOP = 7;
    /** Lightweight health/RTT probe packet replied to with TYPE_STATUS("pong:..."). */
    public static final byte TYPE_PING = 8;

    /** Safety cap on a single packet payload (2 MB, well above any 1080p H.264 IDR). */
    public static final int MAX_PAYLOAD_BYTES = 2 * 1024 * 1024;
    /** Cap on JSON control/auth/telemetry/config packets. */
    public static final int MAX_JSON_BYTES = 32 * 1024;

    public static final class Packet {
        public final byte type;
        public final byte[] payload;

        public Packet(byte type, byte[] payload) {
            this.type = type;
            this.payload = payload == null ? new byte[0] : payload;
        }

        public String payloadUtf8() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    private HudNavProtocol() {
    }

    public static void writePreamble(DataOutputStream out) throws IOException {
        out.write(MAGIC);
        out.writeByte(VERSION);
        out.flush();
    }

    public static void readAndVerifyPreamble(DataInputStream in) throws IOException {
        byte[] hdr = new byte[5];
        in.readFully(hdr);
        if (hdr[0] != MAGIC[0] || hdr[1] != MAGIC[1] || hdr[2] != MAGIC[2] || hdr[3] != MAGIC[3]) {
            throw new IOException("Invalid HUD stream magic");
        }
        if (hdr[4] != VERSION) {
            throw new IOException("Unsupported HUD stream version: " + (hdr[4] & 0xFF));
        }
    }

    public static void writePacket(DataOutputStream out, byte type, byte[] payload) throws IOException {
        byte[] data = payload == null ? new byte[0] : payload;
        if (data.length > MAX_PAYLOAD_BYTES) {
            throw new IOException("HUD packet too large: " + data.length);
        }
        out.writeByte(type);
        out.writeInt(data.length);
        if (data.length > 0) {
            out.write(data);
        }
        out.flush();
    }

    public static Packet readPacket(DataInputStream in) throws IOException {
        byte type = in.readByte();
        int len = in.readInt();
        int cap = (type == TYPE_VIDEO_FRAME || type == TYPE_VIDEO_CONFIG) ? MAX_PAYLOAD_BYTES : MAX_JSON_BYTES;
        if (len < 0 || len > cap) {
            throw new IOException("HUD packet length out of bounds: type=" + type + " len=" + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) {
            in.readFully(payload);
        }
        return new Packet(type, payload);
    }
}
