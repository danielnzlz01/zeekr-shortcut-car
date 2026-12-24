/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.alarm.media.AlertPicture;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Local Bluetooth-only Car USB video browser, keyframe scrubber, lossless clip trimmer, and
 * chunked file reader for {@code DCIM/EVCam_Video}.
 *
 * <p>Never exposed over {@code ntfy}: callers enforce that every video command arrives with a
 * live Bluetooth RFCOMM {@link SnapshotCommands.ReplySink}.</p>
 */
public final class UsbVideoExporter {

    private static final String TAG = "UsbVideoExporter";

    public static final int MAX_CHUNK_BYTES = 512 * 1024;
    public static final long MIN_TRIM_MS = 5_000L;
    public static final long DEFAULT_TRIM_MS = 30_000L;
    public static final long MAX_TRIM_MS = 90_000L;
    private static final long CLIP_CACHE_TTL_MS = 15L * 60L * 1000L;
    private static final int MAX_CACHED_CLIPS = 3;
    private static final String CLIP_CACHE_DIR = "usb_bt_clips";

    /** Resolves duration in seconds for a video file (mockable for JVM unit tests). */
    public interface DurationResolver {
        int resolveDurationSec(File file);
    }

    public static final class TrimmedClip {
        public final String clipId;
        public final File file;
        public final long totalBytes;
        public final int durationSec;

        public TrimmedClip(String clipId, File file, long totalBytes, int durationSec) {
            this.clipId = clipId;
            this.file = file;
            this.totalBytes = totalBytes;
            this.durationSec = durationSec;
        }
    }

    public static final class ChunkResult {
        public final byte[] bytes;
        public final long offset;
        public final long totalBytes;
        public final boolean eof;

        public ChunkResult(byte[] bytes, long offset, long totalBytes, boolean eof) {
            this.bytes = bytes;
            this.offset = offset;
            this.totalBytes = totalBytes;
            this.eof = eof;
        }
    }

