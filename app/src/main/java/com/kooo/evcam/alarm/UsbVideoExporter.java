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
}
