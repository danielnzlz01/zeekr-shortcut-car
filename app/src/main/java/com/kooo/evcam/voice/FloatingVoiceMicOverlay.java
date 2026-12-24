package com.kooo.evcam.voice;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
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
 * Toggleable (default OFF) draggable floating microphone pill on the car touchscreen.
 *
 * <p>Tapping the pill sends a lightweight {@code voice_trigger} event over the already-open
 * Classic Bluetooth RFCOMM event stream ({@link CarBtBridgeServer}) so OpenZeekr's Jarvis voice
 * assistant immediately starts listening on the phone (zero head-unit mic permission required).</p>
 */
public final class FloatingVoiceMicOverlay implements ScreenState.Listener {

    private static final String PREFS_NAME = "jarvis_mic_overlay";
    private static final String KEY_X = "pos_x";
    private static final String KEY_Y = "pos_y";
    private static final long TRIGGER_DEBOUNCE_MS = 1_500L;

    private static final FloatingVoiceMicOverlay INSTANCE = new FloatingVoiceMicOverlay();

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private WindowManager wm;
    private MicPillView view;
    private WindowManager.LayoutParams lp;
    private boolean screenListenerRegistered;
    private long lastTriggerMs;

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
        main.post(this::hideInternal);
    }

    private void showInternal() {
        if (app == null || view != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(app)) {
            return;
        }
        wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        int sizePx = dp(app, 58);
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

    private void onPillTapped() {
        long now = System.currentTimeMillis();
        if (now - lastTriggerMs < TRIGGER_DEBOUNCE_MS) {
            return;
        }
        lastTriggerMs = now;
        if (view != null) {
            view.pulse();
        }
        final Context ctx = app;
        final long tsSec = now / 1000L;
        Thread t = new Thread(() -> {
            boolean sent = CarBtBridgeServer.broadcastEvent("voice_trigger", tsSec);
            if (sent) {
                BlackBox.note("Jarvis car mic pill: sent voice_trigger to phone over BT");
            } else if (ctx != null) {
                main.post(() -> Toast.makeText(
                        ctx,
                        "Connect phone Bluetooth to trigger Jarvis",
                        Toast.LENGTH_SHORT).show());
            }
        }, "JarvisCarMicTrigger");
        t.setDaemon(true);
        t.start();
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

    /** Crisp translucent dark circular pill with drawn microphone glyph and tap pulse. */
    private static final class MicPillView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint micPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final RectF capsuleRect = new RectF();
        private boolean pulsing;

        MicPillView(Context context) {
            super(context);
            bgPaint.setColor(Color.argb(215, 18, 24, 38));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(context, 2f));
            ringPaint.setColor(Color.rgb(79, 172, 254));
            micPaint.setColor(Color.WHITE);
            micPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        void pulse() {
            pulsing = true;
            invalidate();
            postDelayed(() -> {
                pulsing = false;
                invalidate();
            }, 650L);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = Math.min(cx, cy) - ringPaint.getStrokeWidth();

            bgPaint.setColor(pulsing ? Color.argb(235, 29, 98, 178) : Color.argb(215, 18, 24, 38));
            canvas.drawCircle(cx, cy, r, bgPaint);
            canvas.drawCircle(cx, cy, r, ringPaint);

            // Microphone capsule
            float capW = r * 0.34f;
            float capH = r * 0.54f;
            capsuleRect.set(cx - capW, cy - capH * 0.78f, cx + capW, cy + capH * 0.35f);
            micPaint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(capsuleRect, capW, capW, micPaint);

            // Microphone cradle arc + stem
            micPaint.setStyle(Paint.Style.STROKE);
            micPaint.setStrokeWidth(Math.max(2f, r * 0.11f));
            float arcR = capW * 1.6f;
            arcRect.set(cx - arcR, cy - arcR * 0.45f, cx + arcR, cy + arcR * 0.85f);
            canvas.drawArc(arcRect, 10f, 160f, false, micPaint);

            float stemTop = arcRect.bottom;
            float stemBot = stemTop + r * 0.24f;
            canvas.drawLine(cx, stemTop, cx, stemBot, micPaint);
            canvas.drawLine(cx - capW * 0.9f, stemBot, cx + capW * 0.9f, stemBot, micPaint);
        }
    }
}