    private static final Map<String, Integer> DURATION_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, Integer>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > 128;
                }
            });

    private UsbVideoExporter() {
    }

    /** Validates a single-segment MP4 filename against path traversal and unexpected characters. */
    public static String sanitizeVideoName(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) return "";
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..")
                || trimmed.indexOf('\0') >= 0 || trimmed.startsWith(".")) {
            return "";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".mp4")) {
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

    /** Validates an opaque trimmed-clip ID (`[a-zA-Z0-9_-]{4,48}`). */
    public static String sanitizeClipId(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.length() < 4 || trimmed.length() > 48) return "";
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!allowed) return "";
        }
        return trimmed;
    }

    /** Resolves a sanitized MP4 filename strictly inside {@code videoDir} using canonical containment. */
    public static File resolveVideoFile(File videoDir, String rawName) {
        String safe = sanitizeVideoName(rawName);
        if (videoDir == null || safe.isEmpty() || !videoDir.isDirectory()) {
            return null;
        }
        try {
            File canonicalDir = videoDir.getCanonicalFile();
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

    /** Resolves a trimmed clip file strictly inside the app's clip cache directory. */
    public static File resolveClipFile(Context ctx, String rawClipId) {
        String safe = sanitizeClipId(rawClipId);
        if (ctx == null || safe.isEmpty()) return null;
        File cacheDir = new File(ctx.getCacheDir(), CLIP_CACHE_DIR);
        if (!cacheDir.isDirectory()) return null;
        try {
            File canonicalDir = cacheDir.getCanonicalFile();
            File candidate = new File(canonicalDir, safe + ".mp4").getCanonicalFile();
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

    /** Builds JSON listing of newest MP4 clips in {@code videoDir}, including lock status and duration. */
    public static String buildVideoListJson(File videoDir, Set<String> lockedNames, int limit,
                                            DurationResolver durationResolver) {
        int maxItems = Math.max(1, Math.min(48, limit));
        boolean usbMounted = videoDir != null && videoDir.isDirectory();
        JsonArray arr = new JsonArray();
        if (usbMounted) {
            File[] listed = videoDir.listFiles();
            if (listed != null && listed.length > 0) {
                List<File> videos = new ArrayList<>();
                for (File f : listed) {
                    if (f != null && f.isFile() && f.length() > 0L
                            && !sanitizeVideoName(f.getName()).isEmpty()) {
                        videos.add(f);
                    }
                }
                videos.sort((a, b) -> {
                    int cmp = Long.compare(b.lastModified(), a.lastModified());
                    return cmp != 0 ? cmp : b.getName().compareTo(a.getName());
                });
                int n = Math.min(videos.size(), maxItems);
                for (int i = 0; i < n; i++) {
                    File f = videos.get(i);
                    int durSec = durationResolver != null ? Math.max(0, durationResolver.resolveDurationSec(f)) : 0;
                    boolean locked = lockedNames != null && lockedNames.contains(f.getName());
                    JsonObject item = new JsonObject();
                    item.addProperty("name", f.getName());
                    item.addProperty("tsSec", f.lastModified() / 1000L);
                    item.addProperty("bytes", f.length());
                    item.addProperty("durationSec", durSec);
                    item.addProperty("locked", locked);
                    arr.add(item);
                }
            }
        }
        JsonObject root = new JsonObject();
        root.addProperty("usbMounted", usbMounted);
        root.add("files", arr);
        return root.toString();
    }

    /** Cached Android {@link MediaMetadataRetriever} duration lookup in whole seconds. */
    public static int resolveDurationSecCached(File file) {
        if (file == null || !file.isFile()) return 0;
        String key = file.getName() + "|" + file.lastModified() + "|" + file.length();
        Integer cached = DURATION_CACHE.get(key);
        if (cached != null) return cached;
        int sec = 0;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(file.getAbsolutePath());
            String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (durStr != null) {
                long ms = Long.parseLong(durStr.trim());
                if (ms > 0L) {
                    sec = (int) Math.max(1L, Math.round(ms / 1000.0));
                }
            }
        } catch (Throwable ignored) {
            sec = 0;
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
        DURATION_CACHE.put(key, sec);
        return sec;
    }

    /** Extracts a single JPEG keyframe at {@code posMs} with optional quadrant crop & fisheye straightening. */
    public static byte[] extractFrameJpeg(File videoFile, long posMs,
                                          SnapshotCommands.ViewMode view,
                                          SnapshotCommands.QualityTier quality,
                                          boolean straighten, float fov, String projection) {
        if (videoFile == null || !videoFile.isFile()) return null;
        long safePosUs = Math.max(0L, posMs) * 1000L;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        Bitmap raw = null;
        Bitmap cropped = null;
        Bitmap straight = null;
        Bitmap scaled = null;
        try {
            mmr.setDataSource(videoFile.getAbsolutePath());
            raw = mmr.getFrameAtTime(safePosUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (raw == null) {
                raw = mmr.getFrameAtTime(safePosUs, MediaMetadataRetriever.OPTION_CLOSEST);
            }
            if (raw == null && safePosUs > 0L) {
                raw = mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (raw == null) return null;

            Bitmap working;
            if (view.isSingleCamera()) {
                cropped = AlertPicture.cropQuadrant(raw, view.laneIndex);
                if (cropped == null) return null;
                straight = AlertPicture.straightenSingle(cropped, straighten, fov, projection);
                working = straight != null ? straight : cropped;
            } else {
                straight = AlertPicture.straighten(raw, straighten, fov, projection);
                working = straight != null ? straight : raw;
            }

            int maxSide = quality.maxSidePx(view.isSingleCamera());
            int curMax = Math.max(working.getWidth(), working.getHeight());
            if (curMax > maxSide && maxSide > 0) {
                float ratio = (float) maxSide / (float) curMax;
                int w = Math.max(1, Math.round(working.getWidth() * ratio));
                int h = Math.max(1, Math.round(working.getHeight() * ratio));
                scaled = Bitmap.createScaledBitmap(working, w, h, true);
                working = scaled;
            }
            return AlertPicture.jpegUnderWithMaxQuality(
                    working,
                    quality.maxBytes(view.isSingleCamera()),
                    quality.topJpegQuality);
        } catch (Throwable t) {
            AppLog.w(TAG, "extractFrameJpeg failed for " + videoFile.getName() + ": " + t);
            return null;
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
            if (scaled != null && scaled != straight && scaled != cropped && scaled != raw) scaled.recycle();
            if (straight != null && straight != cropped && straight != raw) straight.recycle();
            if (cropped != null && cropped != raw) cropped.recycle();
            if (raw != null) raw.recycle();
        }
    }

    /**
     * Losslessly trims an MP4 sub-clip via {@link MediaExtractor} + {@link MediaMuxer} starting at
     * the nearest sync sample at or before {@code startMs} for {@code durationMs}.
     */
    public static TrimmedClip trimLosslessClip(Context ctx, File source, long startMs, long durationMs) {
        if (ctx == null || source == null || !source.isFile()) return null;
        long clampedDurMs = Math.max(MIN_TRIM_MS, Math.min(MAX_TRIM_MS, durationMs > 0L ? durationMs : DEFAULT_TRIM_MS));
        long safeStartUs = Math.max(0L, startMs) * 1000L;
        long endUs = safeStartUs + clampedDurMs * 1000L;

        File cacheDir = new File(ctx.getCacheDir(), CLIP_CACHE_DIR);
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) {
            return null;
        }
        pruneClipCache(cacheDir);

        String clipId = "clip_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        File outFile = new File(cacheDir, clipId + ".mp4");

        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        boolean succeeded = false;
        try {
            extractor.setDataSource(source.getAbsolutePath());
            int trackCount = extractor.getTrackCount();
            if (trackCount <= 0) return null;

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int[] muxerTrackIdx = new int[trackCount];
            int maxInputSize = 512 * 1024;
            int videoTrack = -1;
            int selectedTracks = 0;

            for (int i = 0; i < trackCount; i++) {
                muxerTrackIdx[i] = -1;
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    muxerTrackIdx[i] = muxer.addTrack(fmt);
                    selectedTracks++;
                    if (mime.startsWith("video/") && videoTrack < 0) {
                        videoTrack = i;
                    }
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        int sz = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
                        if (sz > maxInputSize && sz <= 4 * 1024 * 1024) {
                            maxInputSize = sz;
                        }
                    }
                }
            }
            if (selectedTracks == 0) return null;

            extractor.seekTo(safeStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            muxer.start();
            muxerStarted = true;

            ByteBuffer buf = ByteBuffer.allocate(maxInputSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long firstPtsUs = -1L;
            long lastPtsUs = 0L;
            boolean sawVideoSync = (videoTrack < 0);

            while (true) {
                int trackIdx = extractor.getSampleTrackIndex();
                if (trackIdx < 0) break;
                int dstTrack = trackIdx < muxerTrackIdx.length ? muxerTrackIdx[trackIdx] : -1;
                if (dstTrack < 0) {
                    extractor.advance();
                    continue;
                }
                long sampleTimeUs = extractor.getSampleTime();
                if (sampleTimeUs < 0L) break;
                if (sampleTimeUs > endUs) {
                    if (trackIdx == videoTrack || videoTrack < 0) {
                        break;
                    }
                    extractor.advance();
                    continue;
                }
                int sampleFlags = extractor.getSampleFlags();
                if (!sawVideoSync) {
                    if (trackIdx == videoTrack && (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        sawVideoSync = true;
                        firstPtsUs = sampleTimeUs;
                    } else {
                        extractor.advance();
                        continue;
                    }
                }
                int sampleSize = extractor.readSampleData(buf, 0);
                if (sampleSize < 0) break;
                if (firstPtsUs < 0L) {
                    firstPtsUs = sampleTimeUs;
                }
                long ptsUs = Math.max(0L, sampleTimeUs - firstPtsUs);
                info.offset = 0;
                info.size = sampleSize;
                info.presentationTimeUs = ptsUs;
                info.flags = mapExtractorFlags(sampleFlags);
                muxer.writeSampleData(dstTrack, buf, info);
                if (ptsUs > lastPtsUs) {
                    lastPtsUs = ptsUs;
                }
                extractor.advance();
            }

            if (firstPtsUs < 0L) {
                return null;
            }
            muxer.stop();
            muxerStarted = false;
            muxer.release();
            muxer = null;

            long totalBytes = outFile.length();
            if (totalBytes <= 0L) {
                return null;
            }
            int actualSec = (int) Math.max(1L, Math.round(lastPtsUs / 1_000_000.0));
            succeeded = true;
            return new TrimmedClip(clipId, outFile, totalBytes, actualSec);
        } catch (Throwable t) {
            AppLog.w(TAG, "trimLosslessClip failed for " + source.getName() + ": " + t);
            return null;
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
            if (!succeeded) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
            }
            try {
                extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static int mapExtractorFlags(int extractorFlags) {
        int out = 0;
        if ((extractorFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            out |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
        }
        if ((extractorFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            out |= MediaCodec.BUFFER_FLAG_PARTIAL_FRAME;
        }
        return out;
    }

    private static void pruneClipCache(File cacheDir) {
        File[] files = cacheDir.listFiles();
        if (files == null || files.length == 0) return;
        long cutoff = System.currentTimeMillis() - CLIP_CACHE_TTL_MS;
        List<File> kept = new ArrayList<>();
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            if (f.lastModified() < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } else {
                kept.add(f);
            }
        }
        if (kept.size() >= MAX_CACHED_CLIPS) {
            kept.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            int toDrop = kept.size() - (MAX_CACHED_CLIPS - 1);
            for (int i = 0; i < toDrop; i++) {
                //noinspection ResultOfMethodCallIgnored
                kept.get(i).delete();
            }
        }
    }

    /** Reads a bounded binary slice `[offset, offset + len)` from {@code file} for chunked BT RFCOMM streaming. */
    public static ChunkResult readChunk(File file, long offset, int requestedLen) {
        if (file == null || !file.isFile() || offset < 0L) return null;
        long total = file.length();
        if (total <= 0L || offset >= total) return null;
        int clampedLen = Math.max(1, Math.min(MAX_CHUNK_BYTES, requestedLen > 0 ? requestedLen : MAX_CHUNK_BYTES));
        int toRead = (int) Math.min(clampedLen, total - offset);
        byte[] data = new byte[toRead];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            raf.readFully(data);
        } catch (IOException e) {
            AppLog.w(TAG, "readChunk failed for " + file.getName() + " @" + offset + ": " + e);
            return null;
        }
        boolean eof = (offset + toRead) >= total;
        return new ChunkResult(data, offset, total, eof);
    }

    // ================================================================= Factory Zeekr Sentry USB Scanner

    public static final String USB_PATH_PREFIX = "usb:";
    private static final int MAX_SCAN_DEPTH = 3;
    private static final int MAX_SCAN_VIDEOS = 500;
    private static final int MAX_SUMMARY_FOLDERS = 24;
    private static final int MAX_SUMMARY_SAMPLES = 5;

    /** Resolves the USB volume root from {@code DCIM/EVCam_Video} (e.g. {@code /storage/2F7D-69E5}). */
    public static File resolveUsbRootFromVideoDir(File videoDir) {
        if (videoDir == null) return null;
        File cur = videoDir;
        File dcimParent = cur.getParentFile();
        if (dcimParent != null && "DCIM".equalsIgnoreCase(dcimParent.getName())) {
            File root = dcimParent.getParentFile();
            if (root != null && root.isDirectory()) {
                return root;
            }
        }
        String abs = videoDir.getAbsolutePath();
        if (abs.startsWith("/storage/")) {
            int nextSlash = abs.indexOf('/', "/storage/".length());
            if (nextSlash > "/storage/".length()) {
                File vol = new File(abs.substring(0, nextSlash));
                if (vol.isDirectory()) {
                    return vol;
                }
            }
        }
        return null;
    }

    /** Returns true if {@code name} has a supported video extension ({@code .mp4}, {@code .ts}, {@code .mkv}, {@code .mov}). */
    public static boolean isSupportedVideoExtension(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".ts")
                || lower.endsWith(".mkv") || lower.endsWith(".mov");
    }

    /**
     * Validates a relative path under the USB root prefixed with {@link #USB_PATH_PREFIX}
     * (e.g. {@code usb:Sentry/20261221/clip.mp4}), returning the normalized relative path without
     * prefix, or {@code ""} if invalid.
     */
    public static String sanitizeUsbRelPath(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (!trimmed.startsWith(USB_PATH_PREFIX)) return "";
        String rel = trimmed.substring(USB_PATH_PREFIX.length()).trim();
        if (rel.isEmpty() || rel.length() > 256) return "";
        if (rel.startsWith("/") || rel.endsWith("/") || rel.contains("\\")
                || rel.contains("..") || rel.indexOf('\0') >= 0) {
            return "";
        }
        String[] parts = rel.split("/");
        if (parts.length == 0 || parts.length > 5) return "";
        for (String seg : parts) {
            if (seg.isEmpty() || seg.startsWith(".") || seg.length() > 128) return "";
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9')
                        || c == '_' || c == '-' || c == '.' || c == ' ' || c == '(' || c == ')';
                if (!ok) return "";
            }
        }
        if (!isSupportedVideoExtension(parts[parts.length - 1])) {
            return "";
        }
        return rel;
    }

    /**
     * Resolves either an {@code EVCam_Video} filename OR a {@code usb:<relPath>} Factory Sentry
     * video file with strict canonical directory containment.
     */
    public static File resolveUsbVideoFile(File usbRoot, File evcamVideoDir, String rawNameOrPath) {
        if (rawNameOrPath == null) return null;
        String trimmed = rawNameOrPath.trim();
        if (trimmed.startsWith(USB_PATH_PREFIX)) {
            String rel = sanitizeUsbRelPath(trimmed);
            if (usbRoot == null || rel.isEmpty() || !usbRoot.isDirectory()) return null;
            try {
                File canonicalRoot = usbRoot.getCanonicalFile();
                File candidate = new File(canonicalRoot, rel).getCanonicalFile();
                if (!candidate.isFile()) return null;
                String rootPrefix = canonicalRoot.getPath();
                if (!rootPrefix.endsWith(File.separator)) {
                    rootPrefix = rootPrefix + File.separator;
                }
                if (!candidate.getPath().startsWith(rootPrefix)) {
                    return null;
                }
                return candidate;
            } catch (IOException e) {
                return null;
            }
        }
        return resolveVideoFile(evcamVideoDir, trimmed);
    }

    private static boolean isExcludedSystemOrEvcamDir(String relPathLower) {
        return relPathLower.equals("android")
                || relPathLower.startsWith("android/")
                || relPathLower.equals("lost.dir")
                || relPathLower.equals("dcim/evcam_video")
                || relPathLower.startsWith("dcim/evcam_video/")
                || relPathLower.equals("dcim/evcam_photo")
                || relPathLower.startsWith("dcim/evcam_photo/");
    }

    private static boolean looksLikeFactorySentryPath(String relPathLower) {
        return relPathLower.contains("sentry")
                || relPathLower.contains("guard")
                || relPathLower.contains("vstd")
                || relPathLower.contains("sentinel")
                || relPathLower.contains("event")
                || relPathLower.contains("alarm")
                || relPathLower.contains("park")
                || relPathLower.contains("dvr")
                || relPathLower.contains("zeekr");
    }

    /**
     * Non-destructive bounded scan of non-EVCam folders on the USB volume root (top 2 levels)
     * so OpenZeekr's Self-Test and debug bundles can verify Zeekr OS's factory Sentry folder layout.
     */
    public static JsonObject scanUsbTreeSummary(File usbRoot) {
        JsonObject root = new JsonObject();
        boolean mounted = usbRoot != null && usbRoot.isDirectory();
        root.addProperty("usbMounted", mounted);
        if (usbRoot != null) {
            root.addProperty("usbRoot", usbRoot.getName());
        }
        JsonArray foldersArr = new JsonArray();
        if (mounted) {
            List<File> dirs = new ArrayList<>();
            collectSummaryDirs(usbRoot, "", 0, dirs);
            for (File d : dirs) {
                if (foldersArr.size() >= MAX_SUMMARY_FOLDERS) break;
                String rel = relativePath(usbRoot, d);
                File[] children = d.listFiles();
                List<File> vids = new ArrayList<>();
                int subDirs = 0;
                if (children != null) {
                    for (File c : children) {
                        if (c == null) continue;
                        if (c.isDirectory() && !c.getName().startsWith(".")) {
                            subDirs++;
                        } else if (c.isFile() && c.length() > 0L && isSupportedVideoExtension(c.getName())) {
                            vids.add(c);
                        }
                    }
                }
                vids.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                JsonObject fObj = new JsonObject();
                fObj.addProperty("path", rel);
                fObj.addProperty("videoCount", vids.size());
                if (subDirs > 0) {
                    fObj.addProperty("subDirs", subDirs);
                }
                JsonArray samples = new JsonArray();
                int n = Math.min(vids.size(), MAX_SUMMARY_SAMPLES);
                for (int i = 0; i < n; i++) {
                    samples.add(vids.get(i).getName());
                }
                fObj.add("samples", samples);
                foldersArr.add(fObj);
            }
        }
        root.add("folders", foldersArr);
        return root;
    }

    private static void collectSummaryDirs(File dir, String relPrefix, int depth, List<File> out) {
        if (dir == null || depth > 2 || out.size() >= MAX_SUMMARY_FOLDERS) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        java.util.Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File c : children) {
            if (out.size() >= MAX_SUMMARY_FOLDERS) break;
            if (c == null || !c.isDirectory() || c.getName().startsWith(".")) continue;
            String rel = relPrefix.isEmpty() ? c.getName() : (relPrefix + "/" + c.getName());
            String lower = rel.toLowerCase(Locale.ROOT);
            if (isExcludedSystemOrEvcamDir(lower)) continue;
            out.add(c);
            if (depth < 2) {
                collectSummaryDirs(c, rel, depth + 1, out);
            }
        }
    }

    private static String relativePath(File root, File child) {
        String r = root.getAbsolutePath();
        String c = child.getAbsolutePath();
        if (c.startsWith(r)) {
            String sub = c.substring(r.length());
            while (sub.startsWith("/") || sub.startsWith(File.separator)) {
                sub = sub.substring(1);
            }
            return sub.replace('\\', '/');
        }
        return child.getName();
    }

    /**
     * Extracts a local-time epoch second from common dashcam/Sentry filenames
     * ({@code 20261221_143015}, {@code 2026-12-21_14-30-15}, {@code 20261221143015}),
     * returning {@code 0L} if no valid date/time token is present.
     */
    public static long parseTimestampSecFromFileName(String name) {
        if (name == null || name.isEmpty()) return 0L;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(20\\d{2})[-_]?([01]\\d)[-_]?([0-3]\\d)[-_ T]?([0-2]\\d)[-_:]?([0-5]\\d)[-_:]?([0-5]\\d)")
                .matcher(name);
        if (!m.find()) return 0L;
        try {
            int year = Integer.parseInt(m.group(1));
            int month = Integer.parseInt(m.group(2));
            int day = Integer.parseInt(m.group(3));
            int hour = Integer.parseInt(m.group(4));
            int min = Integer.parseInt(m.group(5));
            int sec = Integer.parseInt(m.group(6));
            if (month < 1 || month > 12 || day < 1 || day > 31 || hour > 23) return 0L;
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.setLenient(false);
            cal.set(year, month - 1, day, hour, min, sec);
            cal.set(java.util.Calendar.MILLISECOND, 0);
            return cal.getTimeInMillis() / 1000L;
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private static final class VideoCandidate {
        final File file;
        final String wireRef;
        final String source;
        final long tsSec;
        final boolean sentryHint;
        final boolean locked;
        final long deltaSec;

        VideoCandidate(File file, String wireRef, String source, long tsSec,
                       boolean sentryHint, boolean locked, long deltaSec) {
            this.file = file;
            this.wireRef = wireRef;
            this.source = source;
            this.tsSec = tsSec;
            this.sentryHint = sentryHint;
            this.locked = locked;
            this.deltaSec = deltaSec;
        }
    }

    /**
     * Finds the best matching video clip for a Sentry alert timestamp ({@code eventTimeSec}),
     * prioritizing **Factory Zeekr Sentry** videos on {@code usbRoot} and falling back to
     * {@code evcamVideoDir} ({@code DCIM/EVCam_Video}) only when no factory Sentry clip matches.
     */
    public static String findEventVideoJson(File usbRoot, File evcamVideoDir,
                                            Set<String> lockedNames,
                                            long eventTimeSec, int windowSec,
                                            boolean includeScan,
                                            DurationResolver durationResolver) {
        int clampedWindow = Math.max(30, Math.min(900, windowSec > 0 ? windowSec : 180));
        boolean usbMounted = (usbRoot != null && usbRoot.isDirectory())
                || (evcamVideoDir != null && evcamVideoDir.isDirectory());

        JsonObject root = new JsonObject();
        root.addProperty("usbMounted", usbMounted);
        root.addProperty("found", false);

        if (eventTimeSec > 0L && usbMounted) {
            List<VideoCandidate> factoryHits = new ArrayList<>();
            if (usbRoot != null && usbRoot.isDirectory()) {
                int[] scanned = new int[]{0};
                collectFactoryCandidates(usbRoot, usbRoot, "", 0, eventTimeSec, clampedWindow, scanned, factoryHits);
            }
            VideoCandidate winner = pickBestCandidate(factoryHits, eventTimeSec, clampedWindow, durationResolver);
            List<VideoCandidate> pool = factoryHits;

            if (winner == null && evcamVideoDir != null && evcamVideoDir.isDirectory()) {
                List<VideoCandidate> evcamHits = new ArrayList<>();
                File[] listed = evcamVideoDir.listFiles();
                if (listed != null) {
                    for (File f : listed) {
                        if (f == null || !f.isFile() || f.length() <= 0L) continue;
                        String safe = sanitizeVideoName(f.getName());
                        if (safe.isEmpty()) continue;
                        long parsed = parseTimestampSecFromFileName(safe);
                        long ts = parsed > 0L ? parsed : (f.lastModified() / 1000L);
                        long delta = Math.abs(ts - eventTimeSec);
                        if (delta <= clampedWindow + 300L) {
                            boolean locked = lockedNames != null && lockedNames.contains(safe);
                            evcamHits.add(new VideoCandidate(f, safe, "evcam", ts, false, locked, delta));
                        }
                    }
                }
                winner = pickBestCandidate(evcamHits, eventTimeSec, clampedWindow, durationResolver);
                pool = evcamHits;
            }

            if (winner != null) {
                int durSec = durationResolver != null ? Math.max(0, durationResolver.resolveDurationSec(winner.file)) : 0;
                long clipStartSec = resolveClipStartSec(
                        winner.file.getName(),
                        winner.file.lastModified(),
                        winner.source,
                        durSec);
                long eventOffsetSec = computeEventOffsetSec(eventTimeSec, clipStartSec, durSec);
                root.addProperty("found", true);
                root.addProperty("source", winner.source);
                root.addProperty("name", winner.wireRef);
                root.addProperty("displayName", winner.file.getName());
                root.addProperty("tsSec", winner.tsSec);
                root.addProperty("bytes", winner.file.length());
                root.addProperty("durationSec", durSec);
                root.addProperty("locked", winner.locked);
                root.addProperty("eventPosMs", eventOffsetSec * 1000L);
                root.addProperty("suggestedPosMs", eventOffsetSec * 1000L);

                // Include up to 4 sibling camera files recorded for the same event (e.g. front/rear/left/right).
                JsonArray siblings = new JsonArray();
                File winnerParent = winner.file.getParentFile();
                for (VideoCandidate c : pool) {
                    if (c == winner) continue;
                    if (siblings.size() >= 4) break;
                    if (winnerParent != null && winnerParent.equals(c.file.getParentFile())
                            && Math.abs(c.tsSec - winner.tsSec) <= 15L) {
                        JsonObject sObj = new JsonObject();
                        sObj.addProperty("name", c.wireRef);
                        sObj.addProperty("displayName", c.file.getName());
                        sObj.addProperty("bytes", c.file.length());
                        siblings.add(sObj);
                    }
                }
                if (siblings.size() > 0) {
                    root.add("siblings", siblings);
                }
            }
        }

        if (includeScan || !root.get("found").getAsBoolean()) {
            root.add("scan", scanUsbTreeSummary(usbRoot));
        }
        return root.toString();
    }

    /**
     * Pure helper resolving a video clip's actual recording start timestamp (epoch seconds):
     * <ul>
     *   <li><b>Factory Zeekr Sentry</b> ({@code source == "factory_sentry"}): Zeekr OS names
     *       {@code DVR/APARK/.../*_alert_360.mp4} after the <i>event trigger time</i> (~60 s pre-roll
     *       + ~60 s post-roll). When {@code lastModifiedMs} looks like the live recording end time
     *       ({@code [nameTs + 15s, nameTs + dur + 30s]}), uses {@code lastModSec - durationSec};
     *       otherwise falls back to {@code nameTs - min(60, durationSec / 2)}.</li>
     *   <li><b>EVCam continuous recording</b> ({@code source == "evcam"}): filename timestamp is
     *       anchored at clip start.</li>
     * </ul>
     */
    static long resolveClipStartSec(String fileName, long lastModifiedMs, String source, int durationSec) {
        long nameTs = parseTimestampSecFromFileName(fileName);
        long lastModSec = lastModifiedMs > 0L ? (lastModifiedMs / 1000L) : 0L;
        if ("factory_sentry".equals(source)) {
            if (nameTs > 0L && durationSec > 0) {
                if (lastModSec >= nameTs + 15L && lastModSec <= nameTs + durationSec + 30L) {
                    long fromMtime = Math.max(0L, lastModSec - durationSec);
                    return Math.min(fromMtime, nameTs);
                }
                long preRollSec = Math.min(60L, Math.max(1L, durationSec / 2L));
                return Math.max(0L, nameTs - preRollSec);
            }
            if (nameTs > 0L) {
                return Math.max(0L, nameTs - 60L);
            }
            return durationSec > 0 ? Math.max(0L, lastModSec - durationSec) : lastModSec;
        }
        if (nameTs > 0L) {
            return nameTs;
        }
        return durationSec > 0 ? Math.max(0L, lastModSec - durationSec) : lastModSec;
    }

    /** Pure helper clamping the event offset within {@code [0, durationSec]}. */
    static long computeEventOffsetSec(long eventTimeSec, long clipStartSec, int durationSec) {
        long offset = Math.max(0L, eventTimeSec - clipStartSec);
        if (durationSec > 0 && offset > durationSec) {
            return durationSec;
        }
        return offset;
    }

    private static void collectFactoryCandidates(File usbRoot, File dir, String relPrefix, int depth,
                                                 long eventTimeSec, int windowSec, int[] scanned,
                                                 List<VideoCandidate> out) {
        if (dir == null || depth > MAX_SCAN_DEPTH || scanned[0] >= MAX_SCAN_VIDEOS) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (scanned[0] >= MAX_SCAN_VIDEOS) break;
            if (c == null || c.getName().startsWith(".")) continue;
            String rel = relPrefix.isEmpty() ? c.getName() : (relPrefix + "/" + c.getName());
            String lower = rel.toLowerCase(Locale.ROOT);
            if (c.isDirectory()) {
                if (isExcludedSystemOrEvcamDir(lower)) continue;
                collectFactoryCandidates(usbRoot, c, rel, depth + 1, eventTimeSec, windowSec, scanned, out);
            } else if (c.isFile() && c.length() > 0L && isSupportedVideoExtension(c.getName())) {
                scanned[0]++;
                String wire = USB_PATH_PREFIX + rel;
                if (sanitizeUsbRelPath(wire).isEmpty()) continue;
                long parsed = parseTimestampSecFromFileName(c.getName());
                long ts = parsed > 0L ? parsed : (c.lastModified() / 1000L);
                long delta = Math.abs(ts - eventTimeSec);
                if (delta <= windowSec + 300L) {
                    out.add(new VideoCandidate(
                            c, wire, "factory_sentry", ts,
                            looksLikeFactorySentryPath(lower), true, delta));
                }
            }
        }
    }

    private static VideoCandidate pickBestCandidate(List<VideoCandidate> candidates,
                                                    long eventTimeSec, int windowSec,
                                                    DurationResolver durationResolver) {
        if (candidates == null || candidates.isEmpty()) return null;
        VideoCandidate best = null;
        long bestScore = Long.MAX_VALUE;
        for (VideoCandidate c : candidates) {
            int durSec = durationResolver != null ? Math.max(0, durationResolver.resolveDurationSec(c.file)) : 0;
            long startSec = resolveClipStartSec(c.file.getName(), c.file.lastModified(), c.source, durSec);
            long endSec = startSec + (durSec > 0 ? durSec : 120L);
            long distSec;
            if (eventTimeSec >= startSec - 10L && eventTimeSec <= endSec + 10L) {
                distSec = 0L;
            } else {
                distSec = Math.min(Math.abs(eventTimeSec - startSec), Math.abs(eventTimeSec - endSec));
            }
            if (distSec > windowSec) continue;
            // Lower score wins: prioritize covering clips, factory Sentry paths, and locked clips.
            long anchorSec = "factory_sentry".equals(c.source) ? c.tsSec : startSec;
            long score = distSec * 10L
                    + (c.sentryHint ? 0L : 25L)
                    + (c.locked ? 0L : 15L)
                    + Math.min(9L, Math.abs(eventTimeSec - anchorSec) / 10L);
            if (score < bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }
}
