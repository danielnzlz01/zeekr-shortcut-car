/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.StorageHelper;
import com.kooo.evcam.UserExit;
import com.kooo.evcam.alarm.media.AlertPicture;
import com.kooo.evcam.alarm.media.PictureBudget;
import com.kooo.evcam.alarm.ntfy.NtfyRequest;
import com.kooo.evcam.automation.CarConfigStore;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.camera.CameraKeeper;
import com.kooo.evcam.camera.CameraSlots;
import com.kooo.evcam.camera.MultiCameraManager;
import com.kooo.evcam.screen.Parked;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.CarAccess;
import com.kooo.evcam.telemetry.CarNames;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.zeekr.LaneCycle;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机按需远程抓拍与画质增强命令通道（监听 {@code TOPIC-cmd}，回传到 {@code TOPIC}）。
 *
 * <h3>生命周期规矩</h3>
 * <ul>
 *   <li>只在车机醒着且允许工作时保持流连接：车主在车上（{@code !ScreenState.dark()}），或哨兵模式熄屏持续录制正在录。</li>
 *   <li>其余停车休眠时段立即断开流连接，不占用后台网络与唤醒资源。</li>
 *   <li>超过 120 秒的陈旧命令直接丢弃；限流：最短间隔 15 秒、每小时最多 40 次、High 画质每小时最多 10 次。</li>
 *   <li>最近一次抓拍缓存保留 15 分钟供 {@code enhance} 复发同一时刻的高清或单路视角；{@code event} 可按时间戳从 U 盘找回历史哨兵原图。</li>
 *   <li>话题名与服务器绝不写入日志或黑匣子。</li>
 * </ul>
 */
public final class SnapshotCommands implements Telemetry.Listener, ScreenState.Listener, CameraKeeper.Listener {

    private static final String TAG = "SnapshotCommands";

    public static final long MAX_COMMAND_AGE_SEC = 120L;
    public static final long MAX_SUNSHADE_COMMAND_AGE_SEC = 180L;
    public static final long ENHANCE_RETENTION_MS = 15 * 60_000L;
    public static final long MIN_INTERVAL_MS = 15_000L;
    public static final int MAX_PER_HOUR = 40;
    public static final int MAX_HIGH_PER_HOUR = 10;
    public static final long EVENT_MATCH_TOLERANCE_SEC = 120L;

    private static final long PHOTO_WAIT_MS = 20_000L;
    private static final int STREAM_CONNECT_TIMEOUT_MS = 15_000;
    private static final int STREAM_READ_TIMEOUT_MS = 50_000;
    static final long STREAM_BACKOFF_INITIAL_MS = 1_000L;
    static final long STREAM_BACKOFF_DRIVING_MAX_MS = 10_000L;
    static final long STREAM_BACKOFF_PARKED_MAX_MS = 10_000L;
    static final long STREAM_BACKOFF_HTTP_MAX_MS = 60_000L;
    static final long STREAM_STALE_WAKE_MS = 15_000L;
    static final long STREAM_WATCHDOG_INTERVAL_MS = 30_000L;
    static final long STREAM_WATCHDOG_STALE_MS = 65_000L;
    static final long STREAM_ERR_LOG_COOLDOWN_MS = 60_000L;
    static final long PARK_SNAP_DELAY_MS = 5_000L;
    static final long PARK_SNAP_RETRY_DELAY_MS = 5_000L;
    static final long PARK_SNAP_MIN_SCREEN_ON_MS = 15_000L;
    static final long PARK_SNAP_COOLDOWN_MS = 60_000L;
    static final int PARK_SNAP_LOGS_LIMIT = 3;

    private static SnapshotCommands instance;

    private static synchronized SnapshotCommands instance() {
        if (instance == null) {
            instance = new SnapshotCommands();
        }
        return instance;
    }

    public enum ViewMode {
        ALL("all", -1),
        FRONT("front", LaneCycle.FRONT),
        REAR("rear", LaneCycle.REAR),
        LEFT("left", LaneCycle.LEFT),
        RIGHT("right", LaneCycle.RIGHT);

        public final String wire;
        public final int laneIndex;

        ViewMode(String wire, int laneIndex) {
            this.wire = wire;
            this.laneIndex = laneIndex;
        }

        public boolean isSingleCamera() {
            return laneIndex >= 0;
        }

