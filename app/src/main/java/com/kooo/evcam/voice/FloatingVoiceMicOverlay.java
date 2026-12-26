package com.kooo.evcam.voice;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.alarm.CarBtBridgeServer;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;

/**
 * Toggleable (default OFF) draggable floating Jarvis microphone pill on the car touchscreen.
 *
 * <p>Headless Car-Mic Flow (works even when the phone is locked or in a pocket on Android 14-17):
 * <ol>
 *   <li>Tap pill -&gt; pill stays glowing bright blue while {@link CarVoiceRecorder} captures your
 *       command directly from the Zeekr 7X ceiling microphone (auto-stops on silence, or tap again
 *       to stop early).</li>
 *   <li>Pill shifts to violet ("Thinking") -&gt; stages the 16 kHz mono WAV clip in
 *       {@link CarBtBridgeServer} and pushes {@code voice_audio_ready} over BT to OpenZeekr.</li>
 *   <li>OpenZeekr's background {@code CarBtEventService} fetches the WAV, runs Gemini + tools +
 *       TTS reply over car Bluetooth audio, and pushes {@code voice_state} updates back to the pill
 *       (including automatic amber {@code CONFIRMING} listen for trunk confirmation).</li>
 * </ol></p>
 */
public final class FloatingVoiceMicOverlay implements ScreenState.Listener {

    public enum PillState {
        IDLE,
        LISTENING,
        THINKING,
        CONFIRMING,
        SPEAKING
    }

    private static final String PREFS_NAME = "jarvis_mic_overlay";
    private static final String KEY_X = "pos_x";
    private static final String KEY_Y = "pos_y";
    private static final long TRIGGER_DEBOUNCE_MS = 500L;
    private static final long THINKING_TIMEOUT_MS = 35_000L;

    private static final FloatingVoiceMicOverlay INSTANCE = new FloatingVoiceMicOverlay();

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private WindowManager wm;
    private MicPillView view;
    private WindowManager.LayoutParams lp;
    private boolean screenListenerRegistered;
    private long lastTapMs;
    private volatile PillState pillState = PillState.IDLE;
    private volatile CarVoiceRecorder activeRecorder;
    private final Runnable thinkingTimeoutTask = () -> {
        if (pillState == PillState.THINKING || pillState == PillState.SPEAKING) {
            setStateOnMain(PillState.IDLE);
        }
    };

    private FloatingVoiceMicOverlay() {
    }

    /** Starts or hides the floating mic pill according to {@link AppConfig#isVoiceMicOverlayEnabled()}. */
    public static void syncWithConfig(Context context) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        boolean enabled = new AppConfig(appCtx).isVoiceMicOverlayEnabled();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            if (enabled) {
                INSTANCE.ensureScreenListener();
                if (!ScreenState.dark()) {
                    INSTANCE.showInternal();
                }
            } else {
                INSTANCE.removeScreenListener();
                INSTANCE.hideInternal();
            }
        });
    }

    /** Updates the persisted setting and immediately shows/hides the floating mic pill. */
    public static void setEnabled(Context context, boolean enabled) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        new AppConfig(appCtx).setVoiceMicOverlayEnabled(enabled);
        syncWithConfig(appCtx);
    }

    /** Repaints the pill ring immediately when OpenZeekr's BT event stream connects or disconnects. */
    public static void notifyConnectionChanged() {
        INSTANCE.main.post(() -> {
            if (INSTANCE.view != null) {
                INSTANCE.view.invalidate();
            }
        });
    }

    /**
     * Applies a remote Jarvis state update pushed from OpenZeekr over BT ({@code voice_state}):
     * updates the pill color, shows a concise non-blocking Toast caption when provided, and
     * automatically opens a follow-up confirmation listen when {@code expectConfirm} is true.
     */
    public static void applyRemoteState(Context context, String stateRaw, String caption, boolean expectConfirm) {
        Context appCtx = context != null ? context.getApplicationContext() : INSTANCE.app;
        INSTANCE.main.post(() -> {
            if (appCtx != null && INSTANCE.app == null) {
                INSTANCE.app = appCtx;
            }
            String st = stateRaw == null ? "idle" : stateRaw.trim().toLowerCase(java.util.Locale.US);
            if (caption != null && !caption.trim().isEmpty() && INSTANCE.app != null) {
                String clean = caption.trim();
                String toastText = ("speaking".equals(st) && !clean.toLowerCase(java.util.Locale.US).startsWith("jarvis"))
                        ? ("Jarvis: " + clean)
                        : clean;
                Toast.makeText(INSTANCE.app, toastText, Toast.LENGTH_LONG).show();
            }
            if (expectConfirm || "confirming".equals(st)) {
                INSTANCE.setStateOnMain(PillState.CONFIRMING);
                INSTANCE.startCarRecording(true, 6_000L);
                return;
            }
            switch (st) {
                case "thinking":
                    INSTANCE.setStateOnMain(PillState.THINKING);
                    INSTANCE.armThinkingTimeout();
                    break;
                case "speaking":
                    INSTANCE.setStateOnMain(PillState.SPEAKING);
                    INSTANCE.armThinkingTimeout();
                    break;
                case "error":
                case "idle":
                case "done":
                default:
                    INSTANCE.main.removeCallbacks(INSTANCE.thinkingTimeoutTask);
                    INSTANCE.setStateOnMain(PillState.IDLE);
                    break;
            }
        });
    }

    private void ensureScreenListener() {
        if (!screenListenerRegistered) {
            ScreenState.addListener(this);
            screenListenerRegistered = true;
        }
    }

    private void removeScreenListener() {
        if (screenListenerRegistered) {
            ScreenState.removeListener(this);
            screenListenerRegistered = false;
        }
    }

    @Override
    public void onScreenOn() {
        main.post(() -> {
            if (app != null && new AppConfig(app).isVoiceMicOverlayEnabled()) {
                showInternal();
            }
        });
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            CarVoiceRecorder rec = activeRecorder;
            if (rec != null) rec.stopEarly();
            setStateOnMain(PillState.IDLE);
            hideInternal();
        });
    }

    private void showInternal() {
        if (app == null || view != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(app)) {
            return;
        }
        wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        int sizePx = dp(app, 54);
        SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int savedX = sp.getInt(KEY_X, dp(app, 36));
        int savedY = sp.getInt(KEY_Y, dp(app, 220));

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp = new WindowManager.LayoutParams(
                sizePx,
                sizePx,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = savedX;
        lp.y = savedY;

        MicPillView pill = new MicPillView(app);
        pill.setState(pillState);
        pill.setOnTouchListener(new DragOrTapListener());
        try {
            wm.addView(pill, lp);
            view = pill;
        } catch (Throwable ignored) {
            view = null;
        }
    }

    private void hideInternal() {
        if (view != null && wm != null) {
            try {
                wm.removeView(view);
            } catch (Throwable ignored) {
            }
        }
        view = null;
    }

    private void setStateOnMain(PillState next) {
        pillState = next;
        if (view != null) {
            view.setState(next);
        }
    }

    private void armThinkingTimeout() {
        main.removeCallbacks(thinkingTimeoutTask);
        main.postDelayed(thinkingTimeoutTask, THINKING_TIMEOUT_MS);
    }

    private void onPillTapped() {
        long now = System.currentTimeMillis();
        if (now - lastTapMs < TRIGGER_DEBOUNCE_MS) {
            return;
        }
        lastTapMs = now;

        // Second tap while listening stops recording immediately and sends audio to Jarvis
        if (pillState == PillState.LISTENING || pillState == PillState.CONFIRMING) {
            CarVoiceRecorder rec = activeRecorder;
            if (rec != null) {
                rec.stopEarly();
            }
            return;
        }
        if (pillState == PillState.THINKING) {
            return;
        }
        if (!CarBtBridgeServer.hasEventClient()) {
            if (app != null) {
                Toast.makeText(app, "Open OpenZeekr on phone (BT) to trigger Jarvis", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        startCarRecording(false, 9_500L);
    }

    private void startCarRecording(boolean isConfirm, long maxMs) {
        final Context ctx = app;
        if (ctx == null) return;
        setStateOnMain(isConfirm ? PillState.CONFIRMING : PillState.LISTENING);
        final CarVoiceRecorder recorder = new CarVoiceRecorder();
        activeRecorder = recorder;

        Thread t = new Thread(() -> {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            AudioFocusRequest focusReq = requestCarAudioFocus(am);
            CarVoiceRecorder.ClipResult clip = null;
            try {
                clip = recorder.recordCommand(ctx, maxMs);
            } finally {
                abandonCarAudioFocus(am, focusReq);
                if (activeRecorder == recorder) {
                    activeRecorder = null;
                }
            }

            if (clip == null || clip.wavBytes == null || clip.wavBytes.length <= 44) {
                BlackBox.note("Jarvis car mic: capture failed or empty audio");
                main.post(() -> {
                    setStateOnMain(PillState.IDLE);
                    Toast.makeText(ctx, "Jarvis couldn't hear the car mic", Toast.LENGTH_SHORT).show();
                });
                return;
            }
            if (!clip.speechDetected && !isConfirm && clip.peakRms < 35) {
                BlackBox.note("Jarvis car mic: no speech detected (peakRms=" + clip.peakRms + ", src=" + clip.source + ")");
                main.post(() -> {
                    setStateOnMain(PillState.IDLE);
                    Toast.makeText(ctx, "Jarvis didn't hear anything", Toast.LENGTH_SHORT).show();
                });
                return;
            }

            long clipId = CarBtBridgeServer.stageVoiceAudioClip(clip.wavBytes, isConfirm);
            main.post(() -> {
                setStateOnMain(PillState.THINKING);
                armThinkingTimeout();
            });
            boolean sent = CarBtBridgeServer.broadcastEvent("voice_audio_ready", clipId);
            if (sent) {
                BlackBox.note("Jarvis car mic: staged clip #" + clipId + " ("
                        + (clip.wavBytes.length / 1024) + " KB, " + clip.durationMs
                        + " ms, peak=" + clip.peakRms + ", src=" + clip.source
                        + (isConfirm ? ", confirm" : "") + ") -> notified phone");
            } else {
                BlackBox.note("Jarvis car mic: failed sending voice_audio_ready (BT event disconnected)");
                main.post(() -> {
                    main.removeCallbacks(thinkingTimeoutTask);
                    setStateOnMain(PillState.IDLE);
                    Toast.makeText(ctx, "Open OpenZeekr on phone (BT) to trigger Jarvis", Toast.LENGTH_SHORT).show();
                });
            }
        }, "JarvisCarMicCapture");
        t.setDaemon(true);
        t.start();
    }

    private static AudioFocusRequest requestCarAudioFocus(AudioManager am) {
        if (am == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setOnAudioFocusChangeListener(change -> { })
                        .build();
                am.requestAudioFocus(req);
                return req;
            } else {
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void abandonCarAudioFocus(AudioManager am, AudioFocusRequest req) {
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                am.abandonAudioFocusRequest(req);
            } else {
                am.abandonAudioFocus(null);
            }
        } catch (Throwable ignored) {
        }
    }

    private final class DragOrTapListener implements View.OnTouchListener {
        private int initX;
        private int initY;
        private float downRawX;
        private float downRawY;
        private boolean moved;

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            if (lp == null || wm == null) return false;
            int slop = dp(v.getContext(), 10);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    initX = lp.x;
                    initY = lp.y;
                    downRawX = ev.getRawX();
                    downRawY = ev.getRawY();
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int dx = Math.round(ev.getRawX() - downRawX);
                    int dy = Math.round(ev.getRawY() - downRawY);
                    if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        moved = true;
                    }
                    if (moved) {
                        lp.x = Math.max(0, initX + dx);
                        lp.y = Math.max(0, initY + dy);
                        try {
                            wm.updateViewLayout(v, lp);
                        } catch (Throwable ignored) {
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (moved && app != null) {
                        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putInt(KEY_X, lp.x)
                                .putInt(KEY_Y, lp.y)
                                .apply();
                    } else if (!moved) {
                        onPillTapped();
                    }
                    return true;
                default:
                    return false;
            }
        }
    }

    private static int dp(Context ctx, float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics()));
    }

    /**
     * Sleek dark-glass circular pill with Material-proportioned tall microphone glyph, signature
     * 4-point AI sparkle accent, live BT gradient ring, and persistent state glow:
     * solid bright blue while LISTENING, violet while THINKING, amber while CONFIRMING, cyan while SPEAKING.
     */
    private static final class MicPillView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint micPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sparklePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final RectF capsuleRect = new RectF();
        private final Path sparklePath = new Path();
        private SweepGradient connectedRingShader;
        private PillState state = PillState.IDLE;

        MicPillView(Context context) {
            super(context);
            bgPaint.setColor(Color.argb(220, 19, 23, 34));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(context, 1.8f));
            micPaint.setColor(Color.rgb(244, 247, 252));
            micPaint.setStrokeCap(Paint.Cap.ROUND);
            sparklePaint.setStyle(Paint.Style.FILL);
        }

        void setState(PillState s) {
            this.state = s == null ? PillState.IDLE : s;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            connectedRingShader = new SweepGradient(
                    w * 0.5f,
                    h * 0.5f,
                    new int[]{
                            Color.argb(215, 95, 168, 255),
                            Color.argb(215, 155, 123, 255),
                            Color.argb(215, 78, 211, 230),
                            Color.argb(215, 95, 168, 255)
                    },
                    null);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = Math.min(cx, cy) - ringPaint.getStrokeWidth();
            boolean btLive = CarBtBridgeServer.hasEventClient();

            int fillColor;
            switch (state) {
                case LISTENING:
                    fillColor = Color.argb(242, 37, 99, 235); // Bright vibrant blue while actively recording!
                    break;
                case THINKING:
                    fillColor = Color.argb(238, 109, 40, 217); // Deep AI violet while Gemini thinks
                    break;
                case CONFIRMING:
                    fillColor = Color.argb(242, 217, 119, 6); // Warm amber while awaiting "Sí / Yes"
                    break;
                case SPEAKING:
                    fillColor = Color.argb(235, 13, 148, 136); // Crisp teal while Jarvis replies
                    break;
                case IDLE:
                default:
                    fillColor = Color.argb(220, 19, 23, 34);
                    break;
            }
            bgPaint.setColor(fillColor);
            canvas.drawCircle(cx, cy, r, bgPaint);

            if (state == PillState.LISTENING) {
                ringPaint.setShader(null);
                ringPaint.setColor(Color.rgb(147, 197, 253));
            } else if (state == PillState.CONFIRMING) {
                ringPaint.setShader(null);
                ringPaint.setColor(Color.rgb(253, 224, 71));
            } else if (btLive || state != PillState.IDLE) {
                ringPaint.setShader(connectedRingShader);
                ringPaint.setColor(Color.WHITE);
            } else {
                ringPaint.setShader(null);
                ringPaint.setColor(Color.argb(115, 130, 142, 162));
            }
            canvas.drawCircle(cx, cy, r, ringPaint);

            // Tall, crisp Material-style microphone proportions (matches AA's dock mic)
            float s = r * 0.62f;
            float capHalfW = s * 0.245f;
            float capTop = cy - s * 0.72f;
            float capBot = cy + s * 0.14f;
            capsuleRect.set(cx - capHalfW, capTop, cx + capHalfW, capBot);
            micPaint.setStyle(Paint.Style.FILL);
            micPaint.setAlpha(btLive || state != PillState.IDLE ? 250 : 205);
            canvas.drawRoundRect(capsuleRect, capHalfW, capHalfW, micPaint);

            // Tight 180-degree semicircular U-cradle
            float strokeW = Math.max(2f, s * 0.14f);
            micPaint.setStyle(Paint.Style.STROKE);
            micPaint.setStrokeWidth(strokeW);
            float arcR = s * 0.47f;
            float arcCenterY = capBot - capHalfW;
            arcRect.set(cx - arcR, arcCenterY - arcR, cx + arcR, arcCenterY + arcR);
            canvas.drawArc(arcRect, 0f, 180f, false, micPaint);

            // Clean short stem
            float stemTop = arcRect.bottom;
            float stemBot = stemTop + s * 0.24f;
            canvas.drawLine(cx, stemTop, cx, stemBot, micPaint);

            // Signature 4-point Gemini/Jarvis AI sparkle at top-right of capsule
            float sx = cx + s * 0.52f;
            float sy = cy - s * 0.54f;
            float sr = s * 0.24f;
            float inner = sr * 0.24f;
            sparklePath.reset();
            sparklePath.moveTo(sx, sy - sr);
            sparklePath.quadTo(sx + inner * 0.55f, sy - inner * 0.55f, sx + sr, sy);
            sparklePath.quadTo(sx + inner * 0.55f, sy + inner * 0.55f, sx, sy + sr);
            sparklePath.quadTo(sx - inner * 0.55f, sy + inner * 0.55f, sx - sr, sy);
            sparklePath.quadTo(sx - inner * 0.55f, sy - inner * 0.55f, sx, sy - sr);
            sparklePath.close();
            sparklePaint.setColor(state == PillState.LISTENING || state == PillState.THINKING
                    ? Color.WHITE
                    : btLive ? Color.rgb(124, 196, 255) : Color.argb(150, 148, 163, 184));
            canvas.drawPath(sparklePath, sparklePaint);
        }
    }
}