        public static ViewMode fromWire(String raw) {
            if (raw == null) return ALL;
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "front": return FRONT;
                case "rear": return REAR;
                case "left": return LEFT;
                case "right": return RIGHT;
                default: return ALL;
            }
        }
    }

    public enum QualityTier {
        QUICK("quick", 100 * 1024, 65 * 1024, 1280, 960, 75),
        STANDARD("standard", 420 * 1024, 260 * 1024, 1920, 1280, 82),
        HIGH("high", 1536 * 1024, 640 * 1024, 2570, 1285, 92);

        public final String wire;
        public final int gridMaxBytes;
        public final int singleMaxBytes;
        public final int gridMaxSidePx;
        public final int singleMaxSidePx;
        public final int topJpegQuality;

        QualityTier(String wire, int gridMaxBytes, int singleMaxBytes,
                    int gridMaxSidePx, int singleMaxSidePx, int topJpegQuality) {
            this.wire = wire;
            this.gridMaxBytes = gridMaxBytes;
            this.singleMaxBytes = singleMaxBytes;
            this.gridMaxSidePx = gridMaxSidePx;
            this.singleMaxSidePx = singleMaxSidePx;
            this.topJpegQuality = topJpegQuality;
        }

        public int maxBytes(boolean singleCamera) {
            return singleCamera ? singleMaxBytes : gridMaxBytes;
        }

        public int maxSidePx(boolean singleCamera) {
            return singleCamera ? singleMaxSidePx : gridMaxSidePx;
        }

        public static QualityTier fromWire(String raw) {
            if (raw == null) return STANDARD;
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "quick": return QUICK;
                case "high": return HIGH;
                default: return STANDARD;
            }
        }
    }

    public enum CommandKind {
        SNAP("snap"),
        ENHANCE("enhance"),
        EVENT("event"),
        SUNSHADE("sunshade"),
        SUNSHADE_CFG("sunshade_cfg"),
        CAR_CFG("car_cfg"),
        STATUS("status"),
        CLIMATE_HANDOFF("climate_handoff"),
        SECURE_ALL("secure_all"),
        FIND_LIGHTS("find_lights"),
        WARN("warn"),
        WARN_AUDIO("warn_audio"),
        SAVE_DETER_AUDIO("save_deter_audio"),
        TEST_DETER("test_deter"),
        CAR_ACTION("car_action"),
        USB_LIST("usb_list"),
        USB_PHOTO("usb_photo"),
        USB_VIDEO_LIST("usb_video_list"),
        USB_VIDEO_FIND("usb_video_find"),
        USB_VIDEO_THUMB("usb_video_thumb"),
        USB_VIDEO_CLIP("usb_video_clip"),
        USB_VIDEO_CHUNK("usb_video_chunk"),
        SYNC_LOGS("sync_logs"),
        HUD_CFG("hud_cfg"),
        DIAG_JSON("diag_json"),
        DIAG_STATE("diag_state"),
        PARK_PHOTO("park_photo"),
        VOICE_AUDIO_FETCH("voice_audio_fetch"),
        VOICE_STATE("voice_state");

        public final String wire;

        CommandKind(String wire) {
            this.wire = wire;
        }

        public static CommandKind fromWire(String raw) {
            if (raw == null) return null;
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "snap": return SNAP;
                case "enhance": return ENHANCE;
                case "event": return EVENT;
                case "sunshade": return SUNSHADE;
                case "sunshade_cfg": return SUNSHADE_CFG;
                case "car_cfg": return CAR_CFG;
                case "status": return STATUS;
                case "climate_handoff": return CLIMATE_HANDOFF;
                case "secure_all": return SECURE_ALL;
                case "find_lights": return FIND_LIGHTS;
                case "warn": return WARN;
                case "warn_audio": return WARN_AUDIO;
                case "save_deter_audio": return SAVE_DETER_AUDIO;
                case "test_deter": return TEST_DETER;
                case "car_action": return CAR_ACTION;
                case "usb_list": return USB_LIST;
                case "usb_photo": return USB_PHOTO;
                case "usb_video_list": return USB_VIDEO_LIST;
                case "usb_video_find": return USB_VIDEO_FIND;
                case "usb_video_thumb": return USB_VIDEO_THUMB;
                case "usb_video_clip": return USB_VIDEO_CLIP;
                case "usb_video_chunk": return USB_VIDEO_CHUNK;
                case "sync_logs": return SYNC_LOGS;
                case "hud_cfg": return HUD_CFG;
                case "diag_json": return DIAG_JSON;
                case "diag_state": return DIAG_STATE;
                case "park_photo": return PARK_PHOTO;
                case "voice_audio_fetch": return VOICE_AUDIO_FETCH;
                case "voice_state": return VOICE_STATE;
                default: return null;
            }
        }
    }

    /** 解析并校验过时效的单条远程抓拍或车机联动指令。 */
    public static final class CommandSpec {
        public final CommandKind kind;
        public final String reqId;
        public final ViewMode view;
        public final QualityTier quality;
        public final long timestampSec;
        public final long eventTimeSec;
        public final String eventId;
        public final String sunshadeAction;
        public final boolean sunshadeAuto;
        public final int sunriseOffsetMin;
        public final int sunsetOffsetMin;
        public final int amCloseElevDeg;
        public final int pmOpenElevDeg;
        public final long cfgVersion;
        public final JsonObject rawPayload;
        public final String attachmentUrl;

        CommandSpec(CommandKind kind, String reqId, ViewMode view, QualityTier quality,
                    long timestampSec, long eventTimeSec, String eventId, String sunshadeAction) {
            this(kind, reqId, view, quality, timestampSec, eventTimeSec, eventId, sunshadeAction, false, 0, 0, -1, -1, 0L, null, "");
        }

        CommandSpec(CommandKind kind, String reqId, ViewMode view, QualityTier quality,
                    long timestampSec, long eventTimeSec, String eventId, String sunshadeAction,
                    int sunriseOffsetMin, int sunsetOffsetMin, long cfgVersion, JsonObject rawPayload,
                    String attachmentUrl) {
            this(kind, reqId, view, quality, timestampSec, eventTimeSec, eventId, sunshadeAction,
                    false, sunriseOffsetMin, sunsetOffsetMin, -1, -1, cfgVersion, rawPayload, attachmentUrl);
        }

        CommandSpec(CommandKind kind, String reqId, ViewMode view, QualityTier quality,
                    long timestampSec, long eventTimeSec, String eventId, String sunshadeAction,
                    boolean sunshadeAuto,
                    int sunriseOffsetMin, int sunsetOffsetMin,
                    int amCloseElevDeg, int pmOpenElevDeg,
                    long cfgVersion, JsonObject rawPayload,
                    String attachmentUrl) {
            this.kind = kind;
            this.reqId = reqId;
            this.view = view;
            this.quality = quality;
            this.timestampSec = timestampSec;
            this.eventTimeSec = eventTimeSec;
            this.eventId = eventId;
            this.sunshadeAction = sunshadeAction == null ? "" : sunshadeAction;
            this.sunshadeAuto = sunshadeAuto;
            this.sunriseOffsetMin = Math.max(-120, Math.min(120, sunriseOffsetMin));
            this.sunsetOffsetMin = Math.max(-120, Math.min(120, sunsetOffsetMin));
            this.amCloseElevDeg = amCloseElevDeg < 0 ? -1 : Math.max(0, Math.min(35, amCloseElevDeg));
            this.pmOpenElevDeg = pmOpenElevDeg < 0 ? -1 : Math.max(0, Math.min(35, pmOpenElevDeg));
            this.cfgVersion = Math.max(0L, cfgVersion);
            this.rawPayload = rawPayload;
            this.attachmentUrl = attachmentUrl == null ? "" : attachmentUrl;
        }

        /**
         * 解析来自 {@code TOPIC-cmd/json} 的单行 NDJSON（或直接的命令 JSON）。
         * 超过时效窗口的陈旧指令、心跳行或非法参数返回 {@code null}。
         */
        public static CommandSpec parseNdjsonLine(String line, long nowEpochSec) {
            return parseDirectJson(line, nowEpochSec, false);
        }

        /** Parses either an ntfy NDJSON envelope or a direct Bluetooth RFCOMM command JSON. */
        public static CommandSpec parseDirectJson(String line, long nowEpochSec, boolean hasDirectBinary) {
            if (line == null || line.trim().isEmpty()) {
                return null;
            }
            try {
                JsonElement rootEl = JsonParser.parseString(line.trim());
                if (!rootEl.isJsonObject()) return null;
                JsonObject root = rootEl.getAsJsonObject();

                JsonObject payload = root;
                long outerTimeSec = getLong(root, "time", 0L);
                String attUrl = "";
                JsonElement attEl = root.get("attachment");
                if (attEl != null && attEl.isJsonObject()) {
                    String candidate = getString(attEl.getAsJsonObject(), "url");
                    if (candidate.toLowerCase(Locale.ROOT).startsWith("https://")) {
                        attUrl = candidate;
                    }
                }
                String eventType = getString(root, "event");
                if (!eventType.isEmpty()) {
                    if (!"message".equals(eventType)) {
                        return null;
                    }
                    String innerMsg = getString(root, "message");
                    if (innerMsg.isEmpty()) return null;
                    JsonElement innerEl = JsonParser.parseString(innerMsg);
                    if (!innerEl.isJsonObject()) return null;
                    payload = innerEl.getAsJsonObject();
                }

                CommandKind kind = CommandKind.fromWire(getString(payload, "cmd"));
                if (kind == null) return null;

                String reqId = sanitizeToken(getString(payload, "reqId"), 40);
                if (reqId.isEmpty()) return null;

                // Prefer ntfy server envelope timestamp (`outerTimeSec`) when available so phone-vs-car
                // clock skew cannot silently drop valid commands; direct BT JSON has outerTimeSec == 0.
                long cmdTs = getLong(payload, "ts", outerTimeSec);
                long effectiveTs = outerTimeSec > 0L ? outerTimeSec : cmdTs;
                long maxAgeSec;
                if (kind == CommandKind.SUNSHADE_CFG || kind == CommandKind.CAR_CFG
                        || kind == CommandKind.SAVE_DETER_AUDIO) {
                    maxAgeSec = 24L * 3600L;
                } else if (kind == CommandKind.CLIMATE_HANDOFF) {
                    maxAgeSec = 3600L;
                } else if (kind == CommandKind.SUNSHADE || kind == CommandKind.SECURE_ALL
                        || kind == CommandKind.FIND_LIGHTS || kind == CommandKind.WARN
                        || kind == CommandKind.WARN_AUDIO || kind == CommandKind.TEST_DETER
                        || kind == CommandKind.CAR_ACTION || kind == CommandKind.SYNC_LOGS
                        || kind == CommandKind.HUD_CFG) {
                    maxAgeSec = MAX_SUNSHADE_COMMAND_AGE_SEC;
                } else {
                    maxAgeSec = MAX_COMMAND_AGE_SEC;
                }
                if (effectiveTs <= 0 || Math.abs(nowEpochSec - effectiveTs) > maxAgeSec) {
                    return null;
                }
                if (kind == CommandKind.WARN_AUDIO && attUrl.isEmpty() && !hasDirectBinary) {
                    return null;
                }
                if (kind == CommandKind.SAVE_DETER_AUDIO) {
                    String slot = com.kooo.evcam.sound.DeterAudioStore.sanitizeSlot(getString(payload, "slot"));
                    if (slot.isEmpty()) {
                        return null;
                    }
                    boolean clear = payload.has("clear") && payload.get("clear").isJsonPrimitive()
                            && payload.get("clear").getAsBoolean();
                    if (!clear && attUrl.isEmpty() && !hasDirectBinary) {
                        return null;
                    }
                }
                if (kind == CommandKind.CAR_ACTION) {
                    String act = getString(payload, "action").toLowerCase(Locale.ROOT);
                    if (!CarMoves.isKnownQuickAction(act)) {
                        return null;
                    }
                }
                if (kind == CommandKind.USB_PHOTO) {
                    String safeFile = sanitizeUsbPhotoName(getString(payload, "file"));
                    if (safeFile.isEmpty()) {
                        return null;
                    }
                }
                if (kind == CommandKind.USB_VIDEO_THUMB || kind == CommandKind.USB_VIDEO_CLIP) {
                    String rawFile = getString(payload, "file");
                    String safeVideo = UsbVideoExporter.sanitizeVideoName(rawFile);
                    String safeUsb = UsbVideoExporter.sanitizeUsbRelPath(rawFile);
                    if (safeVideo.isEmpty() && safeUsb.isEmpty()) {
                        return null;
                    }
                }
                if (kind == CommandKind.USB_VIDEO_CHUNK) {
                    String rawFile = getString(payload, "file");
                    String safeVideo = UsbVideoExporter.sanitizeVideoName(rawFile);
                    String safeUsb = UsbVideoExporter.sanitizeUsbRelPath(rawFile);
                    String safeClip = UsbVideoExporter.sanitizeClipId(getString(payload, "clipId"));
                    if (safeVideo.isEmpty() && safeUsb.isEmpty() && safeClip.isEmpty()) {
                        return null;
                    }
                }

                String sunshadeAction = "";
                boolean sunshadeAuto = false;
                if (kind == CommandKind.SUNSHADE) {
                    String rawAct = getString(payload, "action").toLowerCase(Locale.ROOT);
                    if (!"open".equals(rawAct) && !"close".equals(rawAct)) {
                        return null;
                    }
                    sunshadeAction = rawAct;
                    JsonElement autoEl = payload.get("auto");
                    if (autoEl != null && autoEl.isJsonPrimitive()) {
                        try {
                            sunshadeAuto = autoEl.getAsBoolean();
                        } catch (RuntimeException ignored) {
                        }
                    }
                }

                int riseOffset = (int) getLong(payload, "riseOffsetMin", 0L);
                int setOffset = (int) getLong(payload, "setOffsetMin", 0L);
                int amElevDeg = payload.has("amCloseElevDeg") ? (int) getLong(payload, "amCloseElevDeg", -1L) : -1;
                int pmElevDeg = payload.has("pmOpenElevDeg") ? (int) getLong(payload, "pmOpenElevDeg", -1L) : -1;
                long cfgVersion = getLong(payload, "cfgVersion", 0L);

                ViewMode view = ViewMode.fromWire(getString(payload, "view"));
                QualityTier quality = QualityTier.fromWire(getString(payload, "quality"));
                long eventTimeSec = getLong(payload, "eventTimeSec", 0L);
                if (kind == CommandKind.EVENT && eventTimeSec <= 0L) {
                    return null;
                }
                String eventId = sanitizeToken(getString(payload, "eventId"), 32);
                return new CommandSpec(kind, reqId, view, quality, effectiveTs, eventTimeSec, eventId,
                        sunshadeAction, sunshadeAuto, riseOffset, setOffset, amElevDeg, pmElevDeg,
                        cfgVersion, payload, attUrl);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static String getString(JsonObject obj, String key) {
            JsonElement el = obj.get(key);
            if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return "";
            return el.getAsString().trim();
        }

        private static long getLong(JsonObject obj, String key, long fallback) {
            JsonElement el = obj.get(key);
            if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
            try {
                return el.getAsLong();
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        static String sanitizeToken(String raw, int maxLen) {
            if (raw == null) return "";
            StringBuilder sb = new StringBuilder();
            String trimmed = raw.trim();
            for (int i = 0; i < trimmed.length() && sb.length() < maxLen; i++) {
                char c = trimmed.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
    }

    /** 纯逻辑限流器：15 秒冷却、每小时 40 次总上限、High 画质每小时 10 次上限 + reqId 去重。 */
    public static final class RateLimiter {
        public enum Decision {
            ALLOW,
            DUPLICATE,
            COOLDOWN,
            HOURLY_CAP,
            HIGH_QUALITY_CAP
        }

        private static final long HOUR_MS = 60 * 60_000L;
        private static final int MAX_SEEN_IDS = 64;

        private final LinkedHashSet<String> seenIds = new LinkedHashSet<>();
        private final Deque<Long> allHistoryMs = new ArrayDeque<>();
        private final Deque<Long> highHistoryMs = new ArrayDeque<>();
        private long lastAcceptedMs = -MIN_INTERVAL_MS - 1L;
        private boolean initialized;

        public synchronized Decision evaluateAndAcquire(String reqId, QualityTier quality, long nowElapsedMs) {
            if (reqId == null || reqId.isEmpty()) {
                return Decision.DUPLICATE;
            }
            if (seenIds.contains(reqId)) {
                return Decision.DUPLICATE;
            }
            rememberId(reqId);

            pruneOld(allHistoryMs, nowElapsedMs);
            pruneOld(highHistoryMs, nowElapsedMs);

            if (initialized && (nowElapsedMs - lastAcceptedMs) < MIN_INTERVAL_MS) {
                return Decision.COOLDOWN;
            }
            if (allHistoryMs.size() >= MAX_PER_HOUR) {
                return Decision.HOURLY_CAP;
            }
            if (quality == QualityTier.HIGH && highHistoryMs.size() >= MAX_HIGH_PER_HOUR) {
                return Decision.HIGH_QUALITY_CAP;
            }

            initialized = true;
            lastAcceptedMs = nowElapsedMs;
            allHistoryMs.addLast(nowElapsedMs);
            if (quality == QualityTier.HIGH) {
                highHistoryMs.addLast(nowElapsedMs);
            }
            return Decision.ALLOW;
        }

        public synchronized boolean rememberIfNew(String reqId) {
            if (reqId == null || reqId.isEmpty() || seenIds.contains(reqId)) {
                return false;
            }
            rememberId(reqId);
            return true;
        }

        private void rememberId(String reqId) {
            seenIds.add(reqId);
            while (seenIds.size() > MAX_SEEN_IDS) {
                String oldest = seenIds.iterator().next();
                seenIds.remove(oldest);
            }
        }

        private static void pruneOld(Deque<Long> q, long nowMs) {
            while (!q.isEmpty() && (nowMs - q.peekFirst()) >= HOUR_MS) {
                q.removeFirst();
            }
        }
    }

    /** 15 分钟内的最近一次环视原图缓存（供 {@code enhance} 重复提取不同方位或更高画质）。 */
    public static final class LastCaptureCache {
        private File file;
        private long capturedAtElapsedMs;

        public synchronized void record(File photoFile, long nowElapsedMs) {
            if (photoFile != null && photoFile.exists()) {
                this.file = photoFile;
                this.capturedAtElapsedMs = nowElapsedMs;
            }
        }

        public synchronized File getIfFresh(long nowElapsedMs) {
            if (file == null || !file.exists()) {
                return null;
            }
            if ((nowElapsedMs - capturedAtElapsedMs) > ENHANCE_RETENTION_MS || nowElapsedMs < capturedAtElapsedMs) {
                return null;
            }
            return file;
        }
    }

    // ================================================================= 静态纯辅助方法（便于单测）

    /**
     * 在 U 盘照片目录中按事件发生时刻（秒）查找最接近的一张环视照片（文件名 {@code yyyyMMdd_HHmmss_surround.jpg} 或 {@code _front.jpg}）。
     */
    public static File findEventPhotoOnUsb(File photoDir, long targetEpochSec) {
        if (photoDir == null || !photoDir.isDirectory() || targetEpochSec <= 0L) {
            return null;
        }
        File[] files = photoDir.listFiles();
        if (files == null || files.length == 0) {
            return null;
        }
        File best = null;
        long bestDiffSec = Long.MAX_VALUE;
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (!isSurroundPhotoName(name)) continue;
            long shotSec = extractFileEpochSec(f);
            if (shotSec <= 0L) continue;
            long diff = Math.abs(shotSec - targetEpochSec);
            if (diff <= EVENT_MATCH_TOLERANCE_SEC && diff < bestDiffSec) {
                bestDiffSec = diff;
                best = f;
            }
        }
        return best;
    }

    static boolean isSurroundPhotoName(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".jpg") && !lower.endsWith(".jpeg")) return false;
        int dot = lower.lastIndexOf('.');
        int under = lower.lastIndexOf('_', dot);
        if (under < 0 || under + 1 >= dot) return false;
        String suffix = lower.substring(under + 1, dot);
        return CameraSlots.SURROUND.equals(suffix) || CameraSlots.KEY_SURROUND.equals(suffix);
    }

    static long extractFileEpochSec(File file) {
        String name = file.getName();
        if (name.length() >= 15) {
            try {
                SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT);
                fmt.setLenient(false);
                Date parsed = fmt.parse(name.substring(0, 15));
                if (parsed != null) {
                    return parsed.getTime() / 1000L;
                }
            } catch (ParseException ignored) {
            }
        }
        long modified = file.lastModified();
        return modified > 0L ? modified / 1000L : 0L;
    }

    /**
     * Pure helper: whether to draw the bottom-left timestamp overlay on a snapshot/alert.
     * When the DVR recorder already burns its top-left timestamp watermark ({@code dvrWatermarkEnabled}),
     * full 4-cam grids ({@link ViewMode#ALL}) and {@link ViewMode#FRONT} (quadrant 0, top-left) already
     * include it — adding a second bottom-left timestamp creates a double timestamp. Only single-camera
     * crops that exclude the top-left corner ({@code REAR}/{@code LEFT}/{@code RIGHT}) or captures taken
     * with DVR watermark disabled need the bottom-left stamp.
     */
    public static boolean shouldAddBottomStamp(ViewMode view, boolean dvrWatermarkEnabled) {
        if (!dvrWatermarkEnabled) {
            return true;
        }
        return view != null && view != ViewMode.ALL && view != ViewMode.FRONT;
    }

    /**
     * 把环视原图文件按指定视角（全部 4 路或单路象限）与画质档位编码成带时间戳的 JPEG。
     */
    public static byte[] encodeSnapshot(File file, ViewMode view, QualityTier quality,
                                        boolean straighten, float fov, String projection) {
        return encodeSnapshot(file, view, quality, straighten, fov, projection, false);
    }

    public static byte[] encodeSnapshot(File file, ViewMode view, QualityTier quality,
                                        boolean straighten, float fov, String projection,
                                        boolean dvrWatermarkEnabled) {
        if (view == null || quality == null) {
            return null;
        }
        boolean single = view.isSingleCamera();
        return encodeSnapshotWithBudget(
                file,
                view,
                quality.maxBytes(single),
                quality.maxSidePx(single),
                quality.topJpegQuality,
                straighten,
                fov,
                projection,
                dvrWatermarkEnabled
        );
    }

    public static byte[] encodeSnapshotWithBudget(File file, ViewMode view,
                                                  int maxBytes, int maxSidePx, int topJpegQuality,
                                                  boolean straighten, float fov, String projection,
                                                  boolean dvrWatermarkEnabled) {
        if (file == null || !file.exists() || view == null) {
            return null;
        }
        Bitmap decoded = null;
        Bitmap cropped = null;
        Bitmap straight = null;
        Bitmap scaled = null;
        Bitmap stamped = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            // 单路裁剪时先按全幅或两倍目标边长解码，保证切出单格后仍有满分辨率
            int decodeTargetSide = view.isSingleCamera()
                    ? maxSidePx * 2
                    : maxSidePx;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = SentryAlerts.sampleFor(bounds.outWidth, bounds.outHeight, decodeTargetSide);
            decoded = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
            if (decoded == null) {
                return null;
            }

            Bitmap working;
            if (view.isSingleCamera()) {
                cropped = AlertPicture.cropQuadrant(decoded, view.laneIndex);
                if (cropped == null) return null;
                straight = AlertPicture.straightenSingle(cropped, straighten, fov, projection);
                working = straight != null ? straight : cropped;
            } else {
                straight = AlertPicture.straighten(decoded, straighten, fov, projection);
                working = straight != null ? straight : decoded;
            }

            int maxSide = maxSidePx;
            int curMax = Math.max(working.getWidth(), working.getHeight());
            if (curMax > maxSide && maxSide > 0) {
                float ratio = (float) maxSide / (float) curMax;
                int w = Math.max(1, Math.round(working.getWidth() * ratio));
                int h = Math.max(1, Math.round(working.getHeight() * ratio));
                scaled = Bitmap.createScaledBitmap(working, w, h, true);
                working = scaled;
            }

            if (shouldAddBottomStamp(view, dvrWatermarkEnabled)) {
                String stampText = SentryAlerts.shotAt(file) + " · " + view.wire.toUpperCase(Locale.ROOT);
                stamped = AlertPicture.stamped(working, stampText);
            }
            Bitmap toEncode = stamped != null ? stamped : working;
            return AlertPicture.jpegUnderWithMaxQuality(
                    toEncode,
                    maxBytes,
                    topJpegQuality
            );
        } catch (RuntimeException | OutOfMemoryError e) {
            AppLog.w(TAG, "encodeSnapshot failed: " + e);
            return null;
        } finally {
            if (stamped != null && stamped != scaled && stamped != straight && stamped != cropped && stamped != decoded) {
                stamped.recycle();
            }
            if (scaled != null && scaled != straight && scaled != cropped && scaled != decoded) {
                scaled.recycle();
            }
            if (straight != null && straight != cropped && straight != decoded) {
                straight.recycle();
            }
            if (cropped != null && cropped != decoded) {
                cropped.recycle();
            }
            if (decoded != null) {
                decoded.recycle();
            }
        }
    }

    /**
     * Re-encodes an already-encoded HIGH-quality JPEG down to {@code maxBytes} / {@code maxSidePx}
     * for lightweight {@code ntfy} fallback delivery (leaving the cached HIGH bytes untouched for BT).
     */
    static byte[] downsizeJpegForNtfy(byte[] jpeg, int maxBytes, int maxSidePx, int topJpegQuality) {
        if (jpeg == null || jpeg.length == 0) {
            return jpeg;
        }
        if (jpeg.length <= maxBytes) {
            return jpeg;
        }
        Bitmap decoded = null;
        Bitmap scaled = null;
        try {
            decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (decoded == null) {
                return jpeg;
            }
            Bitmap working = decoded;
            int maxDim = Math.max(working.getWidth(), working.getHeight());
            if (maxDim > maxSidePx && maxSidePx > 0) {
                float scale = (float) maxSidePx / (float) maxDim;
                int w = Math.max(1, Math.round(working.getWidth() * scale));
                int h = Math.max(1, Math.round(working.getHeight() * scale));
                scaled = Bitmap.createScaledBitmap(working, w, h, true);
                working = scaled;
            }
            byte[] smaller = AlertPicture.jpegUnderWithMaxQuality(working, maxBytes, topJpegQuality);
            return (smaller != null && smaller.length > 0) ? smaller : jpeg;
        } catch (RuntimeException | OutOfMemoryError e) {
            return jpeg;
        } finally {
            if (scaled != null && scaled != decoded) {
                scaled.recycle();
            }
            if (decoded != null) {
                decoded.recycle();
            }
        }
    }

    public static String replyTags(CommandSpec cmd, boolean error) {
        StringBuilder sb = new StringBuilder(NtfyRequest.TAGS_MANUAL);
        if (cmd.kind == CommandKind.ENHANCE) {
            sb.append(",enhance");
        } else if (cmd.kind == CommandKind.EVENT) {
            sb.append(",event");
        }
        if (error) {
            sb.append(",error");
        }
        sb.append(",req_").append(cmd.reqId);
        sb.append(",view_").append(cmd.view.wire);
        sb.append(",q_").append(cmd.quality.wire);
        if (cmd.eventId != null && !cmd.eventId.isEmpty()) {
            sb.append(",ev_").append(cmd.eventId);
        }
        return sb.toString();
    }

    public static String sunshadeReplyTags(CommandSpec cmd, boolean ok) {
        return NtfyRequest.TAGS_SUNSHADE_ACK
                + ",req_" + cmd.reqId
                + ",act_" + cmd.sunshadeAction
                + (ok ? ",ok" : ",error");
    }

    public static String cfgAckTags(String reqId, long cfgVersion, boolean ok) {
        StringBuilder sb = new StringBuilder(NtfyRequest.TAGS_CFG_ACK);
        sb.append(",req_").append(reqId);
        if (cfgVersion > 0L) {
            sb.append(",v_").append(cfgVersion);
        }
        sb.append(ok ? ",ok" : ",error");
        return sb.toString();
    }

    public static String statusReplyTags(String reqId) {
        return NtfyRequest.TAGS_STATUS + ",req_" + reqId;
    }

    public static String diagJsonTags(String reqId, boolean ok) {
        return "car,diag_json,ack,req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String diagStateTags(String reqId, boolean ok) {
        return "car,diag_state,ack,req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String secureAckTags(String reqId, boolean ok) {
        return NtfyRequest.TAGS_SECURE_ACK + ",req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String findAckTags(String reqId, boolean ok) {
        return NtfyRequest.TAGS_FIND_ACK + ",req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String warnAckTags(String reqId, boolean ok) {
        return NtfyRequest.TAGS_WARN_ACK + ",req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String actionAckTags(String reqId, String action, boolean ok) {
        String safeAct = CommandSpec.sanitizeToken(action, 32);
        return NtfyRequest.TAGS_ACTION_ACK
                + ",req_" + reqId
                + (safeAct.isEmpty() ? "" : ",act_" + safeAct)
                + (ok ? ",ok" : ",error");
    }

    public static String usbListReplyTags(String reqId, boolean ok) {
        return NtfyRequest.TAGS_USB_LIST + ",req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String usbPhotoReplyTags(String reqId, boolean ok) {
        return NtfyRequest.TAGS_USB_PHOTO + ",req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String logsSyncReplyTags(String reqId, boolean ok) {
        return NtfyRequest.TAGS_LOGS_SYNC + ",req_" + reqId + (ok ? ",ok" : ",error");
    }

    public static String parkSnapshotStatusTags() {
        return NtfyRequest.TAGS_STATUS + ",park_snap";
    }

    public static String parkSnapshotLogsTags() {
        return NtfyRequest.TAGS_LOGS_SYNC + ",ok,park_snap";
    }

    public static String parkSnapshotPhotoTags() {
        return "car,park_photo,ok,park_snap";
    }

    /**
     * Validates a single-segment USB photo filename against path traversal and unexpected extensions.
     * Returns empty string when unsafe.
     */
    public static String sanitizeUsbPhotoName(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) return "";
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..")
                || trimmed.indexOf('\0') >= 0 || trimmed.startsWith(".")) {
            return "";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".jpg") && !lower.endsWith(".jpeg") && !lower.endsWith(".png")) {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.' || c == ' ';
            if (!allowed) return "";
        }
        return trimmed;
    }

    /** Resolves a sanitized basename strictly inside {@code photoDir} using canonical path containment. */
    public static File resolveUsbPhotoFile(File photoDir, String rawName) {
        String safe = sanitizeUsbPhotoName(rawName);
        if (photoDir == null || safe.isEmpty() || !photoDir.isDirectory()) {
            return null;
        }
        try {
            File canonicalDir = photoDir.getCanonicalFile();
            File candidate = new File(canonicalDir, safe).getCanonicalFile();
            if (!candidate.isFile()) return null;
            File parent = candidate.getParentFile();
            if (parent == null || !parent.equals(canonicalDir)) {
                return null;
            }
            return candidate;
        } catch (IOException e) {
            return null;
        }
    }

    /** Builds a compact JSON listing of the newest image files in {@code photoDir} (up to {@code limit}). */
    public static String buildUsbPhotoListJson(File photoDir, int limit) {
        int maxItems = Math.max(1, Math.min(48, limit));
        boolean usbMounted = photoDir != null && photoDir.isDirectory();
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        if (usbMounted) {
            File[] listed = photoDir.listFiles();
            if (listed != null && listed.length > 0) {
                java.util.List<File> images = new java.util.ArrayList<>();
                for (File f : listed) {
                    if (f != null && f.isFile() && f.length() > 0L
                            && !sanitizeUsbPhotoName(f.getName()).isEmpty()) {
                        images.add(f);
                    }
                }
                images.sort((a, b) -> {
                    int cmp = Long.compare(b.lastModified(), a.lastModified());
                    return cmp != 0 ? cmp : b.getName().compareTo(a.getName());
                });
                int n = Math.min(images.size(), maxItems);
                for (int i = 0; i < n; i++) {
                    File f = images.get(i);
                    JsonObject item = new JsonObject();
                    item.addProperty("name", f.getName());
                    item.addProperty("tsSec", f.lastModified() / 1000L);
                    item.addProperty("bytes", f.length());
                    arr.add(item);
                }
            }
        }
        JsonObject root = new JsonObject();
        root.addProperty("usbMounted", usbMounted);
        root.add("files", arr);
        return root.toString();
    }

    /** Optional extra telemetry collected alongside core ECARX signals for OpenZeekr's Telemetry tab. */
    public static final class ExtraTelemetry {
        public Integer winFL;
        public Integer winFR;
        public Integer winRL;
        public Integer winRR;
        public Boolean hvacOn;
        public Float hvacDrvC;
        public Float hvacPasC;
        public Boolean screenOn;
        public Boolean recording;
        public Double usbFreeGb;
        public Double usbTotalGb;
        public Double lat;
        public Double lon;
        public String appVer;
        /** Raw ECARX `BCM_FUNC_FOLD_REAR_MIRROR` state (`0`/`1`) when readable. */
        public Integer mirrorFold;
        /** Air circulation mode (`1` = inner, `2` = outer, `3` = auto) when readable. */
        public Integer circ;
        /** Runtime status of the local Bluetooth RFCOMM bridge (`listening`, `stopped`, `unsupported:...`). */
        public String btBridge;
        /** True when the car's ECARX rain/wiper watcher opened the sunshade offline today. */
        public Boolean rainOpenedToday;
    }

    /**
     * Builds a compact live telemetry JSON snapshot from local ECARX {@link Readings}
     * and direct {@link CarAccess} reads for OpenZeekr's Telemetry tab.
     */
    public static String buildLiveStatusJson(Readings r, Integer shadeStep, Integer centralLockRaw,
                                             boolean valetActive, long cfgVersion, long nowEpochSec) {
        return buildLiveStatusJson(r, null, shadeStep, centralLockRaw, valetActive, cfgVersion, nowEpochSec, null);
    }

    /**
     * Builds a compact live telemetry JSON snapshot, falling back to direct
     * {@link CarAccess#sensor(int)} / {@link CarAccess#read(int, int)} queries whenever
     * {@link Readings} has paused float polling (e.g. parked or core-only telemetry mode).
     */
    public static String buildLiveStatusJson(Readings r, CarAccess access, Integer shadeStep,
                                             Integer centralLockRaw, boolean valetActive,
                                             long cfgVersion, long nowEpochSec) {
        return buildLiveStatusJson(r, access, shadeStep, centralLockRaw, valetActive, cfgVersion, nowEpochSec, null);
    }

    public static String buildLiveStatusJson(Readings r, CarAccess access, Integer shadeStep,
                                             Integer centralLockRaw, boolean valetActive,
                                             long cfgVersion, long nowEpochSec, ExtraTelemetry extra) {
        JsonObject o = new JsonObject();
        o.addProperty("ts", nowEpochSec);
        o.addProperty("cfgVersion", cfgVersion);
        o.addProperty("valet", valetActive);

        Float inside = readSensorFloat(r, access, Signal.TEMP_INSIDE);
        if (inside != null) o.addProperty("cabinC", round1(inside));
        Float outside = readSensorFloat(r, access, Signal.TEMP_OUTSIDE);
        if (outside != null) o.addProperty("outC", round1(outside));
        Float soc = readSensorFloat(r, access, Signal.BATTERY);
        if (soc != null) o.addProperty("soc", Math.round(soc));
        Float range = readSensorFloat(r, access, Signal.RANGE);
        if (range != null) o.addProperty("rangeKm", Math.round(range));
        Float battC = readSensorFloat(r, access, Signal.BATTERY_TEMP);
        if (battC != null) o.addProperty("battC", round1(battC));
        Float odo = readSensorFloat(r, access, Signal.ODOMETER);
        if (odo != null) o.addProperty("odoKm", Math.round(odo));
        Float spd = readSensorFloat(r, access, Signal.SPEED);
        if (spd != null) o.addProperty("speedKmh", Math.round(spd));

        if (r != null) {
            String gear = r.text(Signal.GEAR);
            if (gear != null && !gear.isEmpty()) o.addProperty("gear", gear);
            Integer driveMode = r.code(Signal.DRIVE_MODE);
            if (driveMode != null) o.addProperty("driveMode", driveMode);
            Integer pwrFlow = r.code(Signal.POWER_FLOW);
            if (pwrFlow != null) o.addProperty("pwrFlow", pwrFlow);
        }
        Integer sentry = readSentryModeLive(r, access);
        if (sentry != null) o.addProperty("sentry", sentry);
        if (com.kooo.evcam.automation.OfflineAutoSentry.isManualOffForCurrentPark()) {
            o.addProperty("autoSentryManualOff", true);
        }
        String ign = ignitionLabel(r, access);
        if (ign != null && !ign.isEmpty()) {
            o.addProperty("ign", ign);
        }

        int doorsMask = 0;
        if (readDoorOpen(r, access, Signal.DOOR_DRIVER)) doorsMask |= 1;
        if (readDoorOpen(r, access, Signal.DOOR_PASSENGER)) doorsMask |= 2;
        if (readDoorOpen(r, access, Signal.DOOR_REAR_LEFT)) doorsMask |= 4;
        if (readDoorOpen(r, access, Signal.DOOR_REAR_RIGHT)) doorsMask |= 8;
        if (readDoorOpen(r, access, Signal.DOOR_FRUNK)) doorsMask |= 16;
        if (readDoorOpen(r, access, Signal.DOOR_TRUNK)) doorsMask |= 32;
        if (r != null || access != null) {
            o.addProperty("doorsMask", doorsMask);
        }
        Boolean cp = readDoorBool(r, access, Signal.CHARGE_PORT);
        if (cp != null) o.addProperty("chargePortOpen", cp);

        // Cabin occupancy (5-bit mask: driver=1, pass=2, RL=4, RC=8, RR=16) & driver belt
        int seatsMask = 0;
        boolean anySeatSignal = false;
        Boolean sDrv = readSeatOccupied(r, access, Signal.SEAT_DRIVER);
        if (sDrv != null) { anySeatSignal = true; if (sDrv) seatsMask |= 1; }
        Boolean sPas = readSeatOccupied(r, access, Signal.SEAT_PASSENGER);
        if (sPas != null) { anySeatSignal = true; if (sPas) seatsMask |= 2; }
        Boolean sRL = readSeatOccupied(r, access, Signal.SEAT_REAR_LEFT);
        if (sRL != null) { anySeatSignal = true; if (sRL) seatsMask |= 4; }
        Boolean sRC = readSeatOccupied(r, access, Signal.SEAT_REAR_CENTER);
        if (sRC != null) { anySeatSignal = true; if (sRC) seatsMask |= 8; }
        Boolean sRR = readSeatOccupied(r, access, Signal.SEAT_REAR_RIGHT);
        if (sRR != null) { anySeatSignal = true; if (sRR) seatsMask |= 16; }
        if (anySeatSignal) {
            o.addProperty("seatsMask", seatsMask);
        }
        Boolean drvBelt = readBeltFastened(r, access, Signal.BELT_DRIVER);
        if (drvBelt != null) o.addProperty("drvBelt", drvBelt);

        // Exterior lights bitmask: lowBeam=1, highBeam=2, drl=4, rearFog=8
        int lightsMask = 0;
        boolean anyLightSignal = false;
        Boolean lLow = readDoorBool(r, access, Signal.LOW_BEAM);
        if (lLow != null) { anyLightSignal = true; if (lLow) lightsMask |= 1; }
        Boolean lHigh = readDoorBool(r, access, Signal.HIGH_BEAM);
        if (lHigh != null) { anyLightSignal = true; if (lHigh) lightsMask |= 2; }
        Boolean lDrl = readDoorBool(r, access, Signal.DRL);
        if (lDrl != null) { anyLightSignal = true; if (lDrl) lightsMask |= 4; }
        Boolean lFog = readDoorBool(r, access, Signal.REAR_FOG);
        if (lFog != null) { anyLightSignal = true; if (lFog) lightsMask |= 8; }
        if (anyLightSignal) {
            o.addProperty("lightsMask", lightsMask);
        }

        if (shadeStep != null && shadeStep >= 1 && shadeStep <= 26) {
            o.addProperty("shadeStep", shadeStep);
            o.addProperty("shadePct", Math.round(((shadeStep - 1) * 100f) / 25f));
        }
        if (centralLockRaw != null) {
            o.addProperty("locked", centralLockRaw == 1);
        }

        if (extra != null) {
            if (isValidPct(extra.winFL)) o.addProperty("winFL", extra.winFL);
            if (isValidPct(extra.winFR)) o.addProperty("winFR", extra.winFR);
            if (isValidPct(extra.winRL)) o.addProperty("winRL", extra.winRL);
            if (isValidPct(extra.winRR)) o.addProperty("winRR", extra.winRR);
            if (extra.hvacOn != null) o.addProperty("hvacOn", extra.hvacOn);
            if (isValidSetpoint(extra.hvacDrvC)) o.addProperty("hvacDrvC", round1(extra.hvacDrvC));
            if (isValidSetpoint(extra.hvacPasC)) o.addProperty("hvacPasC", round1(extra.hvacPasC));
            if (extra.screenOn != null) o.addProperty("screenOn", extra.screenOn);
            if (extra.recording != null) o.addProperty("recording", extra.recording);
            if (extra.usbFreeGb != null && extra.usbFreeGb >= 0.0) o.addProperty("usbFreeGb", round1(extra.usbFreeGb.floatValue()));
            if (extra.usbTotalGb != null && extra.usbTotalGb > 0.0) o.addProperty("usbTotalGb", round1(extra.usbTotalGb.floatValue()));
            if (extra.lat != null && extra.lon != null && com.kooo.evcam.automation.SolarTimes.isValidCoordinate(extra.lat, extra.lon)) {
                o.addProperty("lat", Math.round(extra.lat * 10000.0) / 10000.0);
                o.addProperty("lon", Math.round(extra.lon * 10000.0) / 10000.0);
            }
            if (extra.appVer != null && !extra.appVer.trim().isEmpty()) {
                o.addProperty("appVer", extra.appVer.trim());
            }
            if (extra.mirrorFold != null && (extra.mirrorFold == 0 || extra.mirrorFold == 1)) {
                o.addProperty("mirrorFold", extra.mirrorFold);
            }
            if (extra.circ != null
                    && extra.circ >= CarMoves.CIRCULATION_INNER
                    && extra.circ <= CarMoves.CIRCULATION_AUTO) {
                o.addProperty("circ", extra.circ);
            }
            if (extra.btBridge != null && !extra.btBridge.trim().isEmpty()) {
                o.addProperty("btBridge", extra.btBridge.trim());
            }
            if (Boolean.TRUE.equals(extra.rainOpenedToday)) {
                o.addProperty("rainOpenedToday", true);
            }
        }
        return o.toString();
    }

    /** Decodes {@link Signal#IGNITION} integer code into a short label for OpenZeekr Telemetry. */
    static String ignitionLabel(Readings r, CarAccess access) {
        Integer code = r == null ? null : r.code(Signal.IGNITION);
        if (code == null && access != null) {
            Object decoded = Signal.IGNITION.decode(access.read(Signal.IGNITION.id));
            if (decoded instanceof Integer) {
                code = (Integer) decoded;
            }
        }
        if (code == null) {
            return null;
        }
        if (code == Signal.IGNITION_DRIVING) return "DRIVING";
        if (code == Signal.IGNITION_ON) return "ON";
        if (code == Signal.IGNITION_ACC) return "ACC";
        if (code == 0) return "OFF";
        return String.format(Locale.US, "0x%X", code);
    }

    /**
     * Reads {@link Signal#SENTRY_MODE} live from ECARX {@link CarAccess} first so on-demand
     * telemetry refreshes never return a stale cached value (e.g. {@code ALERT} after Sentry was
     * turned off while parked), falling back to {@link Readings} only when direct read is unavailable.
     */
    static Integer readSentryModeLive(Readings r, CarAccess access) {
        if (access != null) {
            Integer raw = access.read(Signal.SENTRY_MODE.id);
            if (raw == null) {
                raw = access.read(Signal.SENTRY_MODE.id, 0x80000000);
            }
            Object decoded = Signal.SENTRY_MODE.decode(raw);
            if (decoded instanceof Integer) {
                return (Integer) decoded;
            }
        }
        return r != null ? r.code(Signal.SENTRY_MODE) : null;
    }

    private static boolean isValidPct(Integer v) {
        return v != null && v >= 0 && v <= 100;
    }

    private static boolean isValidSetpoint(Float v) {
        return v != null && !Float.isNaN(v) && !Float.isInfinite(v) && v >= 14f && v <= 32f;
    }

    private static Float readSensorFloat(Readings r, CarAccess access, Signal signal) {
        Float v = r != null ? r.number(signal) : null;
        if (v == null && access != null) {
            v = access.sensor(signal.id);
        }
        if (v == null || Float.isNaN(v) || Float.isInfinite(v)) {
            return null;
        }
        // Guard against common ECARX sentinel values on uninitialized sensors.
        if ((signal == Signal.TEMP_INSIDE || signal == Signal.TEMP_OUTSIDE || signal == Signal.BATTERY_TEMP)
                && (v < -60f || v > 120f)) {
            return null;
        }
        return v;
    }

    private static Boolean readDoorBool(Readings r, CarAccess access, Signal signal) {
        Boolean b = r != null ? r.bool(signal) : null;
        if (b != null) return b;
        if (access == null) return null;
        Integer raw = signal.zone != 0 ? access.read(signal.id, signal.zone) : access.read(signal.id);
        if (raw == null) return null;
        return raw == 1;
    }

    private static boolean readDoorOpen(Readings r, CarAccess access, Signal signal) {
        return Boolean.TRUE.equals(readDoorBool(r, access, signal));
    }

    private static Boolean readSeatOccupied(Readings r, CarAccess access, Signal signal) {
        Boolean b = r != null ? r.bool(signal) : null;
        if (b != null) return b;
        if (access == null) return null;
        Integer raw = signal.kind == Signal.Kind.SENSOR_EVENT
                ? access.sensorEvent(signal.id)
                : (signal.zone != 0 ? access.read(signal.id, signal.zone) : access.read(signal.id));
        if (raw == null) return null;
        int low = raw & 0xFF;
        if (low == 2) return Boolean.TRUE;
        if (low == 1) return Boolean.FALSE;
        return null;
    }

    private static Boolean readBeltFastened(Readings r, CarAccess access, Signal signal) {
        Boolean b = r != null ? r.bool(signal) : null;
        if (b != null) return b;
        if (access == null) return null;
        Integer raw = access.sensorEvent(signal.id);
        if (raw == null) return null;
        int low = raw & 0xFF;
        if (low == 1) return Boolean.TRUE;
        if (low == 0) return Boolean.FALSE;
        return null;
    }

    private static double round1(float v) {
        return Math.round(v * 10.0) / 10.0;
    }

    // ================================================================= 运行时实例与流控制

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SnapshotCmdWorker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService ntfyWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SnapshotNtfyWorker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService diagWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SnapshotDiagWorker");
        t.setDaemon(true);
        return t;
    });
    private final RateLimiter rateLimiter = new RateLimiter();
    private final LastCaptureCache captureCache = new LastCaptureCache();

    private static final class ParkPhotoSnapshot {
        final byte[] jpeg;
        final long capturedElapsedMs;
        final long capturedEpochSec;
        final double lat;
        final double lon;

        ParkPhotoSnapshot(byte[] jpeg, long capturedElapsedMs, long capturedEpochSec, double lat, double lon) {
            this.jpeg = jpeg;
            this.capturedElapsedMs = capturedElapsedMs;
            this.capturedEpochSec = capturedEpochSec;
            this.lat = lat;
            this.lon = lon;
        }
    }

    private static final class UsbPhotoCacheEntry {
        final String key;
        final byte[] jpeg;
        final long cachedElapsedMs;

        UsbPhotoCacheEntry(String key, byte[] jpeg, long cachedElapsedMs) {
            this.key = key == null ? "" : key;
            this.jpeg = jpeg;
            this.cachedElapsedMs = cachedElapsedMs;
        }
    }

    private Context app;
    private boolean hooksInstalled;
    private boolean networkCallbackRegistered;
    private volatile long activeNetworkHandle = -1L;
    private volatile boolean activeNetworkValidated;
    private volatile long streamGeneration;
    private volatile Thread streamThread;
    private volatile HttpURLConnection activeConnection;
    private volatile long lastStreamActivityMs = 0L;
    private volatile boolean streamInBackoff = false;
    private volatile boolean streamHadError = false;
    private volatile long lastStreamErrLogAtMs = 0L;
    private long lastScreenOnAtMs = 0L;
    private long lastParkSnapPushAtMs = 0L;
    private long lastPushedTripId = -1L;
    private long lastPushedChargeId = -1L;
    private boolean wasDrivingObserved = false;
    private boolean wasDrivingForParkPhoto = false;
    private long lastAutoParkPhotoAttemptMs = 0L;
    private volatile ParkPhotoSnapshot lastParkPhoto;
    private volatile long lastDeliveredBtParkPhotoElapsedMs = 0L;
    private volatile long lastPushedParkPhotoElapsedMs = 0L;

    private volatile UsbPhotoCacheEntry lastUsbPhotoCache;

    private final Runnable clearParkPhotoCacheTask = () -> {
        ParkPhotoSnapshot snap = lastParkPhoto;
        if (snap != null && !isParkPhotoFresh(snap.jpeg, snap.capturedElapsedMs, SystemClock.elapsedRealtime())) {
            lastParkPhoto = null;
        }
    };
    private final Runnable clearUsbPhotoCacheTask = () -> {
        UsbPhotoCacheEntry entry = lastUsbPhotoCache;
        if (entry != null && !isUsbPhotoCacheFresh(
                entry.key, entry.jpeg, entry.cachedElapsedMs, entry.key, SystemClock.elapsedRealtime())) {
            lastUsbPhotoCache = null;
        }
    };
    private final Runnable clearStagedDiagCacheTask = () -> {
        StagedDiagSnapshot snap = this.stagedDiag;
        if (snap != null && (SystemClock.elapsedRealtime() - snap.stagedAtElapsedMs) > STAGED_DIAG_TTL_MS) {
            this.stagedDiag = null;
        }
    };

    private void scheduleParkPhotoCacheEviction() {
        main.removeCallbacks(clearParkPhotoCacheTask);
        main.postDelayed(clearParkPhotoCacheTask, PARK_PHOTO_TTL_MS + 1_000L);
    }

    private void scheduleUsbPhotoCacheEviction() {
        main.removeCallbacks(clearUsbPhotoCacheTask);
        main.postDelayed(clearUsbPhotoCacheTask, USB_PHOTO_CACHE_TTL_MS + 1_000L);
    }

    private void scheduleStagedDiagEviction() {
        main.removeCallbacks(clearStagedDiagCacheTask);
        main.postDelayed(clearStagedDiagCacheTask, STAGED_DIAG_TTL_MS + 1_000L);
    }

    private void evictTransientCachesOnSleep() {
        main.removeCallbacks(clearUsbPhotoCacheTask);
        main.removeCallbacks(clearStagedDiagCacheTask);
        lastUsbPhotoCache = null;
        stagedDiag = null;
    }

    static final long PARK_PHOTO_SETTLE_MS = 1_500L;
    static final long PARK_PHOTO_TTL_MS = 15L * 60_000L;
    static final long PARK_PHOTO_COOLDOWN_MS = 8_000L;
    static final long USB_PHOTO_CACHE_TTL_MS = 60_000L;
    static final int PARK_PHOTO_BT_MAX_BYTES = 720 * 1024;
    static final int PARK_PHOTO_BT_JPEG_QUALITY = 85;

    static boolean isParkPhotoFresh(byte[] jpeg, long capturedElapsedMs, long nowElapsedMs) {
        if (jpeg == null || jpeg.length == 0 || capturedElapsedMs <= 0L) {
            return false;
        }
        long age = nowElapsedMs - capturedElapsedMs;
        return age >= 0L && age <= PARK_PHOTO_TTL_MS;
    }

    static boolean isUsbPhotoCacheFresh(
            String cachedKey,
            byte[] cachedJpeg,
            long cachedElapsedMs,
            String requestedKey,
            long nowElapsedMs) {
        if (cachedKey == null || cachedKey.isEmpty() || !cachedKey.equals(requestedKey)) {
            return false;
        }
        if (cachedJpeg == null || cachedJpeg.length == 0 || cachedElapsedMs <= 0L) {
            return false;
        }
        long age = nowElapsedMs - cachedElapsedMs;
        return age >= 0L && age <= USB_PHOTO_CACHE_TTL_MS;
    }

    /**
     * Pure gate for silently pushing the cached 4-cam park spot photo over {@code ntfy} as a
     * fallback (e.g. when another driver without OpenZeekr BT parks out in town):
     * skips if already delivered over BT, skips duplicates, and skips Trusted Areas (where Sentry
     * doesn't arm).
     */
    static boolean shouldAutoPushParkPhotoToNtfy(
            byte[] jpeg,
            long capturedElapsedMs,
            long lastDeliveredBtElapsedMs,
            long lastPushedElapsedMs,
            long nowElapsedMs,
            double lat,
            double lon,
            java.util.List<com.kooo.evcam.automation.CarConfigStore.TrustedZone> trustedZones) {
        if (!isParkPhotoFresh(jpeg, capturedElapsedMs, nowElapsedMs)) {
            return false;
        }
        if (capturedElapsedMs == lastDeliveredBtElapsedMs || capturedElapsedMs == lastPushedElapsedMs) {
            return false;
        }
        String matchedZone = com.kooo.evcam.automation.CarConfigStore.matchTrustedZone(lat, lon, trustedZones);
        return matchedZone == null;
    }

    static String buildParkPhotoMetaJson(long tsSec, double lat, double lon, int bytes, boolean cached) {
        JsonObject o = new JsonObject();
        o.addProperty("tsSec", tsSec);
        if (Double.isFinite(lat) && Double.isFinite(lon) && (Math.abs(lat) > 0.0001 || Math.abs(lon) > 0.0001)) {
            o.addProperty("lat", lat);
            o.addProperty("lon", lon);
        }
        o.addProperty("bytes", bytes);
        o.addProperty("cached", cached);
        return o.toString();
    }

    private final Runnable parkSnapRunnable = this::publishParkSnapshotOnMain;
    private final Runnable autoParkPhotoRunnable = this::captureAutoParkPhotoOnMain;

    private SnapshotCommands() {
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        SnapshotCommands inst = instance();
        inst.main.post(() -> {
            inst.app = appCtx;
            if (!inst.hooksInstalled) {
                inst.hooksInstalled = true;
                ScreenState.addListener(inst);
                Telemetry.get().addListener(inst);
                CameraKeeper.get(appCtx).addListener(inst);
            }
            if (!ScreenState.dark() && inst.lastScreenOnAtMs == 0L) {
                inst.lastScreenOnAtMs = SystemClock.elapsedRealtime();
            }
            inst.seedParkLogCursorIfNeeded();
            inst.registerNetworkCallbackIfNeeded(appCtx);
            com.kooo.evcam.voice.FloatingVoiceMicOverlay.syncWithConfig(appCtx);
            inst.refresh();
        });
    }

    public static void settingsChanged(Context context) {
        Context appCtx = context.getApplicationContext();
        SnapshotCommands inst = instance();
        inst.main.post(() -> {
            inst.app = appCtx;
            inst.registerNetworkCallbackIfNeeded(appCtx);
            inst.refresh();
        });
    }

    /**
     * Called by {@link CarBtWakeReceiver} when a paired phone connects over Bluetooth:
     * ensures hooks are installed and forces a fresh {@code ntfy} command stream if stale/backing off.
     */
    public static void wakeFromBluetooth(Context context) {
        wakeInternal(context, false);
    }

    /**
     * Called by {@link com.kooo.evcam.KeepAliveWorker} after deep-sleep wake (including non-BT drives
     * where another family member drives the car): safely reconciles {@link ScreenState}/{@link Telemetry}
     * on the main thread and nudges the {@code ntfy} command stream promptly if eligible.
     */
    public static void wakeFromKeepAlive(Context context) {
        wakeInternal(context, true);
    }

    private static void wakeInternal(Context context, boolean refreshScreenAndTelemetry) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        SnapshotCommands inst = instance();
        inst.main.post(() -> {
            inst.app = appCtx;
            if (!inst.hooksInstalled) {
                inst.hooksInstalled = true;
                ScreenState.addListener(inst);
                Telemetry.get().addListener(inst);
                CameraKeeper.get(appCtx).addListener(inst);
            }
            if (refreshScreenAndTelemetry) {
                try {
                    ScreenState.refresh();
                } catch (RuntimeException ignored) {
                }
            }
            if (!ScreenState.dark() && inst.lastScreenOnAtMs == 0L) {
                inst.lastScreenOnAtMs = SystemClock.elapsedRealtime();
            }
            inst.seedParkLogCursorIfNeeded();
            inst.registerNetworkCallbackIfNeeded(appCtx);
            inst.forceReconnectIfStaleOnMain();
            if (refreshScreenAndTelemetry) {
                try {
                    Telemetry.get().reconcileNow(false, () -> inst.main.post(inst::forceReconnectIfStaleOnMain));
                } catch (RuntimeException ignored) {
                }
            }
        });
    }

    /**
     * Pure gate deciding whether a wake signal ({@code onScreenOn}, {@code wakeFromBluetooth},
     * or {@code wakeFromKeepAlive}) should replace an already-alive SSE stream thread that may be
     * stuck in a 55 s half-open read after deep sleep or sleeping in exponential backoff.
     */
    static boolean shouldForceReconnectOnWake(boolean threadAlive, boolean inBackoff,
                                              long lastActivityMs, long nowMs) {
        return shouldForceReconnectOnWake(threadAlive, inBackoff, lastActivityMs, 0L, nowMs);
    }

    static boolean shouldForceReconnectOnWake(boolean threadAlive, boolean inBackoff,
                                              long lastActivityMs, long streamStartedAtMs,
                                              long nowMs) {
        if (!threadAlive) {
            return false;
        }
        if (inBackoff) {
            return true;
        }
        if (lastActivityMs <= 0L) {
            // Do not kill a brand-new stream while it is still completing its initial TLS handshake.
            if (streamStartedAtMs > 0L && nowMs >= streamStartedAtMs
                    && (nowMs - streamStartedAtMs) < STREAM_STALE_WAKE_MS) {
                return false;
            }
            return true;
        }
        if (nowMs < lastActivityMs) {
            return true;
        }
        return (nowMs - lastActivityMs) >= STREAM_STALE_WAKE_MS;
    }

    /**
     * Pure gate deciding whether a failed {@code park_snap} publish should be retried once after
     * {@link #PARK_SNAP_RETRY_DELAY_MS} (handles transient eSIM handoffs right as the car parks).
     */
    static boolean shouldRetryParkSnap(boolean firstAttemptOk, boolean screenStillDark,
                                       boolean ready, boolean exited) {
        return !firstAttemptOk && screenStillDark && ready && !exited;
    }

    /**
     * Pure gate deciding whether {@link #onScreenOff()} should schedule a silent last-gasp
     * {@code park_snap} push to {@code ntfy} before head-unit sleep.
     */
    static boolean shouldPublishParkSnapshot(boolean ready, boolean exited,
                                             long screenOnAtMs, long lastPushAtMs, long nowMs) {
        if (!ready || exited) {
            return false;
        }
        if (screenOnAtMs <= 0L || nowMs < screenOnAtMs) {
            return false;
        }
        if (nowMs - screenOnAtMs < PARK_SNAP_MIN_SCREEN_ON_MS) {
            return false;
        }
        if (lastPushAtMs > 0L && nowMs - lastPushAtMs < PARK_SNAP_COOLDOWN_MS) {
            return false;
        }
        return true;
    }

    private void seedParkLogCursorIfNeeded() {
        final Context ctx = app;
        if (ctx == null) {
            return;
        }
        worker.execute(() -> {
            if (lastPushedTripId < 0L) {
                lastPushedTripId = com.kooo.evcam.automation.TripChargeRecorder.latestTripId(ctx);
            }
            if (lastPushedChargeId < 0L) {
                lastPushedChargeId = com.kooo.evcam.automation.TripChargeRecorder.latestChargeId(ctx);
            }
        });
    }

    /**
     * Pure watchdog staleness check used while the command stream is eligible to listen (e.g., parked
     * in Sentry Mode). Detects half-open TCP sockets silently dropped by mobile carrier NATs when
     * {@code ntfy.sh}'s 45 s keepalive stops arriving.
     */
    static boolean isStreamWatchdogStale(boolean threadAlive, boolean inBackoff,
                                         long lastActivityMs, long streamStartedAtMs, long nowMs) {
        if (!threadAlive) {
            return true;
        }
        if (inBackoff) {
            return false;
        }
        long refMs = lastActivityMs > 0L ? lastActivityMs : streamStartedAtMs;
        if (refMs <= 0L || nowMs < refMs) {
            return false;
        }
        return (nowMs - refMs) >= STREAM_WATCHDOG_STALE_MS;
    }

    /** Called by {@link SentryAlerts} whenever Sentry proves live network connectivity; nudges a stale command stream. */
    public static void noteSentryActivity() {
        SnapshotCommands inst = instance();
        inst.main.post(inst::forceReconnectIfStaleOnMain);
    }

    /** 哨兵提醒或主动抓拍拿到环视原图时顺便更新 15 分钟缓存，并顺手拉活可能半开的命令流。 */
    public static void noteCapture(File surroundFile) {
        SnapshotCommands inst = instance();
        if (surroundFile != null) {
            inst.captureCache.record(surroundFile, SystemClock.elapsedRealtime());
        }
        inst.main.post(inst::forceReconnectIfStaleOnMain);
    }

    private void registerNetworkCallbackIfNeeded(Context appCtx) {
        if (networkCallbackRegistered || appCtx == null) {
            return;
        }
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            android.net.Network cur = cm.getActiveNetwork();
            if (cur != null) {
                activeNetworkHandle = cur.getNetworkHandle();
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(cur);
                activeNetworkValidated = caps != null
                        && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            }
            cm.registerDefaultNetworkCallback(new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    if (network == null) return;
                    boolean validated = false;
                    try {
                        android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                        validated = caps != null
                                && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    } catch (RuntimeException ignored) {
                    }
                    onNetworkObserved(network.getNetworkHandle(), validated);
                }

                @Override
                public void onCapabilitiesChanged(android.net.Network network,
                                                  android.net.NetworkCapabilities networkCapabilities) {
                    if (network == null || networkCapabilities == null) return;
                    boolean validated = networkCapabilities.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    onNetworkObserved(network.getNetworkHandle(), validated);
                }

                @Override
                public void onLost(android.net.Network network) {
                    if (network != null && network.getNetworkHandle() == activeNetworkHandle) {
                        activeNetworkValidated = false;
                    }
                }
            });
            networkCallbackRegistered = true;
        } catch (Throwable ignored) {
            // Gracefully ignored in Robolectric/JVM tests or when ACCESS_NETWORK_STATE is absent.
        }
    }

    private void onNetworkObserved(long newHandle, boolean newValidated) {
        long prevHandle = activeNetworkHandle;
        boolean prevValidated = activeNetworkValidated;
        activeNetworkHandle = newHandle;
        activeNetworkValidated = newValidated;
        if (!shouldReconnectOnNetworkChange(prevHandle, prevValidated, newHandle, newValidated)) {
            return;
        }
        main.post(this::forceReconnectForNetworkChange);
    }

    private static final class StagedDiagSnapshot {
        final String fileName;
        final byte[] rawBytes;
        final byte[] gzipBytes;
        final long stagedAtElapsedMs;
        final boolean manual;

        StagedDiagSnapshot(String fileName, byte[] rawBytes, byte[] gzipBytes,
                           long stagedAtElapsedMs, boolean manual) {
            this.fileName = fileName == null ? "" : fileName;
            this.rawBytes = rawBytes;
            this.gzipBytes = gzipBytes;
            this.stagedAtElapsedMs = stagedAtElapsedMs;
            this.manual = manual;
        }

        StagedDiagSnapshot withGzip(byte[] gz) {
            return new StagedDiagSnapshot(fileName, rawBytes, gz, stagedAtElapsedMs, manual);
        }

        StagedDiagSnapshot withoutManualFlag() {
            return new StagedDiagSnapshot(fileName, rawBytes, gzipBytes, stagedAtElapsedMs, false);
        }
    }

    private volatile StagedDiagSnapshot stagedDiag;
    private static final long STAGED_DIAG_TTL_MS = 3 * 60_000L;
    private static final long STAGED_DIAG_MANUAL_TTL_MS = 30_000L;

    static boolean shouldReuseStagedDiag(boolean hasStaged, long ageMs, int offset, boolean manualStaged) {
        return shouldReuseStagedDiag(hasStaged, ageMs, offset, manualStaged, false);
    }

    static boolean shouldReuseStagedDiag(
            boolean hasStaged, long ageMs, int offset, boolean manualStaged, boolean reuseRequested) {
        if (!hasStaged || ageMs < 0L || ageMs > STAGED_DIAG_TTL_MS) {
            return false;
        }
        if (offset > 0) {
            return true;
        }
        return (manualStaged || reuseRequested) && ageMs <= STAGED_DIAG_MANUAL_TTL_MS;
    }

    /**
     * Stages a freshly-built diagnostics JSON snapshot (e.g. when user taps "Send via BT" in
     * {@code DiagnosticsActivity}) and ensures {@link CarBtBridgeServer} is listening so the phone
     * receives it instantaneously over Bluetooth RFCOMM.
     */
    public static void stageDiagnosticsJson(Context context, String fileName, byte[] utf8Bytes) {
        if (context == null || utf8Bytes == null || utf8Bytes.length == 0) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        SnapshotCommands inst = instance();
        inst.stagedDiag = new StagedDiagSnapshot(fileName, utf8Bytes, null, SystemClock.elapsedRealtime(), true);
        inst.scheduleStagedDiagEviction();
        CarBtBridgeServer.start(appCtx);
    }

    /** One-line English runtime summary for {@code DiagnosticsCollector}. */
    public static String streamDiagnosticsSummary(Context context) {
        SnapshotCommands inst = instance();
        boolean ready = context != null && AlertStore.of(context).ready();
        boolean exited = context != null && UserExit.isExited(context);
        boolean eligible = inst.canListenNow();
        Thread t = inst.streamThread;
        boolean alive = t != null && t.isAlive();
        long actMs = inst.lastStreamActivityMs;
        long agoSec = actMs > 0L ? Math.max(0L, (SystemClock.elapsedRealtime() - actMs) / 1000L) : -1L;
        return "ntfyReady=" + ready
                + " exited=" + exited
                + " eligible=" + eligible
                + " streamAlive=" + alive
                + " inBackoff=" + inst.streamInBackoff
                + " hadError=" + inst.streamHadError
                + " lastActivity=" + (agoSec < 0 ? "none" : agoSec + "s ago")
                + " btBridge=" + CarBtBridgeServer.status();
    }

    private void forceReconnectForNetworkChange() {
        if (!canListenNow()) {
            return;
        }
        if (streamThread != null && streamThread.isAlive()) {
            BlackBox.note("Remote bridge: network changed, reconnecting command stream");
            stopStream();
        }
        refresh();
    }

    /**
     * Pure network-change reconnect trigger:
     * reconnects immediately on a default-network handoff (e.g. home Wi-Fi -> LTE or new cellular
     * bearer after a tunnel) or when the current network transitions from unvalidated to validated
     * (e.g. exiting an underground garage), while ignoring routine RSSI/link-speed updates on an
     * already-validated network.
     */
    static boolean shouldReconnectOnNetworkChange(long prevHandle, boolean prevValidated,
                                                  long newHandle, boolean newValidated) {
        if (newHandle < 0L) {
            return false;
        }
        if (prevHandle >= 0L && newHandle != prevHandle) {
            return true;
        }
        return !prevValidated && newValidated;
    }

    /**
     * Pure reconnect delay rule for {@link #runStreamLoop}:
     * <ul>
     *   <li>Clean server EOF (after HTTP 200): fast 1 s reconnect.</li>
     *   <li>HTTP non-200 (e.g. 429 / 5xx): exponential backoff up to 60 s.</li>
     *   <li>Network I/O drop while awake/driving: exponential backoff capped at 10 s (vs 30 s parked).</li>
     * </ul>
     */
    static long nextReconnectDelayMs(long currentBackoffMs, boolean cleanEof,
                                     boolean httpError, boolean activeDrivingOrAwake) {
        if (cleanEof) {
            return STREAM_BACKOFF_INITIAL_MS;
        }
        long base = currentBackoffMs <= 0L ? STREAM_BACKOFF_INITIAL_MS : currentBackoffMs;
        if (httpError) {
            return Math.min(STREAM_BACKOFF_HTTP_MAX_MS, Math.max(STREAM_BACKOFF_INITIAL_MS * 2L, base * 2L));
        }
        long cap = activeDrivingOrAwake ? STREAM_BACKOFF_DRIVING_MAX_MS : STREAM_BACKOFF_PARKED_MAX_MS;
        return Math.min(cap, Math.max(STREAM_BACKOFF_INITIAL_MS, base * 2L));
    }

    private boolean isDrivingNow() {
        try {
            return com.kooo.evcam.camera.ChannelFacts.drivingNow();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * True when the vehicle ignition is actively ON/DRIVING with the center screen awake
     * (never true during ACC remote pre-cool/sleep). Ensures ntfy + BT bridge open promptly
     * even in Park right after a background wake for any driver.
     */
    static boolean isIgnitionAwake(Integer ignitionCode, Boolean screenPowerEventDark) {
        if (ignitionCode == null) {
            return false;
        }
        if (ignitionCode == Signal.IGNITION_DRIVING) {
            return true;
        }
        return ignitionCode == Signal.IGNITION_ON && Boolean.FALSE.equals(screenPowerEventDark);
    }

    private volatile AppConfig cachedCfg;

    private AppConfig cachedAppConfig(Context ctx) {
        AppConfig c = cachedCfg;
        if (c == null && ctx != null) {
            c = new AppConfig(ctx.getApplicationContext());
            cachedCfg = c;
        }
        return c;
    }

    private boolean canListenNow() {
        if (app == null) {
            return false;
        }
        boolean ready = AlertStore.of(app).ready();
        boolean exited = UserExit.isExited(app);
        if (!ready || exited) {
            return false;
        }
        boolean parked = Parked.is();
        boolean screenDark = ScreenState.dark();
        boolean androidOff = ScreenState.androidOff();
        boolean driving = isDrivingNow();
        Readings r = Telemetry.get().readings();
        Integer sentryCode = r != null
                ? com.kooo.evcam.telemetry.Sentry.forDecisions(r.code(Signal.SENTRY_MODE))
                : null;
        boolean ignitionAwake = r != null && Telemetry.get().carLinkConnected()
                && isIgnitionAwake(r.code(Signal.IGNITION), r.bool(Signal.SCREEN_POWER_EVENT));
        boolean recInDark = (parked || screenDark)
                && !(!androidOff && (driving || ignitionAwake))
                && recordingInDark(app);
        return shouldListen(
                ready,
                exited,
                parked,
                screenDark,
                androidOff,
                recInDark,
                sentryCode,
                driving,
                ignitionAwake
        );
    }

    /** Backwards-compatible overload defaulting {@code driving = false, ignitionAwake = false}. */
    static boolean shouldListen(boolean ready, boolean exited, boolean parked, boolean screenDark,
                                boolean androidOff, boolean recordingInDark, Integer sentryDecisionCode) {
        return shouldListen(ready, exited, parked, screenDark, androidOff, recordingInDark, sentryDecisionCode, false, false);
    }

    /** Backwards-compatible overload defaulting {@code ignitionAwake = false}. */
    static boolean shouldListen(boolean ready, boolean exited, boolean parked, boolean screenDark,
                                boolean androidOff, boolean recordingInDark, Integer sentryDecisionCode,
                                boolean driving) {
        return shouldListen(ready, exited, parked, screenDark, androidOff, recordingInDark, sentryDecisionCode, driving, false);
    }

    /**
     * Pure command-stream eligibility check:
     * <ul>
     *   <li>Owner awake in car ({@code !parked && !screenDark})</li>
     *   <li>Actively driving ({@code !androidOff && driving}) or powered ON/DRIVING ({@code !androidOff && ignitionAwake})
     *       — keeps Sync, Telemetry, Sunshade, and Snapshots reachable for any driver even if
     *       {@code ScreenState.dark()}/{@code Parked.is()} missed human-entry evidence after a background start</li>
     *   <li>Dark Sentry dashcam recording active ({@code recordingInDark})</li>
     *   <li>Sentry Mode active/armed ({@code sentryDecisionCode >= 1}) while head unit is awake
     *       ({@code !androidOff}) — keeps telemetry, config sync, warn, and USB recovery working even
     *       when Sentry was armed remotely after head-unit sleep and Android 12 blocked camera reopen.</li>
     * </ul>
     */
    static boolean shouldListen(boolean ready, boolean exited, boolean parked, boolean screenDark,
                                boolean androidOff, boolean recordingInDark, Integer sentryDecisionCode,
                                boolean driving, boolean ignitionAwake) {
        if (!ready || exited) {
            return false;
        }
        boolean awakeInCar = !parked && !screenDark;
        boolean drivingOrIgnitionAwake = !androidOff && (driving || ignitionAwake);
        boolean sentryAwake = !androidOff
                && sentryDecisionCode != null
                && sentryDecisionCode >= com.kooo.evcam.telemetry.Sentry.ON;
        return awakeInCar || drivingOrIgnitionAwake || recordingInDark || sentryAwake;
    }

    /**
     * Pure eligibility check for remote {@link CommandKind#SUNSHADE} commands (BT RFCOMM / ntfy):
     * allowed whenever the head unit is awake in car, driving, or awake parked in Sentry Mode so
     * OpenZeekr can confirm/close the shade via {@code ntfy} before falling back to Zeekr Cloud.
     */
    static boolean canRunSunshadeCommand(boolean parked, boolean screenDark, boolean androidOff,
                                         boolean driving, boolean recordingInDark,
                                         Integer sentryDecisionCode) {
        if (androidOff) {
            return false;
        }
        boolean awakeInCar = !parked && !screenDark;
        boolean sentryAwake = sentryDecisionCode != null
                && sentryDecisionCode >= com.kooo.evcam.telemetry.Sentry.ON;
        return awakeInCar || driving || recordingInDark || sentryAwake;
    }

    private boolean recordingInDark(Context app) {
        try {
            AppConfig cfg = cachedAppConfig(app);
            return cfg != null && cfg.isScreenOffKeepRecording() && CameraKeeper.get(app).isRecording();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Callback used by {@link CarBtBridgeServer} to receive command replies directly over RFCOMM. */
    interface ReplySink {
        void onReply(boolean ok, String reqId, String tags, String title,
                     String message, long cfgVersion, byte[] binary);
    }

    /** Commands permitted over an authenticated local Bluetooth RFCOMM link even when freshly parked. */
    static boolean isAllowedOnParkedBtBridge(CommandKind kind) {
        return kind == CommandKind.DIAG_JSON
                || kind == CommandKind.DIAG_STATE
                || kind == CommandKind.PARK_PHOTO
                || kind == CommandKind.USB_LIST
                || kind == CommandKind.USB_PHOTO
                || kind == CommandKind.USB_VIDEO_LIST
                || kind == CommandKind.USB_VIDEO_FIND
                || kind == CommandKind.USB_VIDEO_THUMB
                || kind == CommandKind.USB_VIDEO_CLIP
                || kind == CommandKind.USB_VIDEO_CHUNK
                || kind == CommandKind.VOICE_AUDIO_FETCH
                || kind == CommandKind.VOICE_STATE;
    }

    /** True for commands that may ONLY execute over local Bluetooth RFCOMM (never over ntfy). */
    static boolean isBluetoothOnlyCommand(CommandKind kind) {
        return kind == CommandKind.USB_VIDEO_LIST
                || kind == CommandKind.USB_VIDEO_FIND
                || kind == CommandKind.USB_VIDEO_THUMB
                || kind == CommandKind.USB_VIDEO_CLIP
                || kind == CommandKind.USB_VIDEO_CHUNK
                || kind == CommandKind.VOICE_AUDIO_FETCH
                || kind == CommandKind.VOICE_STATE;
    }

    /** Dispatches a validated command received over the local Classic Bluetooth RFCOMM bridge. */
    static void dispatchLocalBridgeCommand(CommandSpec spec, byte[] directBinary, ReplySink sink) {
        if (spec == null || sink == null) {
            return;
        }
        SnapshotCommands inst = instance();
        inst.main.post(() -> {
            if (inst.app == null) {
                sink.onReply(false, spec.reqId, "", "Car not ready", "Car command channel inactive", 0L, null);
                return;
            }
            if (!isAllowedOnParkedBtBridge(spec.kind) && !inst.canListenNow()) {
                sink.onReply(false, spec.reqId, "", "Car not ready", "Car command channel inactive", 0L, null);
                return;
            }
            inst.handleCommandOnMain(spec, directBinary, sink);
        });
    }

    private void forceReconnectIfStaleOnMain() {
        if (!canListenNow()) {
            refresh();
            return;
        }
        Thread cur = streamThread;
        if (shouldForceReconnectOnWake(
                cur != null && cur.isAlive(),
                streamInBackoff,
                lastStreamActivityMs,
                streamStartedAtMs,
                SystemClock.elapsedRealtime())) {
            BlackBox.note("Remote bridge: wake signal received, reconnecting stale command stream");
            stopStream();
        }
        refresh();
    }

    private volatile long streamStartedAtMs = 0L;
    private boolean streamWatchdogScheduled = false;

    private final Runnable streamWatchdogRunnable = new Runnable() {
        @Override
        public void run() {
            streamWatchdogScheduled = false;
            if (!canListenNow()) {
                return;
            }
            Thread cur = streamThread;
            if (isStreamWatchdogStale(
                    cur != null && cur.isAlive(),
                    streamInBackoff,
                    lastStreamActivityMs,
                    streamStartedAtMs,
                    SystemClock.elapsedRealtime())) {
                BlackBox.note("Remote bridge: stream watchdog detected stale/half-open socket, reconnecting");
                stopStream();
                refresh();
                return;
            }
            scheduleStreamWatchdogIfNeeded();
        }
    };

    private void scheduleStreamWatchdogIfNeeded() {
        if (!streamWatchdogScheduled) {
            streamWatchdogScheduled = true;
            main.postDelayed(streamWatchdogRunnable, STREAM_WATCHDOG_INTERVAL_MS);
        }
    }

    private void refresh() {
        if (!canListenNow()) {
            stopStream();
            CarBtBridgeServer.stop();
            return;
        }
        AlertStore store = AlertStore.of(app);
        String streamUrl = NtfyRequest.commandStreamUrl(store.server(), store.topic());
        if (streamUrl.isEmpty()) {
            stopStream();
            CarBtBridgeServer.stop();
            return;
        }
        CarBtBridgeServer.start(app);
        if (streamThread != null && streamThread.isAlive()) {
            scheduleStreamWatchdogIfNeeded();
            return;
        }
        long gen = ++streamGeneration;
        lastStreamActivityMs = 0L;
        streamStartedAtMs = SystemClock.elapsedRealtime();
        streamInBackoff = false;
        Thread t = new Thread(() -> runStreamLoop(gen), "SnapshotCmdStream");
        t.setDaemon(true);
        streamThread = t;
        t.start();
        main.removeCallbacks(streamWatchdogRunnable);
        streamWatchdogScheduled = false;
        scheduleStreamWatchdogIfNeeded();
        BlackBox.note("Remote bridge: started listening on ntfy command stream");
    }

    private void stopStream() {
        main.removeCallbacks(streamWatchdogRunnable);
        streamWatchdogScheduled = false;
        streamGeneration++;
        lastStreamActivityMs = 0L;
        streamStartedAtMs = 0L;
        streamInBackoff = false;
        HttpURLConnection conn = activeConnection;
        activeConnection = null;
        if (conn != null) {
            new Thread(() -> {
                try {
                    conn.disconnect();
                } catch (RuntimeException ignored) {
                }
            }, "SnapshotCmdClose").start();
        }
        Thread t = streamThread;
        streamThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    private void noteStreamErrorThrottled(String reason) {
        long now = SystemClock.elapsedRealtime();
        if (lastStreamErrLogAtMs == 0L || now < lastStreamErrLogAtMs
                || (now - lastStreamErrLogAtMs) >= STREAM_ERR_LOG_COOLDOWN_MS) {
            lastStreamErrLogAtMs = now;
            BlackBox.note("Remote bridge: command stream disconnected (" + reason + "), waiting to reconnect");
        }
    }

    private void runStreamLoop(long gen) {
        long backoffMs = STREAM_BACKOFF_INITIAL_MS;
        while (gen == streamGeneration && !Thread.currentThread().isInterrupted()) {
            streamInBackoff = false;
            AlertStore store = AlertStore.of(app);
            String url = NtfyRequest.commandStreamUrl(store.server(), store.topic());
            if (url.isEmpty() || !canListenNow()) {
                break;
            }
            HttpURLConnection conn = null;
            boolean cleanEof = false;
            boolean httpError = false;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(STREAM_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(STREAM_READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept", "application/x-ndjson");
                conn.setRequestProperty("Accept-Encoding", "identity");
                activeConnection = conn;
                int code = conn.getResponseCode();
                if (code == 200) {
                    backoffMs = STREAM_BACKOFF_INITIAL_MS;
                    lastStreamActivityMs = SystemClock.elapsedRealtime();
                    if (streamHadError) {
                        streamHadError = false;
                        BlackBox.note("Remote bridge: command stream reconnected");
                    }
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (gen == streamGeneration && (line = reader.readLine()) != null) {
                            lastStreamActivityMs = SystemClock.elapsedRealtime();
                            CommandSpec spec = CommandSpec.parseNdjsonLine(line, System.currentTimeMillis() / 1000L);
                            if (spec != null) {
                                main.post(() -> handleCommandOnMain(spec));
                            }
                        }
                    }
                    cleanEof = true;
                } else {
                    httpError = true;
                    streamHadError = true;
                    noteStreamErrorThrottled("HTTP " + code);
                }
            } catch (IOException | RuntimeException e) {
                if (gen != streamGeneration) {
                    break;
                }
                streamHadError = true;
                noteStreamErrorThrottled(e.getClass().getSimpleName());
            } finally {
                if (activeConnection == conn) {
                    activeConnection = null;
                }
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            if (gen != streamGeneration) break;
            boolean activeDrivingOrAwake = (!Parked.is() && !ScreenState.dark()) || isDrivingNow();
            backoffMs = nextReconnectDelayMs(backoffMs, cleanEof, httpError, activeDrivingOrAwake);
            streamInBackoff = true;
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } finally {
                streamInBackoff = false;
            }
        }
    }

    private void handleCommandOnMain(CommandSpec spec) {
        handleCommandOnMain(spec, null, null);
    }

    private void handleCommandOnMain(CommandSpec spec, byte[] directBinary, ReplySink sink) {
        if (!canListenNow() && !(sink != null && isAllowedOnParkedBtBridge(spec.kind))) {
            BlackBox.note("Remote bridge: ignored cmd=" + spec.kind.wire + " (channel inactive)");
            if (sink != null) {
                sink.onReply(false, spec.reqId, "", "Car not ready", "Car command channel inactive", 0L, null);
            }
            return;
        }
        if (spec.kind == CommandKind.SUNSHADE_CFG) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, cfgAckTags(spec.reqId, spec.cfgVersion, false),
                            "Duplicate request", "Command already processed", spec.cfgVersion, null);
                }
                return;
            }
            com.kooo.evcam.automation.AutoSunshadeStore sunStore =
                    com.kooo.evcam.automation.AutoSunshadeStore.of(app);
            String ackDetail;
            if (spec.amCloseElevDeg >= 0 || spec.pmOpenElevDeg >= 0) {
                int am = spec.amCloseElevDeg >= 0 ? spec.amCloseElevDeg : sunStore.amCloseElevDeg();
                int pm = spec.pmOpenElevDeg >= 0 ? spec.pmOpenElevDeg : sunStore.pmOpenElevDeg();
                sunStore.setElevationAngles(am, pm);
                ackDetail = "am=" + am + "deg pm=" + pm + "deg";
                BlackBox.note("自动遮阳帘：同步太阳高度角 " + ackDetail);
            } else {
                sunStore.setOffsets(spec.sunriseOffsetMin, spec.sunsetOffsetMin);
                ackDetail = "rise=" + spec.sunriseOffsetMin + "m set=" + spec.sunsetOffsetMin + "m";
                BlackBox.note("自动遮阳帘：同步手机偏移 " + ackDetail);
            }
            com.kooo.evcam.automation.AutoSunshade.settingsChanged(app);
            sendCfgAck(spec.reqId, spec.cfgVersion, true, ackDetail, sink);
            return;
        }
        if (spec.kind == CommandKind.CAR_CFG) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, cfgAckTags(spec.reqId, spec.cfgVersion, false),
                            "Duplicate request", "Command already processed", spec.cfgVersion, null);
                }
                return;
            }
            long appliedVer = CarConfigStore.of(app).applyRemoteConfig(
                    app, spec.rawPayload, System.currentTimeMillis());
            BlackBox.note("Car config: synced phone profile v=" + appliedVer + (sink != null ? " (BT)" : ""));
            com.kooo.evcam.automation.ReadyToDrive.configUpdated(app);
            com.kooo.evcam.automation.AirRecircKeeper.configUpdated(app);
            com.kooo.evcam.automation.ValetGuard.configUpdated(app);
            com.kooo.evcam.automation.OfflineAutoSentry.configUpdated(app);
            sendCfgAck(spec.reqId, appliedVer, true, "v=" + appliedVer, sink);
            return;
        }
        if (spec.kind == CommandKind.CLIMATE_HANDOFF) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, cfgAckTags(spec.reqId, 0L, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            float tempC = 22.0f;
            String mode = "cool";
            long nowSec = System.currentTimeMillis() / 1000L;
            long validUntilSec = nowSec + 1800L;
            long issuedAtSec = 0L;
            boolean explicitClear = false;
            boolean rapidSet = false;
            boolean rapidHint = true;
            if (spec.rawPayload != null) {
                try {
                    if (spec.rawPayload.has("tempC") && spec.rawPayload.get("tempC").isJsonPrimitive()) {
                        tempC = spec.rawPayload.get("tempC").getAsFloat();
                    }
                    if (spec.rawPayload.has("mode") && spec.rawPayload.get("mode").isJsonPrimitive()) {
                        mode = spec.rawPayload.get("mode").getAsString();
                    }
                    if (spec.rawPayload.has("rapid") && spec.rawPayload.get("rapid").isJsonPrimitive()) {
                        rapidSet = true;
                        rapidHint = spec.rawPayload.get("rapid").getAsBoolean();
                    }
                    if (spec.rawPayload.has("validUntilSec") && spec.rawPayload.get("validUntilSec").isJsonPrimitive()) {
                        long v = spec.rawPayload.get("validUntilSec").getAsLong();
                        if (v <= 0L) {
                            explicitClear = true;
                        } else {
                            validUntilSec = v;
                        }
                    }
                    if (spec.rawPayload.has("ts") && spec.rawPayload.get("ts").isJsonPrimitive()) {
                        issuedAtSec = spec.rawPayload.get("ts").getAsLong();
                    }
                } catch (RuntimeException ignored) {
                }
            }
            CarConfigStore cfgStore = CarConfigStore.of(app);
            if (explicitClear) {
                cfgStore.clearClimateHandoff(Math.max(nowSec, issuedAtSec));
                BlackBox.note("远程空调接力：收到取消指令，已清除");
                sendCfgAck(spec.reqId, cfgStore.cfgVersion(), true, "handoff cleared", sink);
            } else {
                boolean stored = cfgStore.setClimateHandoff(tempC, mode, validUntilSec, issuedAtSec);
                if (!stored) {
                    BlackBox.note("远程空调接力：忽略过期请求 ts=" + issuedAtSec
                            + " (<= handled=" + cfgStore.lastHandoffHandledSec() + ")");
                    sendCfgAck(spec.reqId, cfgStore.cfgVersion(), true, "stale handoff ignored", sink);
                } else {
                    BlackBox.note("远程空调接力：收到 " + mode + " " + tempC + "°C，有效至 " + validUntilSec);
                    if (Parked.is()) {
                        // Head unit is awake while parked (e.g. Sentry / remote pre-cool): force inner recirc + Fan Level 9 boost.
                        Float cabinC = Telemetry.get().readings().number(Signal.TEMP_INSIDE);
                        Boolean rapidArg = rapidSet ? Boolean.valueOf(rapidHint) : null;
                        com.kooo.evcam.button.CarMoves.runRemote(app, "smart_climate_parked_boost",
                                com.kooo.evcam.button.CarMoves.parkedClimateBoost(tempC, mode, cabinC, rapidArg),
                                (res, detail) -> BlackBox.note("远程预冷增强结果=" + res + " (" + detail + ")"));
                    }
                    com.kooo.evcam.automation.ReadyToDrive.configUpdated(app);
                    sendCfgAck(spec.reqId, cfgStore.cfgVersion(), true,
                            String.format(Locale.US, "handoff %.1fC", tempC), sink);
                }
            }
            return;
        }
        if (spec.kind == CommandKind.HUD_CFG) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, cfgAckTags(spec.reqId, 0L, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            String hudJson = "";
            if (spec.rawPayload != null) {
                if (spec.rawPayload.has("config") && spec.rawPayload.get("config").isJsonObject()) {
                    hudJson = spec.rawPayload.get("config").getAsJsonObject().toString();
                } else if (spec.rawPayload.has("configJson") && spec.rawPayload.get("configJson").isJsonPrimitive()) {
                    hudJson = spec.rawPayload.get("configJson").getAsString();
                }
            }
            if (hudJson.isEmpty()) {
                sendCfgAck(spec.reqId, 0L, false, "missing hud config", sink);
                return;
            }
            com.kooo.evcam.hudnav.HudNavServer.applyExternalConfigJson(app, hudJson);
            sendCfgAck(spec.reqId, 0L, true, "hud_cfg applied", sink);
            return;
        }
        if (spec.kind == CommandKind.DIAG_JSON) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, diagJsonTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            sendDiagJsonReply(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.DIAG_STATE) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, diagStateTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            sendDiagStateReply(spec.reqId, sink);
            return;
        }
        if (spec.kind == CommandKind.STATUS) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, statusReplyTags(spec.reqId),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            sendLiveStatusReply(spec.reqId, sink);
            return;
        }
        if (spec.kind == CommandKind.SECURE_ALL) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, secureAckTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            boolean armSentry = false;
            if (spec.rawPayload != null) {
                try {
                    if (spec.rawPayload.has("armSentry") && spec.rawPayload.get("armSentry").isJsonPrimitive()) {
                        armSentry = spec.rawPayload.get("armSentry").getAsBoolean();
                    }
                } catch (RuntimeException ignored) {
                }
            }
            CarMoves.runRemote(app, "secure_all", CarMoves.secureAll(armSentry),
                    (res, detail) -> sendSecureAck(spec.reqId, res, detail, sink));
            return;
        }
        if (spec.kind == CommandKind.FIND_LIGHTS) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, findAckTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            CarMoves.runRemote(app, "find_lights", CarMoves.findLights(),
                    (res, detail) -> sendFindAck(spec.reqId, res, detail, sink));
            return;
        }
        if (spec.kind == CommandKind.WARN) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, warnAckTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleWarnCommand(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.WARN_AUDIO) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, warnAckTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleWarnAudioCommand(spec, directBinary, sink);
            return;
        }
        if (spec.kind == CommandKind.SAVE_DETER_AUDIO) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, warnAckTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleSaveDeterAudioCommand(spec, directBinary, sink);
            return;
        }
        if (spec.kind == CommandKind.TEST_DETER) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, warnAckTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleTestDeterCommand(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.CAR_ACTION) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, actionAckTags(spec.reqId, "", false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleCarActionCommand(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.USB_LIST) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, usbListReplyTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleUsbListCommand(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.USB_PHOTO) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, usbPhotoReplyTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleUsbPhotoCommand(spec, sink);
            return;
        }
        if (isBluetoothOnlyCommand(spec.kind)) {
            if (sink == null) {
                BlackBox.note("USB video command ignored over ntfy (Bluetooth link required): " + spec.kind.wire);
                return;
            }
            if (spec.kind == CommandKind.USB_VIDEO_LIST) {
                handleUsbVideoListCommand(spec, sink);
            } else if (spec.kind == CommandKind.USB_VIDEO_FIND) {
                handleUsbVideoFindCommand(spec, sink);
            } else if (spec.kind == CommandKind.USB_VIDEO_THUMB) {
                handleUsbVideoThumbCommand(spec, sink);
            } else if (spec.kind == CommandKind.USB_VIDEO_CLIP) {
                handleUsbVideoClipCommand(spec, sink);
            } else if (spec.kind == CommandKind.USB_VIDEO_CHUNK) {
                handleUsbVideoChunkCommand(spec, sink);
            } else if (spec.kind == CommandKind.VOICE_AUDIO_FETCH) {
                handleVoiceAudioFetchCommand(spec, sink);
            } else if (spec.kind == CommandKind.VOICE_STATE) {
                handleVoiceStateCommand(spec, sink);
            }
            return;
        }
        if (spec.kind == CommandKind.SYNC_LOGS) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, logsSyncReplyTags(spec.reqId, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleSyncLogsCommand(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.PARK_PHOTO) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, "car,park_photo,error,req_" + spec.reqId,
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            handleParkPhotoCommand(spec, sink);
            return;
        }
        if (spec.kind == CommandKind.SUNSHADE) {
            if (!rateLimiter.rememberIfNew(spec.reqId)) {
                if (sink != null) {
                    sink.onReply(false, spec.reqId, sunshadeReplyTags(spec, false),
                            "Duplicate request", "Command already processed", 0L, null);
                }
                return;
            }
            Readings r = Telemetry.get().readings();
            Integer sentryCode = r != null
                    ? com.kooo.evcam.telemetry.Sentry.forDecisions(r.code(Signal.SENTRY_MODE))
                    : null;
            if (!canRunSunshadeCommand(Parked.is(), ScreenState.dark(), ScreenState.androidOff(),
                    isDrivingNow(), recordingInDark(app), sentryCode)) {
                sendSunshadeAck(spec, CarMoves.Result.UNAVAILABLE, "car parked/asleep", sink);
                return;
            }
            if (spec.sunshadeAuto && com.kooo.evcam.automation.AutoSunshade.isManualOverrideActive()) {
                BlackBox.note("自动遮阳帘：本行程已有手动操作，跳过自动远程指令 (" + spec.sunshadeAction + ")");
                sendSunshadeSkippedManualAck(spec, sink);
                return;
            }
            if (!spec.sunshadeAuto) {
                com.kooo.evcam.automation.AutoSunshade.clearManualOverride();
            }
            boolean open = "open".equals(spec.sunshadeAction);
            if (spec.sunshadeAuto) {
                Integer curStep = com.kooo.evcam.automation.AutoSunshade.readLiveSunshadeStepNow();
                com.kooo.evcam.automation.AutoSunshade.Action act = open
                        ? com.kooo.evcam.automation.AutoSunshade.Action.OPEN
                        : com.kooo.evcam.automation.AutoSunshade.Action.CLOSE;
                if (com.kooo.evcam.automation.AutoSunshade.isShadeAlreadyInTargetState(act, curStep)) {
                    com.kooo.evcam.automation.AutoSunshade.recordRemoteResult(app, open);
                    BlackBox.note("Auto-Sunshade: remote auto " + spec.sunshadeAction
                            + " already at target (step=" + curStep + "), synced state with 0 motor cycles");
                    sendSunshadeAck(spec, CarMoves.Result.DONE, "already at target", sink);
                    return;
                }
            }
            CarMoves.runRemote(app, "sunshade_" + spec.sunshadeAction, CarMoves.sunshade(open),
                    (res, detail) -> {
                        if (res == CarMoves.Result.DONE) {
                            com.kooo.evcam.automation.AutoSunshade.recordRemoteResult(app, open);
                        }
                        sendSunshadeAck(spec, res, detail, sink);
                    });
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        RateLimiter.Decision decision = rateLimiter.evaluateAndAcquire(spec.reqId, spec.quality, nowElapsed);
        if (decision == RateLimiter.Decision.DUPLICATE) {
            if (sink != null) {
                sink.onReply(false, spec.reqId, replyTags(spec, true),
                        "Duplicate request", "Command already processed", 0L, null);
            }
            return;
        }
        if (decision != RateLimiter.Decision.ALLOW) {
            BlackBox.note("远程抓拍：拒绝指令 " + spec.kind.wire + "（" + decision + "）");
            sendErrorReply(spec, reasonTextForRateLimit(decision), sink);
            return;
        }

        switch (spec.kind) {
            case SNAP:
                new LiveSnapJob(spec, sink).start();
                break;
            case ENHANCE: {
                File cached = captureCache.getIfFresh(nowElapsed);
                if (cached == null) {
                    sendErrorReply(spec, "Recent snapshot expired (15 min limit) — take a new snapshot", sink);
                } else {
                    dispatchEncodeAndSend(spec, cached, "Enhanced snapshot", sink);
                }
                break;
            }
            case EVENT: {
                File photoDir = StorageHelper.getPhotoDir(app);
                worker.execute(() -> {
                    File found = findEventPhotoOnUsb(photoDir, spec.eventTimeSec);
                    if (found == null) {
                        sendErrorReplySync(spec, "Original event photo not found on car USB", sink);
                    } else {
                        captureCache.record(found, SystemClock.elapsedRealtime());
                        encodeAndSendSync(spec, found, "Recovered USB event photo", sink);
                    }
                });
                break;
            }
        }
    }

    private static String reasonTextForRateLimit(RateLimiter.Decision d) {
        switch (d) {
            case COOLDOWN:
                return "Please wait 15 s between snapshots";
            case HIGH_QUALITY_CAP:
                return "High-quality limit reached (10/hour) — try Standard or Quick";
            case HOURLY_CAP:
            default:
                return "Hourly snapshot limit reached (40/hour)";
        }
    }

    /** Pure diagnostic message explaining why a live snapshot could not capture a surround frame. */
    static String diagnosePhotoUnavailable(boolean screenDark, boolean recordingInDark, boolean driving,
                                           boolean isRecording, boolean foregroundServiceRunning,
                                           boolean hasStorage) {
        if (!hasStorage) {
            return "No USB drive available on head unit";
        }
        if (screenDark && !recordingInDark && !driving) {
            return "Camera unavailable — Sentry was armed after sleep; open a door once to resume dark recording";
        }
        if (driving && !isRecording && !foregroundServiceRunning) {
            return "Camera unavailable in background while driving — enable Auto-start recording or open Zeekr Shortcut";
        }
        if (driving) {
            return "Surround camera busy (360° view or reverse cam active) — try again when clear";
        }
        return "Surround camera did not produce a photo";
    }

    private String currentPhotoUnavailableReason() {
        boolean recording = false;
        try {
            recording = CameraKeeper.get(app).isRecording();
        } catch (RuntimeException ignored) {
        }
        boolean fgs = false;
        try {
            fgs = com.kooo.evcam.CameraForegroundService.isRunning();
        } catch (RuntimeException ignored) {
        }
        return diagnosePhotoUnavailable(
                ScreenState.dark(),
                recordingInDark(app),
                isDrivingNow(),
                recording,
                fgs,
                true
        );
    }

    private final class LiveSnapJob implements MultiCameraManager.PhotoCallback {
        private final CommandSpec spec;
        private final ReplySink sink;
        private final Runnable timeout;
        private File surround;
        private boolean done;

        LiveSnapJob(CommandSpec spec, ReplySink sink) {
            this.spec = spec;
            this.sink = sink;
            this.timeout = () -> {
                if (!done) {
                    done = true;
                    sendErrorReply(this.spec, "Camera timed out waiting for surround frame", this.sink);
                }
            };
        }

        void start() {
            boolean taken;
            try {
                taken = CameraKeeper.get(app).takePhoto(this);
            } catch (RuntimeException e) {
                taken = false;
            }
            if (taken) {
                if (!done) {
                    main.postDelayed(timeout, PHOTO_WAIT_MS);
                }
            } else if (!done) {
                done = true;
                sendErrorReply(spec, currentPhotoUnavailableReason(), sink);
            }
        }

        @Override
        public void onPhotoFiles(Map<String, File> files) {
            surround = files.get(CameraSlots.KEY_SURROUND);
        }

        @Override
        public void onPhotoResult(int saved, int pressed, int expected) {
            finish();
        }

        @Override
        public void onNoStorage() {
            if (done) return;
            done = true;
            main.removeCallbacks(timeout);
            sendErrorReply(spec, diagnosePhotoUnavailable(false, false, false, false, false, false), sink);
        }

        private void finish() {
            if (done) return;
            done = true;
            main.removeCallbacks(timeout);
            if (surround == null || !surround.exists()) {
                sendErrorReply(spec, currentPhotoUnavailableReason(), sink);
                return;
            }
            captureCache.record(surround, SystemClock.elapsedRealtime());
            dispatchEncodeAndSend(spec, surround, "Live snapshot", sink);
        }
    }

    private void dispatchEncodeAndSend(CommandSpec spec, File file, String titlePrefix, ReplySink sink) {
        worker.execute(() -> encodeAndSendSync(spec, file, titlePrefix, sink));
    }

    static final int WEAK_SIGNAL_RETRY_MAX_BYTES = 55 * 1024;

    static boolean shouldRetryWeakSignalSnapshot(AlertChannel.Result res, int sentBytes) {
        return res != null
                && !res.ok
                && res.kind == AlertChannel.Kind.TIMEOUT
                && sentBytes > WEAK_SIGNAL_RETRY_MAX_BYTES;
    }

    private void encodeAndSendSync(CommandSpec spec, File file, String titlePrefix, ReplySink sink) {
        AppConfig cfg = new AppConfig(app);
        byte[] jpeg = encodeSnapshot(
                file,
                spec.view,
                spec.quality,
                cfg.isFisheyeCorrection(),
                cfg.getFisheyeFov(),
                cfg.getFisheyeProjection(),
                cfg.isTimestampWatermarkEnabled()
        );
        if (jpeg == null) {
            sendErrorReplySync(spec, "Could not encode snapshot within budget", sink);
            return;
        }
        String title = titlePrefix + " · " + spec.view.wire.toUpperCase(Locale.ROOT);
        String caption = SentryAlerts.shotAt(file) + " · " + PictureBudget.size(jpeg.length)
                + " [" + spec.quality.wire + "]";
        if (sink != null) {
            sink.onReply(true, spec.reqId, replyTags(spec, false), title, caption, 0L, jpeg);
            BlackBox.note("Remote snapshot: " + spec.kind.wire + " (" + spec.view.wire + "/" + spec.quality.wire
                    + ") -> BT sent " + PictureBudget.size(jpeg.length));
            return;
        }
        AlertChannel channel = AlertStore.of(app).channel();
        String fileName = "snap_" + spec.view.wire + "_" + (System.currentTimeMillis() / 1000L) + ".jpg";
        AlertChannel.Result res = channel.sendPhoto(
                title,
                caption,
                jpeg,
                replyTags(spec, false),
                fileName,
                NtfyRequest.PRIORITY_DEFAULT
        );
        int sentBytes = jpeg.length;
        if (shouldRetryWeakSignalSnapshot(res, sentBytes)) {
            BlackBox.note("Remote snapshot: " + spec.kind.wire + " upload timed out ("
                    + PictureBudget.size(sentBytes) + "), retrying compact <=55 KB");
            byte[] compact = encodeSnapshotWithBudget(
                    file,
                    spec.view,
                    WEAK_SIGNAL_RETRY_MAX_BYTES,
                    960,
                    60,
                    cfg.isFisheyeCorrection(),
                    cfg.getFisheyeFov(),
                    cfg.getFisheyeProjection(),
                    cfg.isTimestampWatermarkEnabled()
            );
            if (compact != null && compact.length > 0) {
                String compactCaption = SentryAlerts.shotAt(file) + " · " + PictureBudget.size(compact.length)
                        + " [compact]";
                res = channel.sendPhoto(
                        title,
                        compactCaption,
                        compact,
                        replyTags(spec, false),
                        fileName,
                        NtfyRequest.PRIORITY_DEFAULT
                );
                sentBytes = compact.length;
            }
        }
        BlackBox.note("Remote snapshot: " + spec.kind.wire + " (" + spec.view.wire + "/" + spec.quality.wire + ") -> "
                + (res.ok ? "sent " + PictureBudget.size(sentBytes) : "failed " + res.kind));
        if (!res.ok) {
            String reason = res.kind == AlertChannel.Kind.TIMEOUT
                    ? "Snapshot upload timed out on weak cellular signal (" + PictureBudget.size(sentBytes) + ")"
                    : "Snapshot upload failed on car (" + res.kind + ")";
            sendErrorReplySync(spec, reason, null);
        }
    }

    private void sendErrorReply(CommandSpec spec, String message, ReplySink sink) {
        worker.execute(() -> sendErrorReplySync(spec, message, sink));
    }

    private void sendErrorReplySync(CommandSpec spec, String message, ReplySink sink) {
        if (sink != null) {
            sink.onReply(false, spec.reqId, replyTags(spec, true), "Snapshot unavailable", message, 0L, null);
            return;
        }
        AlertChannel channel = AlertStore.of(app).channel();
        channel.sendText("Snapshot unavailable", message, replyTags(spec, true), NtfyRequest.PRIORITY_DEFAULT);
    }

    private void sendSunshadeAck(CommandSpec spec, CarMoves.Result res, String detail, ReplySink sink) {
        boolean ok = res == CarMoves.Result.DONE;
        String title = "Sunshade " + spec.sunshadeAction + (ok ? " OK" : " failed");
        String body = res + (detail == null || detail.isEmpty() ? "" : " · " + detail);
        if (sink != null) {
            sink.onReply(ok, spec.reqId, sunshadeReplyTags(spec, ok), title, body, 0L, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText(title, body, sunshadeReplyTags(spec, ok), NtfyRequest.PRIORITY_LOW);
        });
    }

    private void sendSunshadeSkippedManualAck(CommandSpec spec, ReplySink sink) {
        String tags = sunshadeReplyTags(spec, true) + ",skipped_manual";
        String title = "Sunshade skipped (manual override)";
        String body = "Manual override active for this drive";
        if (sink != null) {
            sink.onReply(true, spec.reqId, tags, title, body, 0L, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText(title, body, tags, NtfyRequest.PRIORITY_LOW);
        });
    }

    private void sendCfgAck(String reqId, long cfgVersion, boolean ok, String detail, ReplySink sink) {
        String body = detail == null ? "ok" : detail;
        if (sink != null) {
            sink.onReply(ok, reqId, cfgAckTags(reqId, cfgVersion, ok), "Car config synced", body, cfgVersion, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText("Car config synced", body, cfgAckTags(reqId, cfgVersion, ok), NtfyRequest.PRIORITY_LOW);
        });
    }

    private String buildCurrentLiveStatusJson(CarConfigStore cfgStore) {
        Readings readings = Telemetry.get().readings();
        CarAccess access = Telemetry.get().carAccess();
        Integer shadeStep = null;
        Integer lockRaw = null;
        if (access != null) {
            int allZone = CarNames.zone(CarNames.ALL);
            int shadeZone = CarNames.sunroofShadeWindow();
            shadeStep = access.read(Signal.SUNROOF_SHADE.id, shadeZone);
            if (shadeStep == null) {
                shadeStep = access.read(Signal.SUNROOF_SHADE.id, allZone);
            }
            if (shadeStep == null) {
                shadeStep = access.read(Signal.SUNROOF_SHADE.id);
            }
            Integer lockId = CarNames.function("IVehicle", "SETTING_FUNC_CENTRAL_LOCK");
            if (lockId == null) {
                lockId = CarNames.function("ISafety", "SETTING_FUNC_CENTRAL_LOCK");
            }
            if (lockId != null) {
                lockRaw = access.read(lockId, allZone);
                if (lockRaw == null) {
                    lockRaw = access.read(lockId);
                }
            }
        }
        if (shadeStep == null && readings != null) {
            shadeStep = readings.code(Signal.SUNROOF_SHADE);
        }
        long nowSec = System.currentTimeMillis() / 1000L;
        ExtraTelemetry extra = collectExtraTelemetry(access);
        return buildLiveStatusJson(
                readings,
                access,
                shadeStep,
                lockRaw,
                cfgStore.valetActive(nowSec),
                cfgStore.cfgVersion(),
                nowSec,
                extra
        );
    }

    private void sendLiveStatusReply(String reqId, ReplySink sink) {
        worker.execute(() -> {
            CarConfigStore cfgStore = CarConfigStore.of(app);
            String json = buildCurrentLiveStatusJson(cfgStore);
            if (sink != null) {
                sink.onReply(true, reqId, statusReplyTags(reqId), "Live car status", json, cfgStore.cfgVersion(), null);
                return;
            }
            ntfyWorker.execute(() -> {
                AlertChannel channel = AlertStore.of(app).channel();
                channel.sendText("Live car status", json, statusReplyTags(reqId), NtfyRequest.PRIORITY_LOW);
            });
        });
    }

    private void sendDiagStateReply(String reqId, ReplySink sink) {
        diagWorker.execute(() -> {
            String json = buildDiagStateJson(app);
            if (sink != null) {
                sink.onReply(true, reqId, diagStateTags(reqId, true), "Car diag state", json, 0L, null);
                return;
            }
            ntfyWorker.execute(() -> {
                AlertChannel channel = AlertStore.of(app).channel();
                channel.sendText("Car diag state", json, diagStateTags(reqId, true), NtfyRequest.PRIORITY_MIN);
            });
        });
    }

    /**
     * Compact (~2 KB) PII-free internal state probe for fast debugging over BT or ntfy:
     * camera/dark-recording state, Super Mirror position/dock, ScreenState, Sentry mode, and recent BlackBox tail.
     */
    static String buildDiagStateJson(Context ctx) {
        JsonObject root = new JsonObject();
        root.addProperty("ts", System.currentTimeMillis() / 1000L);
        root.addProperty("uptime_ms", SystemClock.elapsedRealtime());
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            root.addProperty("app_version", pi != null && pi.versionName != null ? pi.versionName : "?");
        } catch (Throwable ignored) {
        }

        JsonObject screen = new JsonObject();
        try {
            screen.addProperty("dark", com.kooo.evcam.screen.ScreenState.dark());
            screen.addProperty("android_off", com.kooo.evcam.screen.ScreenState.androidOff());
            screen.addProperty("known", com.kooo.evcam.screen.ScreenState.known());
            screen.addProperty("parked", com.kooo.evcam.screen.Parked.is());
            screen.addProperty("head_unit_slept", com.kooo.evcam.screen.Parked.headUnitSlept());
            screen.addProperty("overlays_owed", com.kooo.evcam.screen.Parked.overlaysOwed());
        } catch (Throwable ignored) {
        }
        root.add("screen", screen);

        JsonObject camera = new JsonObject();
        try {
            CameraKeeper keeper = CameraKeeper.get(ctx);
            camera.addProperty("recording", keeper.isRecording());
            camera.addProperty("dark_state", keeper.describeDarkRecordingState());
        } catch (Throwable t) {
            camera.addProperty("error", String.valueOf(t.getMessage()));
        }
        root.add("camera", camera);

        JsonObject mirror = new JsonObject();
        try {
            AppConfig cfg = new AppConfig(ctx);
            mirror.addProperty("enabled", cfg.isRearViewEnabled());
            mirror.addProperty("running", com.kooo.evcam.zeekr.RearViewMirrorService.isRunning());
            mirror.addProperty("has_saved_pos", cfg.hasRearViewPosition());
            mirror.addProperty("saved_x", cfg.getRearViewX());
            mirror.addProperty("saved_y", cfg.getRearViewY());
            mirror.addProperty("describe", com.kooo.evcam.zeekr.RearViewMirrorService.describeForStall());
        } catch (Throwable t) {
            mirror.addProperty("error", String.valueOf(t.getMessage()));
        }
        root.add("mirror", mirror);

        JsonObject sentry = new JsonObject();
        try {
            Readings r = Telemetry.get().readings();
            Integer raw = r != null ? r.code(Signal.SENTRY_MODE) : null;
            if (raw != null) {
                sentry.addProperty("mode_raw", raw);
            }
            sentry.addProperty("mode_token", com.kooo.evcam.telemetry.Sentry.token(raw));
            sentry.addProperty("alerts_ready", AlertStore.of(ctx).ready());
        } catch (Throwable ignored) {
        }
        root.add("sentry", sentry);

        try {
            root.addProperty("bt_bridge", CarBtBridgeServer.status());
            root.addProperty("bt_event_bridge", CarBtBridgeServer.eventStatus());
        } catch (Throwable ignored) {
        }

        try {
            CarAccess access = Telemetry.get().carAccess();
            Integer winPosId = CarNames.function("IBcm", "BCM_FUNC_WINDOW_POS");
            if (access != null && winPosId != null) {
                JsonObject wp = new JsonObject();
                Float fl = access.readFloat(winPosId, CarNames.window(CarNames.WINDOW_ROW_1_LEFT));
                Float fr = access.readFloat(winPosId, CarNames.window(CarNames.WINDOW_ROW_1_RIGHT));
                Float rl = access.readFloat(winPosId, CarNames.window(CarNames.WINDOW_ROW_2_LEFT));
                Float rr = access.readFloat(winPosId, CarNames.window(CarNames.WINDOW_ROW_2_RIGHT));
                if (fl != null && !Float.isNaN(fl) && !Float.isInfinite(fl)) wp.addProperty("fl", fl);
                if (fr != null && !Float.isNaN(fr) && !Float.isInfinite(fr)) wp.addProperty("fr", fr);
                if (rl != null && !Float.isNaN(rl) && !Float.isInfinite(rl)) wp.addProperty("rl", rl);
                if (rr != null && !Float.isNaN(rr) && !Float.isInfinite(rr)) wp.addProperty("rr", rr);
                if (wp.size() > 0) {
                    root.add("windows_pos", wp);
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            AppConfig radxaCfg = new AppConfig(ctx);
            JsonObject radxa = new JsonObject();
            radxa.addProperty("enabled", radxaCfg.isRadxaHudEnabled());
            radxa.addProperty("codec", radxaCfg.getRadxaHudCodec());
            radxa.addProperty("bitrate_kbps", radxaCfg.getRadxaHudBitrateKbps());
            radxa.addProperty("bt_yield_active", com.kooo.evcam.hudnav.RadxaHudClient.isBtYieldActive());
            radxa.addProperty("status", com.kooo.evcam.hudnav.RadxaHudClient.getStatusSummary());
            radxa.addProperty("host", com.kooo.evcam.hudnav.RadxaHudClient.getConnectedHost());
            radxa.addProperty("scan", com.kooo.evcam.hudnav.RadxaHudClient.getScanDebug());
            root.add("radxa_hud", radxa);
        } catch (Throwable ignored) {
        }

        try {
            File usbRoot = UsbVideoExporter.resolveUsbRootFromVideoDir(StorageHelper.getVideoDir(ctx));
            root.add("usb_sentry_scan", UsbVideoExporter.scanUsbTreeSummary(usbRoot));
        } catch (Throwable ignored) {
        }

        try {
            String bb = BlackBox.export(ctx, 1600);
            if (bb != null && !bb.isEmpty()) {
                root.addProperty("blackbox_tail", com.kooo.evcam.zeekr.DiagEnglishTranslator.translate(bb));
            }
        } catch (Throwable ignored) {
        }
        return root.toString();
    }

    private void sendDiagJsonReply(CommandSpec spec, ReplySink sink) {
        final Context ctx = app;
        if (sink == null) {
            // Diagnostics JSON is transferred over local Bluetooth RFCOMM (not uploaded to public ntfy).
            return;
        }
        final String reqId = spec.reqId;
        final boolean wantGzip = spec.rawPayload != null
                && spec.rawPayload.has("gzip")
                && spec.rawPayload.get("gzip").isJsonPrimitive()
                && spec.rawPayload.get("gzip").getAsBoolean();
        final boolean reuseRequested = spec.rawPayload != null
                && spec.rawPayload.has("reuseStaged")
                && spec.rawPayload.get("reuseStaged").isJsonPrimitive()
                && spec.rawPayload.get("reuseStaged").getAsBoolean();
        int reqOffset = -1;
        int reqChunkBytes = 0;
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("offset") && spec.rawPayload.get("offset").isJsonPrimitive()) {
                    reqOffset = spec.rawPayload.get("offset").getAsInt();
                }
                if (spec.rawPayload.has("chunkBytes") && spec.rawPayload.get("chunkBytes").isJsonPrimitive()) {
                    reqChunkBytes = spec.rawPayload.get("chunkBytes").getAsInt();
                }
            } catch (RuntimeException ignored) {
            }
        }
        final int offset = reqOffset;
        final int chunkBytes = reqChunkBytes > 0 ? Math.max(2048, Math.min(64 * 1024, reqChunkBytes)) : 0;

        diagWorker.execute(() -> {
            try {
                long nowElapsed = SystemClock.elapsedRealtime();
                StagedDiagSnapshot snap = stagedDiag;
                StagedDiagSnapshot active = null;
                if (snap != null) {
                    long ageMs = snap.stagedAtElapsedMs > 0L ? (nowElapsed - snap.stagedAtElapsedMs) : -1L;
                    if (shouldReuseStagedDiag(
                            snap.rawBytes != null && snap.rawBytes.length > 0,
                            ageMs, offset, snap.manual, reuseRequested)) {
                        active = snap;
                        if (offset <= 0 && snap.manual) {
                            StagedDiagSnapshot consumed = snap.withoutManualFlag();
                            if (stagedDiag == snap) {
                                stagedDiag = consumed;
                            }
                            active = consumed;
                        }
                    }
                }
                if (active == null) {
                    String textReport = com.kooo.evcam.zeekr.DiagnosticsCollector.collect(ctx);
                    String json = com.kooo.evcam.zeekr.DiagnosticsJson.build(ctx, textReport);
                    byte[] rawBytes = json.getBytes(StandardCharsets.UTF_8);
                    String fileName = "zeekr_diagnostics_"
                            + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                            + ".json";
                    active = new StagedDiagSnapshot(fileName, rawBytes, null, SystemClock.elapsedRealtime(), false);
                    stagedDiag = active;
                    scheduleStagedDiagEviction();
                }
                String fileName = (active.fileName == null || active.fileName.isEmpty())
                        ? ("zeekr_diagnostics_"
                                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                                + ".json")
                        : active.fileName;
                byte[] rawBytes = active.rawBytes;
                byte[] fullWireBytes = rawBytes;
                boolean gzipped = false;
                if (wantGzip && rawBytes.length > 1024) {
                    byte[] gz = active.gzipBytes;
                    if (gz == null || gz.length == 0) {
                        gz = CarBtBridgeServer.gzipBytes(rawBytes);
                        if (stagedDiag == active) {
                            stagedDiag = active.withGzip(gz);
                        }
                    }
                    if (gz.length > 0 && gz.length < rawBytes.length) {
                        fullWireBytes = gz;
                        gzipped = true;
                    }
                }
                if (fullWireBytes.length > CarBtBridgeServer.MAX_RESP_BIN_BYTES) {
                    sink.onReply(false, reqId, diagJsonTags(reqId, false),
                            "Diagnostics too large",
                            "Diagnostics JSON exceeded 4 MB BT transfer cap (" + (fullWireBytes.length / 1024) + " KB)",
                            0L, null);
                    return;
                }

                if (chunkBytes > 0 && offset >= 0) {
                    if (offset > fullWireBytes.length) {
                        sink.onReply(false, reqId, diagJsonTags(reqId, false),
                                "Invalid offset", "Chunk offset past end of diagnostics payload", 0L, null);
                        return;
                    }
                    int sliceLen = Math.min(chunkBytes, fullWireBytes.length - offset);
                    byte[] slice = new byte[sliceLen];
                    if (sliceLen > 0) {
                        System.arraycopy(fullWireBytes, offset, slice, 0, sliceLen);
                    }
                    JsonObject meta = new JsonObject();
                    meta.addProperty("fileName", fileName);
                    meta.addProperty("totalBytes", fullWireBytes.length);
                    meta.addProperty("rawBytes", rawBytes.length);
                    meta.addProperty("offset", offset);
                    meta.addProperty("chunkLen", sliceLen);
                    meta.addProperty("gzip", gzipped);
                    String tags = diagJsonTags(reqId, true) + (gzipped ? ",gzip" : "") + ",chunk";
                    sink.onReply(true, reqId, tags, fileName, meta.toString(), 0L, slice);
                    if (offset + sliceLen >= fullWireBytes.length) {
                        String rawSizeText = PictureBudget.size(rawBytes.length);
                        String wireSizeText = PictureBudget.size(fullWireBytes.length);
                        BlackBox.note("BT bridge: sent chunked diagnostics JSON " + fileName + " ("
                                + (gzipped ? wireSizeText + " gzip from " + rawSizeText : rawSizeText) + ")");
                    }
                    return;
                }

                String rawSizeText = PictureBudget.size(rawBytes.length);
                String wireSizeText = PictureBudget.size(fullWireBytes.length);
                String tags = diagJsonTags(reqId, true) + (gzipped ? ",gzip" : "");
                String msg = gzipped
                        ? "Car diagnostics JSON (" + wireSizeText + " gzip / " + rawSizeText + ")"
                        : "Car diagnostics JSON (" + rawSizeText + ")";
                sink.onReply(true, reqId, tags, fileName, msg, 0L, fullWireBytes);
                BlackBox.note("BT bridge: sent diagnostics JSON " + fileName + " ("
                        + (gzipped ? wireSizeText + " gzip from " + rawSizeText : rawSizeText) + ")");
            } catch (Throwable t) {
                AppLog.w(TAG, "sendDiagJsonReply failed: " + t);
                sink.onReply(false, reqId, diagJsonTags(reqId, false),
                        "Diagnostics failed", String.valueOf(t.getMessage()), 0L, null);
            }
        });
    }

    private ExtraTelemetry collectExtraTelemetry(CarAccess access) {
        ExtraTelemetry extra = new ExtraTelemetry();
        if (access != null) {
            Integer winPosId = CarNames.function("IBcm", "BCM_FUNC_WINDOW_POS");
            if (winPosId != null) {
                extra.winFL = readWindowPct(access, winPosId, CarNames.window(CarNames.WINDOW_ROW_1_LEFT));
                extra.winFR = readWindowPct(access, winPosId, CarNames.window(CarNames.WINDOW_ROW_1_RIGHT));
                extra.winRL = readWindowPct(access, winPosId, CarNames.window(CarNames.WINDOW_ROW_2_LEFT));
                extra.winRR = readWindowPct(access, winPosId, CarNames.window(CarNames.WINDOW_ROW_2_RIGHT));
            }
            Integer hvacPwrId = CarNames.function("IHvac", "HVAC_FUNC_POWER");
            if (hvacPwrId != null) {
                Integer raw = access.read(hvacPwrId, CarNames.zone(CarNames.ROW_1));
                if (raw == null) raw = access.read(hvacPwrId, CarNames.zone(CarNames.ALL));
                if (raw == null) raw = access.read(hvacPwrId);
                if (raw != null) extra.hvacOn = (raw == 1);
            }
            Integer hvacTempId = CarNames.function("IHvac", "HVAC_FUNC_TEMP");
            if (hvacTempId != null) {
                extra.hvacDrvC = access.readFloat(hvacTempId, CarNames.zone(CarNames.DRIVER));
                extra.hvacPasC = access.readFloat(hvacTempId, CarNames.zone(CarNames.PASSENGER));
            }
            Integer mirrorId = CarNames.function("IBcm", "BCM_FUNC_FOLD_REAR_MIRROR");
            if (mirrorId != null) {
                Integer mRaw = access.read(mirrorId, CarNames.zone(CarNames.ALL));
                if (mRaw == null) mRaw = access.read(mirrorId);
                if (mRaw != null && (mRaw == 0 || mRaw == 1)) {
                    extra.mirrorFold = mRaw;
                }
            }
            Integer circId = CarNames.function("IHvac", "HVAC_FUNC_CIRCULATION");
            if (circId != null) {
                Integer cRaw = access.read(circId, CarNames.zone(CarNames.ALL));
                if (cRaw == null) cRaw = access.read(circId);
                if (cRaw != null) {
                    int offset = cRaw - circId;
                    if (offset >= CarMoves.CIRCULATION_INNER && offset <= CarMoves.CIRCULATION_AUTO) {
                        extra.circ = offset;
                    }
                }
            }
        }
        extra.screenOn = !ScreenState.dark();
        try {
            extra.recording = CameraKeeper.get(app).isRecording();
        } catch (RuntimeException ignored) {
            // ignore
        }
        try {
            File dir = StorageHelper.getPhotoDir(app);
            if (dir != null && dir.exists()) {
                long total = dir.getTotalSpace();
                long usable = dir.getUsableSpace();
                if (total > 0L) {
                    extra.usbTotalGb = total / (1024.0 * 1024.0 * 1024.0);
                    extra.usbFreeGb = usable / (1024.0 * 1024.0 * 1024.0);
                }
            }
        } catch (RuntimeException ignored) {
            // ignore
        }
        com.kooo.evcam.telemetry.VehicleState st = Telemetry.get().latest();
        if (st != null && st.latitude != null && st.longitude != null
                && com.kooo.evcam.automation.SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
            extra.lat = st.latitude;
            extra.lon = st.longitude;
        } else {
            com.kooo.evcam.automation.AutoSunshadeStore sunStore =
                    com.kooo.evcam.automation.AutoSunshadeStore.of(app);
            if (sunStore.hasCoords()) {
                extra.lat = sunStore.lat();
                extra.lon = sunStore.lon();
            }
        }
        try {
            extra.appVer = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
            // ignore
        }
        extra.btBridge = CarBtBridgeServer.status();
        extra.rainOpenedToday = com.kooo.evcam.automation.AutoSunshade.isRainOpenedToday(app);
        return extra;
    }

    private static Integer readWindowPct(CarAccess access, int posId, int zone) {
        if (zone == 0) return null;
        Float f = access.readFloat(posId, zone);
        if (f != null && !Float.isNaN(f) && !Float.isInfinite(f)) {
            int p = Math.round(f);
            if (p >= 0 && p <= 100) return p;
        }
        Integer i = access.read(posId, zone);
        if (i != null && i >= 0 && i <= 100) return i;
        return null;
    }

    private void sendSecureAck(String reqId, CarMoves.Result res, String detail, ReplySink sink) {
        boolean ok = res == CarMoves.Result.DONE;
        String title = ok ? "Car closed & locked" : "Close & secure incomplete";
        String body = detail == null || detail.trim().isEmpty()
                ? String.valueOf(res)
                : res + ": " + detail.trim();
        if (sink != null) {
            sink.onReply(ok, reqId, secureAckTags(reqId, ok), title, body, 0L, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText(title, body, secureAckTags(reqId, ok), NtfyRequest.PRIORITY_DEFAULT);
        });
    }

    private void sendFindAck(String reqId, CarMoves.Result res, String detail, ReplySink sink) {
        boolean ok = res == CarMoves.Result.DONE;
        String title = ok ? "Lights flashed" : "Light flash unavailable";
        String body = detail == null || detail.trim().isEmpty()
                ? String.valueOf(res)
                : res + ": " + detail.trim();
        if (sink != null) {
            sink.onReply(ok, reqId, findAckTags(reqId, ok), title, body, 0L, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText(title, body, findAckTags(reqId, ok), NtfyRequest.PRIORITY_LOW);
        });
    }

    private void handleWarnCommand(CommandSpec spec, ReplySink sink) {
        CarConfigStore cfg = CarConfigStore.of(app);
        String preset = "";
        String lang = cfg.voiceLang();
        boolean chime = true;
        boolean lights = false;
        String targetWire = "exterior";
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("preset")) preset = spec.rawPayload.get("preset").getAsString();
                if (spec.rawPayload.has("lang")) lang = spec.rawPayload.get("lang").getAsString();
                if (spec.rawPayload.has("chime")) chime = spec.rawPayload.get("chime").getAsBoolean();
                if (spec.rawPayload.has("lights")) lights = spec.rawPayload.get("lights").getAsBoolean();
                if (spec.rawPayload.has("target")) targetWire = spec.rawPayload.get("target").getAsString();
            } catch (RuntimeException ignored) {
            }
        }
        com.kooo.evcam.sound.CarVoicePlayer.Clip clip =
                com.kooo.evcam.sound.CarVoicePlayer.Clip.fromPresetWire(preset);
        if (clip == null) {
            clip = com.kooo.evcam.sound.CarVoicePlayer.Clip.SENTRY_RECORDING;
        }
        com.kooo.evcam.sound.CarVoicePlayer.Target target =
                com.kooo.evcam.sound.CarVoicePlayer.Target.fromWire(targetWire);
        BlackBox.note("远程喊话：preset=" + clip + " lang=" + lang + " chime=" + chime + " lights=" + lights);
        if (lights) {
            CarMoves.runRemote(app, "warn_lights", CarMoves.sentryLightDeterrence(), (r, d) -> {});
        }
        com.kooo.evcam.sound.CarVoicePlayer.playPreset(app, target, lang, chime, clip,
                (ok, detail) -> sendWarnAck(spec.reqId, ok, detail, sink));
    }

    private void handleWarnAudioCommand(CommandSpec spec, byte[] directBinary, ReplySink sink) {
        boolean chime = true;
        boolean lights = false;
        String targetWire = "exterior";
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("chime")) chime = spec.rawPayload.get("chime").getAsBoolean();
                if (spec.rawPayload.has("lights")) lights = spec.rawPayload.get("lights").getAsBoolean();
                if (spec.rawPayload.has("target")) targetWire = spec.rawPayload.get("target").getAsString();
            } catch (RuntimeException ignored) {
            }
        }
        final boolean finalChime = chime;
        final boolean finalLights = lights;
        final com.kooo.evcam.sound.CarVoicePlayer.Target target =
                com.kooo.evcam.sound.CarVoicePlayer.Target.fromWire(targetWire);
        ExecutorService exec = (directBinary != null && directBinary.length >= 44) ? worker : ntfyWorker;
        exec.execute(() -> {
            byte[] wav = (directBinary != null && directBinary.length >= 44)
                    ? directBinary
                    : downloadBoundedAudioWav(spec.attachmentUrl, 512 * 1024);
            if (wav == null || wav.length < 44) {
                sendWarnAck(spec.reqId, false, "Could not download valid WAV audio", sink);
                return;
            }
            if (finalLights) {
                main.post(() -> CarMoves.runRemote(app, "warn_audio_lights",
                        CarMoves.sentryLightDeterrence(), (r, d) -> {}));
            }
            com.kooo.evcam.sound.CarVoicePlayer.playCustomWav(app, target, finalChime, wav,
                    (ok, detail) -> sendWarnAck(spec.reqId, ok, detail, sink));
        });
    }

    private void handleSaveDeterAudioCommand(CommandSpec spec, byte[] directBinary, ReplySink sink) {
        String rawSlot = "";
        String label = "";
        boolean clear = false;
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("slot")) rawSlot = spec.rawPayload.get("slot").getAsString();
                if (spec.rawPayload.has("label")) label = spec.rawPayload.get("label").getAsString();
                if (spec.rawPayload.has("clear")) clear = spec.rawPayload.get("clear").getAsBoolean();
            } catch (RuntimeException ignored) {
            }
        }
        final String slot = com.kooo.evcam.sound.DeterAudioStore.sanitizeSlot(rawSlot);
        final String finalLabel = label;
        final boolean finalClear = clear;
        if (slot.isEmpty()) {
            sendWarnAck(spec.reqId, false, "Invalid deterrence audio slot", sink);
            return;
        }
        ExecutorService exec = (finalClear || (directBinary != null && directBinary.length >= 44)) ? worker : ntfyWorker;
        exec.execute(() -> {
            if (finalClear) {
                com.kooo.evcam.sound.DeterAudioStore.deleteSlot(app, slot);
                CarConfigStore.of(app).setCustomAudioLabel(slot, "");
                BlackBox.note("哨兵威慑：已清除自定义音频槽位 " + slot);
                sendWarnAck(spec.reqId, true, "Cleared custom audio (" + slot + ")", sink);
                return;
            }
            byte[] wav = (directBinary != null && directBinary.length >= 44)
                    ? directBinary
                    : downloadBoundedAudioWav(spec.attachmentUrl, com.kooo.evcam.sound.DeterAudioStore.MAX_SLOT_BYTES);
            if (wav == null || wav.length < 44) {
                sendWarnAck(spec.reqId, false, "Could not download valid WAV audio", sink);
                return;
            }
            boolean saved = com.kooo.evcam.sound.DeterAudioStore.saveSlot(app, slot, wav);
            if (!saved) {
                sendWarnAck(spec.reqId, false, "Invalid or unsupported PCM WAV file", sink);
                return;
            }
            CarConfigStore.of(app).setCustomAudioLabel(slot, finalLabel);
            BlackBox.note("哨兵威慑：已保存自定义音频 " + slot + " (" + (wav.length / 1024) + " KB)");
            sendWarnAck(spec.reqId, true, "Saved " + slot + " (" + (wav.length / 1024) + " KB)", sink);
        });
    }

    private void handleTestDeterCommand(CommandSpec spec, ReplySink sink) {
        CarConfigStore cfg = CarConfigStore.of(app);
        String tierWire = "tier4";
        String lang = cfg.voiceLang();
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("tier")) tierWire = spec.rawPayload.get("tier").getAsString();
                if (spec.rawPayload.has("lang")) lang = spec.rawPayload.get("lang").getAsString();
            } catch (RuntimeException ignored) {
            }
        }
        String slot = "tier3".equalsIgnoreCase(tierWire)
                ? com.kooo.evcam.sound.DeterAudioStore.SLOT_TIER3
                : com.kooo.evcam.sound.DeterAudioStore.SLOT_TIER4;
        CarConfigStore.DeterProfile base = com.kooo.evcam.sound.DeterAudioStore.SLOT_TIER3.equals(slot)
                ? cfg.tier3DeterProfile()
                : cfg.tier4DeterProfile();
        String sound = base.sound;
        String voice = base.voice;
        boolean hazard = base.hazard;
        boolean rearFog = base.rearFog;
        boolean highBeam = base.highBeam;
        boolean positionLights = base.positionLights;
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("sound")) sound = spec.rawPayload.get("sound").getAsString();
                if (spec.rawPayload.has("voice")) voice = spec.rawPayload.get("voice").getAsString();
                if (spec.rawPayload.has("hazard")) hazard = spec.rawPayload.get("hazard").getAsBoolean();
                if (spec.rawPayload.has("rearFog")) rearFog = spec.rawPayload.get("rearFog").getAsBoolean();
                if (spec.rawPayload.has("highBeam")) highBeam = spec.rawPayload.get("highBeam").getAsBoolean();
                if (spec.rawPayload.has("positionLights")) positionLights = spec.rawPayload.get("positionLights").getAsBoolean();
            } catch (RuntimeException ignored) {
            }
        }
        CarConfigStore.DeterProfile profile = new CarConfigStore.DeterProfile(
                true, sound, voice, hazard, rearFog, highBeam, positionLights);
        BlackBox.note("哨兵威慑：远程测试 " + slot + " sound=" + profile.sound + " voice=" + profile.voice
                + " lights=[pos=" + profile.positionLights + ",hzrd=" + profile.hazard
                + ",fog=" + profile.rearFog + ",hb=" + profile.highBeam + "]");
        int pulses = com.kooo.evcam.sound.DeterAudioStore.SLOT_TIER4.equals(slot) ? 4 : 3;
        SentryDeterrence.executeProfile(app, slot, profile, lang, pulses,
                (ok, detail) -> sendWarnAck(spec.reqId, ok, detail, sink));
    }

    private static byte[] downloadBoundedAudioWav(String urlStr, int maxBytes) {
        if (urlStr == null || !urlStr.toLowerCase(Locale.ROOT).startsWith("https://")) {
            return null;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) {
                return null;
            }
            try (java.io.InputStream in = conn.getInputStream();
                 java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[8 * 1024];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > maxBytes) {
                        return null;
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private void sendWarnAck(String reqId, boolean ok, String detail, ReplySink sink) {
        String title = ok ? "Exterior warning played" : "Warning playback failed";
        String body = detail == null ? "" : detail;
        if (sink != null) {
            sink.onReply(ok, reqId, warnAckTags(reqId, ok), title, body, 0L, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText(title, body, warnAckTags(reqId, ok), NtfyRequest.PRIORITY_LOW);
        });
    }

    private void handleCarActionCommand(CommandSpec spec, ReplySink sink) {
        String action = "";
        if (spec.rawPayload != null && spec.rawPayload.has("action")
                && spec.rawPayload.get("action").isJsonPrimitive()) {
            action = spec.rawPayload.get("action").getAsString().trim().toLowerCase(Locale.ROOT);
        }
        if (!CarMoves.isKnownQuickAction(action)) {
            sendActionAck(spec.reqId, action, CarMoves.Result.UNAVAILABLE, "unknown action", sink);
            return;
        }
        final String act = action;
        BlackBox.note("远程车控：执行 car_action=" + act + (sink != null ? " (BT)" : ""));
        CarMoves.runQuickAction(app, act,
                (res, detail) -> sendActionAck(spec.reqId, act, res, detail, sink));
    }

    private void sendActionAck(String reqId, String action, CarMoves.Result res, String detail, ReplySink sink) {
        boolean ok = res == CarMoves.Result.DONE;
        String title = ok ? ("Car action done: " + action) : ("Car action failed: " + action);
        String body = detail == null || detail.trim().isEmpty()
                ? String.valueOf(res)
                : res + ": " + detail.trim();
        String tags = actionAckTags(reqId, action, ok);
        if (sink != null) {
            sink.onReply(ok, reqId, tags, title, body, 0L, null);
            return;
        }
        ntfyWorker.execute(() -> {
            AlertChannel channel = AlertStore.of(app).channel();
            channel.sendText(title, body, tags, NtfyRequest.PRIORITY_LOW);
        });
    }

    private void handleUsbListCommand(CommandSpec spec, ReplySink sink) {
        int limit = 24;
        if (spec.rawPayload != null && spec.rawPayload.has("limit")
                && spec.rawPayload.get("limit").isJsonPrimitive()) {
            try {
                limit = spec.rawPayload.get("limit").getAsInt();
            } catch (RuntimeException ignored) {
            }
        }
        final int finalLimit = Math.max(1, Math.min(48, limit));
        File photoDir = StorageHelper.getPhotoDir(app);
        worker.execute(() -> {
            String json = buildUsbPhotoListJson(photoDir, finalLimit);
            String tags = usbListReplyTags(spec.reqId, true);
            if (sink != null) {
                sink.onReply(true, spec.reqId, tags, "USB photo list", json, 0L, null);
                return;
            }
            ntfyWorker.execute(() -> {
                AlertChannel channel = AlertStore.of(app).channel();
                channel.sendText("USB photo list", json, tags, NtfyRequest.PRIORITY_LOW);
            });
        });
    }

    private void handleUsbPhotoCommand(CommandSpec spec, ReplySink sink) {
        String rawName = "";
        if (spec.rawPayload != null && spec.rawPayload.has("file")
                && spec.rawPayload.get("file").isJsonPrimitive()) {
            rawName = spec.rawPayload.get("file").getAsString();
        }
        final String safeName = sanitizeUsbPhotoName(rawName);
        File photoDir = StorageHelper.getPhotoDir(app);
        worker.execute(() -> {
            File target = resolveUsbPhotoFile(photoDir, safeName);
            if (target == null) {
                String tags = usbPhotoReplyTags(spec.reqId, false);
                if (sink != null) {
                    sink.onReply(false, spec.reqId, tags, "USB photo not found", "File not found on car USB", 0L, null);
                } else {
                    ntfyWorker.execute(() -> AlertStore.of(app).channel().sendText(
                            "USB photo not found", "File not found on car USB", tags, NtfyRequest.PRIORITY_LOW));
                }
                return;
            }
            AppConfig cfg = cachedAppConfig(app);
            String cacheKey = safeName + "|" + spec.view.wire + "|" + spec.quality.wire
                    + "|" + target.lastModified() + "|" + target.length()
                    + "|" + cfg.isFisheyeCorrection() + "|" + cfg.getFisheyeFov()
                    + "|" + cfg.getFisheyeProjection() + "|" + cfg.isTimestampWatermarkEnabled();
            long nowElapsed = SystemClock.elapsedRealtime();
            byte[] jpeg;
            boolean fromCache = false;
            UsbPhotoCacheEntry cached = lastUsbPhotoCache;
            if (cached != null && isUsbPhotoCacheFresh(cached.key, cached.jpeg, cached.cachedElapsedMs,
                    cacheKey, nowElapsed)) {
                jpeg = cached.jpeg;
                fromCache = true;
            } else {
                jpeg = encodeSnapshot(
                        target,
                        spec.view,
                        spec.quality,
                        cfg.isFisheyeCorrection(),
                        cfg.getFisheyeFov(),
                        cfg.getFisheyeProjection(),
                        cfg.isTimestampWatermarkEnabled()
                );
                if (jpeg != null && jpeg.length > 0) {
                    lastUsbPhotoCache = new UsbPhotoCacheEntry(cacheKey, jpeg, SystemClock.elapsedRealtime());
                    scheduleUsbPhotoCacheEviction();
                }
            }
            if (jpeg == null) {
                String tags = usbPhotoReplyTags(spec.reqId, false);
                if (sink != null) {
                    sink.onReply(false, spec.reqId, tags, "USB photo encode failed", "Could not encode USB photo", 0L, null);
                } else {
                    ntfyWorker.execute(() -> AlertStore.of(app).channel().sendText(
                            "USB photo encode failed", "Could not encode USB photo", tags, NtfyRequest.PRIORITY_LOW));
                }
                return;
            }
            String title = "USB Photo · " + safeName;
            String caption = SentryAlerts.shotAt(target) + " · " + PictureBudget.size(jpeg.length)
                    + " [" + spec.quality.wire + "]";
            String tags = usbPhotoReplyTags(spec.reqId, true);
            if (sink != null) {
                sink.onReply(true, spec.reqId, tags, title, caption, 0L, jpeg);
                BlackBox.note("USB photo browse: " + safeName + " -> BT sent "
                        + PictureBudget.size(jpeg.length) + (fromCache ? " (cached)" : ""));
                return;
            }
            final byte[] finalJpeg = jpeg;
            final boolean finalFromCache = fromCache;
            ntfyWorker.execute(() -> {
                AlertChannel.Result res = sendUsbPhotoOverChannel(
                        AlertStore.of(app).channel(), title, caption, finalJpeg, tags, safeName);
                BlackBox.note("USB photo browse: " + safeName + " -> ntfy=" + res.ok
                        + (finalFromCache ? " (cached)" : ""));
            });
        });
    }

    static AlertChannel.Result sendUsbPhotoOverChannel(AlertChannel channel, String title, String caption,
                                                       byte[] jpeg, String tags, String safeName) {
        return channel.sendPhoto(title, caption, jpeg, tags, safeName, NtfyRequest.PRIORITY_LOW);
    }

    private void handleUsbVideoListCommand(CommandSpec spec, ReplySink sink) {
        int limit = 30;
        if (spec.rawPayload != null && spec.rawPayload.has("limit")
                && spec.rawPayload.get("limit").isJsonPrimitive()) {
            try {
                limit = spec.rawPayload.get("limit").getAsInt();
            } catch (RuntimeException ignored) {
            }
        }
        final int finalLimit = Math.max(1, Math.min(48, limit));
        File videoDir = StorageHelper.getVideoDir(app);
        worker.execute(() -> {
            java.util.Set<String> locked = com.kooo.evcam.storage.FootageLocks.read(videoDir);
            String json = UsbVideoExporter.buildVideoListJson(
                    videoDir, locked, finalLimit, UsbVideoExporter::resolveDurationSecCached);
            sink.onReply(true, spec.reqId, "car,usb,video_list,req_" + spec.reqId + ",ok",
                    "USB video list", json, 0L, null);
        });
    }

    private void handleUsbVideoFindCommand(CommandSpec spec, ReplySink sink) {
        long eventTsSec = 0L;
        int windowSec = 180;
        boolean includeScan = false;
        if (spec.rawPayload != null) {
            if (spec.rawPayload.has("eventTsSec") && spec.rawPayload.get("eventTsSec").isJsonPrimitive()) {
                try {
                    eventTsSec = Math.max(0L, spec.rawPayload.get("eventTsSec").getAsLong());
                } catch (RuntimeException ignored) {
                }
            }
            if (spec.rawPayload.has("windowSec") && spec.rawPayload.get("windowSec").isJsonPrimitive()) {
                try {
                    windowSec = spec.rawPayload.get("windowSec").getAsInt();
                } catch (RuntimeException ignored) {
                }
            }
            if (spec.rawPayload.has("includeScan") && spec.rawPayload.get("includeScan").isJsonPrimitive()) {
                try {
                    includeScan = spec.rawPayload.get("includeScan").getAsBoolean();
                } catch (RuntimeException ignored) {
                }
            }
        }
        final long finalEventTs = eventTsSec;
        final int finalWindow = windowSec;
        final boolean finalIncludeScan = includeScan;
        File videoDir = StorageHelper.getVideoDir(app);
        File usbRoot = UsbVideoExporter.resolveUsbRootFromVideoDir(videoDir);
        worker.execute(() -> {
            java.util.Set<String> locked = com.kooo.evcam.storage.FootageLocks.read(videoDir);
            String json = UsbVideoExporter.findEventVideoJson(
                    usbRoot, videoDir, locked, finalEventTs, finalWindow, finalIncludeScan,
                    UsbVideoExporter::resolveDurationSecCached);
            sink.onReply(true, spec.reqId, "car,usb,video_find,req_" + spec.reqId + ",ok",
                    "USB event video", json, 0L, null);
        });
    }

    private void handleUsbVideoThumbCommand(CommandSpec spec, ReplySink sink) {
        String rawName = "";
        long posMs = 0L;
        if (spec.rawPayload != null) {
            if (spec.rawPayload.has("file") && spec.rawPayload.get("file").isJsonPrimitive()) {
                rawName = spec.rawPayload.get("file").getAsString();
            }
            if (spec.rawPayload.has("posMs") && spec.rawPayload.get("posMs").isJsonPrimitive()) {
                try {
                    posMs = Math.max(0L, spec.rawPayload.get("posMs").getAsLong());
                } catch (RuntimeException ignored) {
                }
            }
        }
        final String requestedRef = rawName == null ? "" : rawName.trim();
        final long finalPosMs = posMs;
        File videoDir = StorageHelper.getVideoDir(app);
        File usbRoot = UsbVideoExporter.resolveUsbRootFromVideoDir(videoDir);
        worker.execute(() -> {
            File target = UsbVideoExporter.resolveUsbVideoFile(usbRoot, videoDir, requestedRef);
            if (target == null) {
                sink.onReply(false, spec.reqId, "car,usb,video_thumb,req_" + spec.reqId + ",error",
                        "USB video not found", "Video file not found on car USB", 0L, null);
                return;
            }
            AppConfig cfg = new AppConfig(app);
            byte[] jpeg = UsbVideoExporter.extractFrameJpeg(
                    target,
                    finalPosMs,
                    spec.view,
                    spec.quality,
                    cfg.isFisheyeCorrection(),
                    cfg.getFisheyeFov(),
                    cfg.getFisheyeProjection());
            if (jpeg == null) {
                sink.onReply(false, spec.reqId, "car,usb,video_thumb,req_" + spec.reqId + ",error",
                        "USB video frame failed", "Could not decode video frame", 0L, null);
                return;
            }
            sink.onReply(true, spec.reqId, "car,usb,video_thumb,req_" + spec.reqId + ",ok",
                    "USB Video Frame · " + target.getName(),
                    (finalPosMs / 1000L) + "s · " + PictureBudget.size(jpeg.length),
                    0L, jpeg);
        });
    }

    private void handleUsbVideoClipCommand(CommandSpec spec, ReplySink sink) {
        String rawName = "";
        long startMs = 0L;
        long durationMs = UsbVideoExporter.DEFAULT_TRIM_MS;
        if (spec.rawPayload != null) {
            if (spec.rawPayload.has("file") && spec.rawPayload.get("file").isJsonPrimitive()) {
                rawName = spec.rawPayload.get("file").getAsString();
            }
            if (spec.rawPayload.has("startMs") && spec.rawPayload.get("startMs").isJsonPrimitive()) {
                try {
                    startMs = Math.max(0L, spec.rawPayload.get("startMs").getAsLong());
                } catch (RuntimeException ignored) {
                }
            }
            if (spec.rawPayload.has("durationMs") && spec.rawPayload.get("durationMs").isJsonPrimitive()) {
                try {
                    durationMs = spec.rawPayload.get("durationMs").getAsLong();
                } catch (RuntimeException ignored) {
                }
            }
        }
        final String requestedRef = rawName == null ? "" : rawName.trim();
        final long finalStartMs = startMs;
        final long finalDurationMs = durationMs;
        File videoDir = StorageHelper.getVideoDir(app);
        File usbRoot = UsbVideoExporter.resolveUsbRootFromVideoDir(videoDir);
        worker.execute(() -> {
            File target = UsbVideoExporter.resolveUsbVideoFile(usbRoot, videoDir, requestedRef);
            if (target == null) {
                sink.onReply(false, spec.reqId, "car,usb,video_clip,req_" + spec.reqId + ",error",
                        "USB video not found", "Video file not found on car USB", 0L, null);
                return;
            }
            UsbVideoExporter.TrimmedClip clip = UsbVideoExporter.trimLosslessClip(
                    app, target, finalStartMs, finalDurationMs);
            if (clip == null) {
                sink.onReply(false, spec.reqId, "car,usb,video_clip,req_" + spec.reqId + ",error",
                        "USB video trim failed", "Could not trim video clip", 0L, null);
                return;
            }
            JsonObject meta = new JsonObject();
            meta.addProperty("clipId", clip.clipId);
            meta.addProperty("totalBytes", clip.totalBytes);
            meta.addProperty("chunkBytes", UsbVideoExporter.MAX_CHUNK_BYTES);
            meta.addProperty("durationSec", clip.durationSec);
            sink.onReply(true, spec.reqId, "car,usb,video_clip,req_" + spec.reqId + ",ok",
                    "USB video clip ready", meta.toString(), 0L, null);
            BlackBox.note("USB video trim: " + target.getName() + " @" + (finalStartMs / 1000L) + "s -> "
                    + clip.clipId + " (" + (clip.totalBytes / 1024L) + " KB)");
        });
    }

    private void handleUsbVideoChunkCommand(CommandSpec spec, ReplySink sink) {
        String rawName = "";
        String rawClipId = "";
        long offset = 0L;
        int length = UsbVideoExporter.MAX_CHUNK_BYTES;
        if (spec.rawPayload != null) {
            if (spec.rawPayload.has("file") && spec.rawPayload.get("file").isJsonPrimitive()) {
                rawName = spec.rawPayload.get("file").getAsString();
            }
            if (spec.rawPayload.has("clipId") && spec.rawPayload.get("clipId").isJsonPrimitive()) {
                rawClipId = spec.rawPayload.get("clipId").getAsString();
            }
            if (spec.rawPayload.has("offset") && spec.rawPayload.get("offset").isJsonPrimitive()) {
                try {
                    offset = Math.max(0L, spec.rawPayload.get("offset").getAsLong());
                } catch (RuntimeException ignored) {
                }
            }
            if (spec.rawPayload.has("length") && spec.rawPayload.get("length").isJsonPrimitive()) {
                try {
                    length = spec.rawPayload.get("length").getAsInt();
                } catch (RuntimeException ignored) {
                }
            }
        }
        final String requestedRef = rawName == null ? "" : rawName.trim();
        final String safeClipId = UsbVideoExporter.sanitizeClipId(rawClipId);
        final long finalOffset = offset;
        final int finalLen = length;
        File videoDir = StorageHelper.getVideoDir(app);
        File usbRoot = UsbVideoExporter.resolveUsbRootFromVideoDir(videoDir);
        worker.execute(() -> {
            File target = !safeClipId.isEmpty()
                    ? UsbVideoExporter.resolveClipFile(app, safeClipId)
                    : UsbVideoExporter.resolveUsbVideoFile(usbRoot, videoDir, requestedRef);
            if (target == null) {
                sink.onReply(false, spec.reqId, "car,usb,video_chunk,req_" + spec.reqId + ",error",
                        "USB video not found", "Video or clip expired/not found", 0L, null);
                return;
            }
            UsbVideoExporter.ChunkResult chunk = UsbVideoExporter.readChunk(target, finalOffset, finalLen);
            if (chunk == null) {
                sink.onReply(false, spec.reqId, "car,usb,video_chunk,req_" + spec.reqId + ",error",
                        "USB chunk read failed", "Could not read video chunk", 0L, null);
                return;
            }
            JsonObject meta = new JsonObject();
            meta.addProperty("offset", chunk.offset);
            meta.addProperty("totalBytes", chunk.totalBytes);
            meta.addProperty("eof", chunk.eof);
            sink.onReply(true, spec.reqId, "car,usb,video_chunk,req_" + spec.reqId + ",ok",
                    "USB video chunk", meta.toString(), 0L, chunk.bytes);
        });
    }

    private void handleSyncLogsCommand(CommandSpec spec, ReplySink sink) {
        long sinceTripId = 0L;
        long sinceChargeId = 0L;
        int limit = 25;
        if (spec.rawPayload != null) {
            try {
                if (spec.rawPayload.has("sinceTripId") && spec.rawPayload.get("sinceTripId").isJsonPrimitive()) {
                    sinceTripId = Math.max(0L, spec.rawPayload.get("sinceTripId").getAsLong());
                }
                if (spec.rawPayload.has("sinceChargeId") && spec.rawPayload.get("sinceChargeId").isJsonPrimitive()) {
                    sinceChargeId = Math.max(0L, spec.rawPayload.get("sinceChargeId").getAsLong());
                }
                if (spec.rawPayload.has("limit") && spec.rawPayload.get("limit").isJsonPrimitive()) {
                    limit = spec.rawPayload.get("limit").getAsInt();
                }
            } catch (RuntimeException ignored) {
            }
        }
        final long fTrip = sinceTripId;
        final long fCharge = sinceChargeId;
        final int fLimit = Math.max(1, Math.min(40, limit));
        worker.execute(() -> {
            String json = com.kooo.evcam.automation.TripChargeRecorder.buildSyncJson(
                    app, fTrip, fCharge, fLimit);
            String tags = logsSyncReplyTags(spec.reqId, true);
            if (sink != null) {
                sink.onReply(true, spec.reqId, tags, "Trip & Charge logs", json, 0L, null);
                BlackBox.note("行程充电同步：BT回传 sinceT=" + fTrip + " sinceC=" + fCharge);
                return;
            }
            AlertChannel channel = AlertStore.of(app).channel();
            AlertChannel.Result res = channel.sendText("Trip & Charge logs", json, tags, NtfyRequest.PRIORITY_LOW);
            BlackBox.note("行程充电同步：ntfy=" + res.ok + " sinceT=" + fTrip + " sinceC=" + fCharge);
        });
    }

    private void publishParkSnapshotOnMain() {
        final Context ctx = app;
        if (ctx == null || !ScreenState.dark()) {
            return;
        }
        if (!AlertStore.of(ctx).ready() || UserExit.isExited(ctx)) {
            return;
        }
        lastParkSnapPushAtMs = SystemClock.elapsedRealtime();
        ntfyWorker.execute(() -> {
            try {
                AlertChannel channel = AlertStore.of(ctx).channel();
                CarConfigStore cfgStore = CarConfigStore.of(ctx);
                String statusJson = buildCurrentLiveStatusJson(cfgStore);
                AlertChannel.Result statusRes = channel.sendText(
                        "Park status snapshot",
                        statusJson,
                        parkSnapshotStatusTags(),
                        NtfyRequest.PRIORITY_MIN
                );
                boolean retried = false;
                if (shouldRetryParkSnap(
                        statusRes.ok,
                        ScreenState.dark(),
                        AlertStore.of(ctx).ready(),
                        UserExit.isExited(ctx))) {
                    try {
                        Thread.sleep(PARK_SNAP_RETRY_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (ScreenState.dark() && AlertStore.of(ctx).ready() && !UserExit.isExited(ctx)) {
                        retried = true;
                        statusJson = buildCurrentLiveStatusJson(cfgStore);
                        statusRes = AlertStore.of(ctx).channel().sendText(
                                "Park status snapshot",
                                statusJson,
                                parkSnapshotStatusTags(),
                                NtfyRequest.PRIORITY_MIN
                        );
                    }
                }
                long curTripId = com.kooo.evcam.automation.TripChargeRecorder.latestTripId(ctx);
                long curChargeId = com.kooo.evcam.automation.TripChargeRecorder.latestChargeId(ctx);
                long prevTrip = Math.max(0L, lastPushedTripId);
                long prevCharge = Math.max(0L, lastPushedChargeId);
                boolean logsSent = false;
                if (lastPushedTripId >= 0L && lastPushedChargeId >= 0L
                        && com.kooo.evcam.automation.TripChargeRecorder.hasNewRecords(
                        prevTrip, prevCharge, curTripId, curChargeId)) {
                    String logsJson = com.kooo.evcam.automation.TripChargeRecorder.buildSyncJson(
                            ctx, prevTrip, prevCharge, PARK_SNAP_LOGS_LIMIT);
                    AlertChannel.Result logsRes = AlertStore.of(ctx).channel().sendText(
                            "Park trip & charge sync",
                            logsJson,
                            parkSnapshotLogsTags(),
                            NtfyRequest.PRIORITY_MIN
                    );
                    logsSent = logsRes.ok;
                    if (logsRes.ok) {
                        lastPushedTripId = curTripId;
                        lastPushedChargeId = curChargeId;
                    }
                } else if (lastPushedTripId < 0L || lastPushedChargeId < 0L) {
                    lastPushedTripId = curTripId;
                    lastPushedChargeId = curChargeId;
                }
                boolean parkPhotoSent = false;
                ParkPhotoSnapshot snap = lastParkPhoto;
                byte[] parkJpeg = snap != null ? snap.jpeg : null;
                long parkCapturedElapsed = snap != null ? snap.capturedElapsedMs : 0L;
                long parkCapturedSec = snap != null ? snap.capturedEpochSec : 0L;
                double parkLat = snap != null ? snap.lat : Double.NaN;
                double parkLon = snap != null ? snap.lon : Double.NaN;
                double zoneLat = parkLat;
                double zoneLon = parkLon;
                if (!com.kooo.evcam.automation.SolarTimes.isValidCoordinate(zoneLat, zoneLon)) {
                    com.kooo.evcam.telemetry.VehicleState st = Telemetry.get().latest();
                    if (st != null && st.latitude != null && st.longitude != null
                            && com.kooo.evcam.automation.SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
                        zoneLat = st.latitude;
                        zoneLon = st.longitude;
                    } else {
                        long gpsAt = cfgStore.lastValidGpsAtMs();
                        if (gpsAt > 0L && Math.abs(System.currentTimeMillis() - gpsAt) <= 15L * 60_000L) {
                            zoneLat = cfgStore.lastValidGpsLat();
                            zoneLon = cfgStore.lastValidGpsLon();
                        }
                    }
                }
                long nowElapsed = SystemClock.elapsedRealtime();
                if (shouldAutoPushParkPhotoToNtfy(
                        parkJpeg,
                        parkCapturedElapsed,
                        lastDeliveredBtParkPhotoElapsedMs,
                        lastPushedParkPhotoElapsedMs,
                        nowElapsed,
                        zoneLat,
                        zoneLon,
                        cfgStore.trustedZones())) {
                    byte[] ntfyJpeg = downsizeJpegForNtfy(
                            parkJpeg,
                            QualityTier.STANDARD.gridMaxBytes,
                            QualityTier.STANDARD.gridMaxSidePx,
                            QualityTier.STANDARD.topJpegQuality
                    );
                    double outLat = com.kooo.evcam.automation.SolarTimes.isValidCoordinate(parkLat, parkLon) ? parkLat : zoneLat;
                    double outLon = com.kooo.evcam.automation.SolarTimes.isValidCoordinate(parkLat, parkLon) ? parkLon : zoneLon;
                    String photoMeta = buildParkPhotoMetaJson(parkCapturedSec, outLat, outLon, ntfyJpeg.length, true);
                    String fileName = "park_spot_" + parkCapturedSec + ".jpg";
                    AlertChannel.Result photoRes = AlertStore.of(ctx).channel().sendPhoto(
                            "Park spot photo",
                            photoMeta,
                            ntfyJpeg,
                            parkSnapshotPhotoTags(),
                            fileName,
                            NtfyRequest.PRIORITY_MIN
                    );
                    parkPhotoSent = photoRes.ok;
                    if (photoRes.ok) {
                        lastPushedParkPhotoElapsedMs = parkCapturedElapsed;
                    }
                }
                BlackBox.note("Park snapshot: status=" + statusRes.ok
                        + (retried ? "(retry)" : "")
                        + (statusRes.ok ? "" : " err=" + statusRes.kind)
                        + " logs=" + logsSent
                        + " parkPhoto=" + parkPhotoSent);
            } catch (Throwable t) {
                AppLog.w(TAG, "Park snapshot push failed: " + t.getMessage());
            }
        });
    }

    private void scheduleParkSnapshotIfEligible() {
        main.removeCallbacks(parkSnapRunnable);
        if (app != null && shouldPublishParkSnapshot(
                AlertStore.of(app).ready(),
                UserExit.isExited(app),
                lastScreenOnAtMs,
                lastParkSnapPushAtMs,
                SystemClock.elapsedRealtime())) {
            main.postDelayed(parkSnapRunnable, PARK_SNAP_DELAY_MS);
        }
    }

    // ================================================================= 4-Camera Park Spot Photo

    private void handleParkPhotoCommand(CommandSpec spec, ReplySink sink) {
        boolean force = spec.rawPayload != null
                && spec.rawPayload.has("force")
                && spec.rawPayload.get("force").isJsonPrimitive()
                && spec.rawPayload.get("force").getAsBoolean();
        long nowElapsed = SystemClock.elapsedRealtime();
        ParkPhotoSnapshot snap = lastParkPhoto;
        if (!force && snap != null && isParkPhotoFresh(snap.jpeg, snap.capturedElapsedMs, nowElapsed)) {
            if (sink != null) {
                deliverParkPhotoReplySync(spec, snap.jpeg, snap.capturedElapsedMs,
                        snap.capturedEpochSec, snap.lat, snap.lon, true, sink);
            } else {
                ntfyWorker.execute(() -> deliverParkPhotoReplySync(spec, snap.jpeg, snap.capturedElapsedMs,
                        snap.capturedEpochSec, snap.lat, snap.lon, true, null));
            }
            return;
        }
        new ParkSpotPhotoJob(spec, sink, false).start();
    }

    private void captureAutoParkPhotoOnMain() {
        captureAutoParkPhotoOnMain(false);
    }

    private void captureAutoParkPhotoOnMain(boolean allowWhileDarkIfRecording) {
        if (app == null || isDrivingNow() || UserExit.isExited(app)) {
            return;
        }
        if (ScreenState.dark() && (!allowWhileDarkIfRecording || !CameraKeeper.get(app).isRecording())) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastAutoParkPhotoAttemptMs > 0L && (nowElapsed - lastAutoParkPhotoAttemptMs) < PARK_PHOTO_COOLDOWN_MS) {
            return;
        }
        lastAutoParkPhotoAttemptMs = nowElapsed;
        new ParkSpotPhotoJob(null, null, true).start();
    }

    private void deliverParkPhotoReplySync(CommandSpec spec, byte[] jpeg, long capturedElapsedMs,
                                           long tsSec, double lat, double lon, boolean cached, ReplySink sink) {
        if (spec == null || jpeg == null || jpeg.length == 0) {
            return;
        }
        String tags = "car,park_photo,ok,req_" + spec.reqId;
        if (sink != null) {
            String meta = buildParkPhotoMetaJson(tsSec, lat, lon, jpeg.length, cached);
            sink.onReply(true, spec.reqId, tags, "Park spot photo", meta, 0L, jpeg);
            if (capturedElapsedMs > 0L) {
                lastDeliveredBtParkPhotoElapsedMs = capturedElapsedMs;
            }
            BlackBox.note("Park spot photo: delivered via BT (" + PictureBudget.size(jpeg.length)
                    + (cached ? ", cached)" : ", live)"));
            return;
        }
        byte[] ntfyJpeg = downsizeJpegForNtfy(
                jpeg,
                QualityTier.STANDARD.gridMaxBytes,
                QualityTier.STANDARD.gridMaxSidePx,
                QualityTier.STANDARD.topJpegQuality
        );
        String meta = buildParkPhotoMetaJson(tsSec, lat, lon, ntfyJpeg.length, cached);
        AlertChannel channel = AlertStore.of(app).channel();
        String fileName = "park_spot_" + tsSec + ".jpg";
        AlertChannel.Result res = channel.sendPhoto(
                "Park spot photo",
                meta,
                ntfyJpeg,
                tags,
                fileName,
                NtfyRequest.PRIORITY_LOW
        );
        BlackBox.note("Park spot photo: delivered via ntfy -> " + (res.ok ? PictureBudget.size(ntfyJpeg.length) : res.kind));
    }

    private final class ParkSpotPhotoJob implements MultiCameraManager.PhotoCallback {
        private final CommandSpec spec;
        private final ReplySink sink;
        private final boolean autoSilent;
        private final Runnable timeout;
        private File surround;
        private final java.util.List<File> savedFiles = new java.util.ArrayList<>();
        private boolean done;

        ParkSpotPhotoJob(CommandSpec spec, ReplySink sink, boolean autoSilent) {
            this.spec = spec;
            this.sink = sink;
            this.autoSilent = autoSilent;
            this.timeout = () -> {
                if (!done) {
                    done = true;
                    if (!autoSilent && spec != null) {
                        sendParkPhotoError(spec, "Camera timed out waiting for surround frame", sink);
                    }
                }
            };
        }

        void start() {
            boolean taken;
            try {
                taken = CameraKeeper.get(app).takePhoto(this);
            } catch (RuntimeException e) {
                taken = false;
            }
            if (taken) {
                if (!done) {
                    main.postDelayed(timeout, PHOTO_WAIT_MS);
                }
            } else if (!done) {
                done = true;
                if (!autoSilent && spec != null) {
                    sendParkPhotoError(spec, currentPhotoUnavailableReason(), sink);
                }
            }
        }

        @Override
        public void onPhotoFiles(Map<String, File> files) {
            surround = files.get(CameraSlots.KEY_SURROUND);
            savedFiles.clear();
            for (File f : files.values()) {
                if (f != null) {
                    savedFiles.add(f);
                }
            }
        }

        @Override
        public void onPhotoResult(int saved, int pressed, int expected) {
            finish();
        }

        @Override
        public void onNoStorage() {
            if (done) return;
            done = true;
            main.removeCallbacks(timeout);
            if (!autoSilent && spec != null) {
                sendParkPhotoError(spec, diagnosePhotoUnavailable(false, false, false, false, false, false), sink);
            }
        }

        private void finish() {
            if (done) return;
            done = true;
            main.removeCallbacks(timeout);
            final File file = surround;
            final java.util.List<File> allFiles = new java.util.ArrayList<>(savedFiles);
            if (file == null || !file.exists()) {
                if (autoSilent && !allFiles.isEmpty()) {
                    worker.execute(() -> deleteAllQuietly(allFiles));
                }
                if (!autoSilent && spec != null) {
                    sendParkPhotoError(spec, currentPhotoUnavailableReason(), sink);
                }
                return;
            }
            worker.execute(() -> {
                try {
                    AppConfig cfg = cachedAppConfig(app);
                    byte[] jpeg = encodeSnapshotWithBudget(
                            file,
                            ViewMode.ALL,
                            PARK_PHOTO_BT_MAX_BYTES,
                            QualityTier.HIGH.gridMaxSidePx,
                            PARK_PHOTO_BT_JPEG_QUALITY,
                            cfg.isFisheyeCorrection(),
                            cfg.getFisheyeFov(),
                            cfg.getFisheyeProjection(),
                            cfg.isTimestampWatermarkEnabled()
                    );
                    // Clean up ALL raw DCIM files (surround + rear_cabin) on silent auto park-photo so USB gallery stays tidy.
                    if (autoSilent) {
                        deleteAllQuietly(allFiles);
                    }
                    if (jpeg == null || jpeg.length == 0) {
                        if (!autoSilent && spec != null) {
                            sendParkPhotoError(spec, "Could not encode 4-camera park photo", sink);
                        }
                        return;
                    }
                    long nowElapsed = SystemClock.elapsedRealtime();
                    long nowEpochSec = System.currentTimeMillis() / 1000L;
                    double lat = Double.NaN;
                    double lon = Double.NaN;
                    com.kooo.evcam.telemetry.VehicleState st = Telemetry.get().latest();
                    if (st != null && st.latitude != null && st.longitude != null
                            && com.kooo.evcam.automation.SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
                        lat = st.latitude;
                        lon = st.longitude;
                    }
                    lastParkPhoto = new ParkPhotoSnapshot(jpeg, nowElapsed, nowEpochSec, lat, lon);
                    scheduleParkPhotoCacheEviction();
                    if (autoSilent) {
                        boolean btEventSent = CarBtBridgeServer.broadcastEvent("park_photo_ready", nowEpochSec);
                        BlackBox.note("Park spot photo: auto-captured HIGH 4-cam surround ("
                                + PictureBudget.size(jpeg.length)
                                + ", btEvent=" + btEventSent + ")");
                    } else if (spec != null) {
                        if (sink != null) {
                            deliverParkPhotoReplySync(spec, jpeg, nowElapsed, nowEpochSec, lat, lon, false, sink);
                        } else {
                            final double finalLat = lat;
                            final double finalLon = lon;
                            ntfyWorker.execute(() -> deliverParkPhotoReplySync(
                                    spec, jpeg, nowElapsed, nowEpochSec, finalLat, finalLon, false, null));
                        }
                    }
                } catch (Throwable t) {
                    if (!autoSilent && spec != null) {
                        sendParkPhotoError(spec, "Park photo failed: " + t.getMessage(), sink);
                    }
                }
            });
        }
    }

    private static void deleteAllQuietly(java.util.List<File> files) {
        for (File f : files) {
            if (f != null) {
                try {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private void sendParkPhotoError(CommandSpec spec, String message, ReplySink sink) {
        if (sink != null) {
            sendParkPhotoErrorSync(spec, message, sink);
            return;
        }
        ntfyWorker.execute(() -> sendParkPhotoErrorSync(spec, message, null));
    }

    private void sendParkPhotoErrorSync(CommandSpec spec, String message, ReplySink sink) {
        String tags = "car,park_photo,error,req_" + spec.reqId;
        if (sink != null) {
            sink.onReply(false, spec.reqId, tags, "Park photo unavailable", message, 0L, null);
            return;
        }
        AlertChannel channel = AlertStore.of(app).channel();
        channel.sendText("Park photo unavailable", message, tags, NtfyRequest.PRIORITY_LOW);
    }

    // ================================================================= 状态监听回调

    @Override
    public void onScreenOn() {
        main.removeCallbacks(parkSnapRunnable);
        lastScreenOnAtMs = SystemClock.elapsedRealtime();
        seedParkLogCursorIfNeeded();
        forceReconnectIfStaleOnMain();
    }

    @Override
    public void onScreenOff() {
        // Only capture an automatic quick park photo on screen-off if the car was actually driven
        // since the last capture (avoids spurious camera wakes when opening a door in a garage).
        boolean needQuickParkPhoto = wasDrivingForParkPhoto;
        wasDrivingObserved = false;
        wasDrivingForParkPhoto = false;
        main.removeCallbacks(autoParkPhotoRunnable);
        evictTransientCachesOnSleep();
        if (needQuickParkPhoto) {
            captureAutoParkPhotoOnMain(true);
        }
        scheduleParkSnapshotIfEligible();
        refresh();
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        boolean driving = isDrivingNow();
        if (driving) {
            wasDrivingObserved = true;
            wasDrivingForParkPhoto = true;
            if (lastParkPhoto != null) {
                lastParkPhoto = null;
                main.removeCallbacks(clearParkPhotoCacheTask);
            }
            main.removeCallbacks(parkSnapRunnable);
            main.removeCallbacks(autoParkPhotoRunnable);
            if (lastScreenOnAtMs == 0L) {
                lastScreenOnAtMs = SystemClock.elapsedRealtime();
            }
        } else {
            if (wasDrivingForParkPhoto && !ScreenState.dark()) {
                wasDrivingForParkPhoto = false;
                main.removeCallbacks(autoParkPhotoRunnable);
                main.postDelayed(autoParkPhotoRunnable, PARK_PHOTO_SETTLE_MS);
            }
            if (wasDrivingObserved && ScreenState.dark()) {
                wasDrivingObserved = false;
                scheduleParkSnapshotIfEligible();
            }
        }
        refresh();
    }

    @Override
    public void onRecordingStarted() {
        refresh();
    }

    @Override
    public void onStartSettled(Collection<String> liveKeys, Collection<String> planned) {
        refresh();
    }

    @Override
    public void onRecordingStopped(com.kooo.evcam.camera.ChannelRules.RecordStop reason, long lastedMs, boolean willResume) {
        refresh();
    }

    private void handleVoiceAudioFetchCommand(CommandSpec spec, ReplySink sink) {
        if (sink == null) return;
        long clipId = 0L;
        if (spec.rawPayload != null && spec.rawPayload.has("clipId")
                && spec.rawPayload.get("clipId").isJsonPrimitive()) {
            try {
                clipId = spec.rawPayload.get("clipId").getAsLong();
            } catch (RuntimeException ignored) {
            }
        }
        CarBtBridgeServer.StagedVoiceClip clip = CarBtBridgeServer.takeVoiceAudioClip(clipId);
        if (clip == null || clip.wavBytes == null || clip.wavBytes.length == 0) {
            sink.onReply(false, spec.reqId, "car,voice_audio,error,req_" + spec.reqId,
                    "No audio clip", "Voice clip unavailable or expired", 0L, null);
            return;
        }
        sink.onReply(true, spec.reqId, "car,voice_audio,ok,req_" + spec.reqId,
                clip.isConfirm ? "confirm" : "command",
                "clip=" + clip.clipId + " bytes=" + clip.wavBytes.length,
                0L, clip.wavBytes);
    }

    private void handleVoiceStateCommand(CommandSpec spec, ReplySink sink) {
        if (sink == null) return;
        String state = "idle";
        String text = "";
        boolean expectConfirm = false;
        if (spec.rawPayload != null) {
            JsonElement stEl = spec.rawPayload.get("state");
            if (stEl != null && stEl.isJsonPrimitive()) {
                state = stEl.getAsString().trim();
            }
            JsonElement txtEl = spec.rawPayload.get("text");
            if (txtEl != null && txtEl.isJsonPrimitive()) {
                text = txtEl.getAsString().trim();
            }
            JsonElement cfEl = spec.rawPayload.get("expectConfirm");
            if (cfEl != null && cfEl.isJsonPrimitive()) {
                try {
                    expectConfirm = cfEl.getAsBoolean();
                } catch (RuntimeException ignored) {
                }
            }
        }
        com.kooo.evcam.voice.FloatingVoiceMicOverlay.applyRemoteState(app, state, text, expectConfirm);
        sink.onReply(true, spec.reqId, "car,voice_state,ok,req_" + spec.reqId,
                "OK", "state=" + state, 0L, null);
    }

    @Override
    public void onRecordingRefused(String reason) {
        refresh();
    }
}
