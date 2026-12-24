package com.kooo.evcam.telemetry;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Strictly read-only diagnostic probe for ECARX / {@code setting_zeekr} ultrasonic parking sensor
 * (PDC / PAS / radar obstacle distance & alarm) properties.
 *
 * <p>Because Zeekr 7X idles PDC sensors once parked in {@code P}, {@link #onGearObserved}
 * automatically captures a read-only background snapshot while in {@code R} (at +1.5 s and +4.0 s
 * after shifting into Reverse) so a single Debug Bundle uploaded calmly in {@code P} includes BOTH
 * the live {@code P} values and the active {@code R}-gear sensor values.</p>
 */
public final class RearProximityProbe {

    private static final String[] ECARX_CLASSES = {
            "com.ecarx.xui.adaptapi.car.vehicle.IPas",
            "com.ecarx.xui.adaptapi.car.sensor.ISensor",
            "com.ecarx.xui.adaptapi.car.vehicle.IVehicle",
            "com.ecarx.xui.adaptapi.car.vehicle.IBcm",
            "com.ecarx.xui.adaptapi.car.vehicle.IAdas",
            "com.ecarx.xui.adaptapi.car.vehicle.ISafety",
    };

    private static final int[] PROBE_ZONES = {
            0x0, 0x1, 0x2, 0x4, 0x8, 0x10, 0x20, 0x40, 0x80,
            0x100, 0x200, 0x400, 0x800, 0x1000, 0x2000, 0x4000, 0x8000
    };

    private static final int MAX_FIELDS_REPORTED = 120;
    private static final int MAX_SETTING_FIELDS_REPORTED = 80;
    private static final long REVERSE_MIN_GAP_MS = 2_000L;

    private static final Object LOCK = new Object();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RearProximityProbe");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile String lastGear = "";
    private static volatile long lastReverseCaptureElapsedMs = 0L;
    private static volatile String lastReverseSnapshot = null;
    private static volatile String lastReverseCapturedWallTime = null;
    private static Runnable pendingEarlyCapture;
    private static Runnable pendingLateCapture;

    private RearProximityProbe() {
    }

    /**
     * Observes gear transitions from {@code Telemetry}. Whenever the car enters {@code R},
     * schedules read-only background captures at +1.5 s and +4.0 s while still in {@code R}.
     */
    public static void onGearObserved(Context context, String gear) {
        if (context == null) {
            return;
        }
        String norm = gear == null ? "" : gear.trim().toUpperCase(Locale.US);
        String prev = lastGear;
        lastGear = norm;
        if (!"R".equals(norm)) {
            cancelPendingReverseCaptures();
            return;
        }
        if ("R".equals(prev)) {
            return;
        }
        Context app = context.getApplicationContext();
        cancelPendingReverseCaptures();
        Runnable early = () -> triggerReverseCapture(app, "R+1.5s");
        Runnable late = () -> triggerReverseCapture(app, "R+4.0s");
        synchronized (LOCK) {
            pendingEarlyCapture = early;
            pendingLateCapture = late;
        }
        MAIN.postDelayed(early, 1_500L);
        MAIN.postDelayed(late, 4_000L);
    }

    private static void cancelPendingReverseCaptures() {
        synchronized (LOCK) {
            if (pendingEarlyCapture != null) {
                MAIN.removeCallbacks(pendingEarlyCapture);
                pendingEarlyCapture = null;
            }
            if (pendingLateCapture != null) {
                MAIN.removeCallbacks(pendingLateCapture);
                pendingLateCapture = null;
            }
        }
    }

    private static void triggerReverseCapture(Context app, String tag) {
        if (!"R".equals(lastGear)) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (nowElapsed - lastReverseCaptureElapsedMs < REVERSE_MIN_GAP_MS) {
            return;
        }
        lastReverseCaptureElapsedMs = nowElapsed;
        WORKER.execute(() -> {
            if (!"R".equals(lastGear)) {
                return;
            }
            try {
                String snap = collect(app, Telemetry.get().carAccess());
                String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                lastReverseCapturedWallTime = ts + " (" + tag + ")";
                lastReverseSnapshot = snap;
            } catch (Throwable ignored) {
            }
        });
    }

    /** Returns true if a constant or property name likely relates to parking radar / proximity. */
    static boolean matchesProximityName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return false;
        }
        String u = rawName.toUpperCase(Locale.US);
        // Exclude unrelated constants that happen to contain substrings like PAS / WARN / REAR / DIST
        if (u.contains("PASSENGER")
                || u.contains("PASSWORD")
                || u.contains("BYPASS")
                || u.contains("SEAT_BACK")
                || u.contains("BACKLIGHT")
                || u.contains("DOOROPEN")
                || u.contains("BELT")
                || u.contains("TPMS")
                || u.contains("TIRE")
                || u.contains("WIPER")
                || u.contains("MEDIA")
                || u.contains("RADIO")) {
            return false;
        }
        return u.contains("PDC")
                || u.contains("RADAR")
                || u.contains("SONAR")
                || u.contains("OBSTACLE")
                || u.contains("PROX")
                || u.contains("ULTRASONIC")
                || u.contains("_PAS_")
                || u.startsWith("PAS_")
                || u.endsWith("_PAS")
                || u.contains("_USS_")
                || u.startsWith("USS_")
                || u.contains("_APA_")
                || u.contains("_AVM_")
                || u.contains("_RDR_")
                || u.contains("PARK_DIST")
                || u.contains("REAR_DIST")
                || u.contains("DIST_REAR")
                || u.contains("DISTANCE_ZONE")
                || u.contains("OBJ_DIST")
                || u.contains("PARK_WARN")
                || u.contains("PAS_ALRM")
                || u.contains("PDC_ALRM");
    }

    static boolean isDistanceLikeName(String rawName) {
        if (rawName == null) {
            return false;
        }
        String u = rawName.toUpperCase(Locale.US);
        return u.contains("DIST")
                || u.contains("OBSTACLE")
                || u.contains("RADAR")
                || u.contains("SONAR")
                || u.contains("PDC")
                || u.contains("USS")
                || u.contains("PAS")
                || u.contains("ALRM")
                || u.contains("ZONE")
                || u.contains("REAR")
                || u.contains("BACK");
    }

    static boolean isPlaceholderValue(Integer v) {
        return v == null || v == -1 || v == 255 || v == 254 || v == 253 || v == -65535;
    }

    static String hex(int v) {
        return String.format(Locale.US, "0x%08X", v);
    }

    /** Formats a live snapshot plus the most recent automatic Reverse-gear ({@code R}) snapshot. */
    public static String collectWithReverseHistory(Context context, CarAccess access) {
        StringBuilder sb = new StringBuilder();
        String curGear = "";
        try {
            Readings r = Telemetry.get().readings();
            if (r != null && r.text(Signal.GEAR) != null) {
                curGear = r.text(Signal.GEAR);
            }
        } catch (Throwable ignored) {
        }
        sb.append("  --- Live Snapshot (gear=").append(curGear.isEmpty() ? "?" : curGear).append(") ---\n");
        sb.append(collect(context, access));

        String revSnap = lastReverseSnapshot;
        String revTime = lastReverseCapturedWallTime;
        if (revSnap != null) {
            sb.append("  --- Last Reverse-Gear (R) Snapshot @ ").append(revTime).append(" ---\n");
            sb.append(revSnap);
        } else {
            sb.append("  --- Last Reverse-Gear (R) Snapshot: none captured yet (shift into R for >=2s) ---\n");
        }
        return sb.toString();
    }

    /**
     * Collects a read-only English summary of ECARX and {@code setting_zeekr} proximity constants
     * and their live readbacks. Never throws.
     */
    public static String collect(Context context, CarAccess access) {
        StringBuilder sb = new StringBuilder();
        try {
            appendEcarxProbe(sb, access);
        } catch (Throwable t) {
            sb.append("  ECARX probe error: ").append(t.getClass().getSimpleName())
                    .append(": ").append(t.getMessage()).append('\n');
        }
        try {
            appendSettingZeekrProbe(sb, context);
        } catch (Throwable t) {
            sb.append("  setting_zeekr probe error: ").append(t.getClass().getSimpleName())
                    .append(": ").append(t.getMessage()).append('\n');
        }
        return sb.toString();
    }

    private static void appendEcarxProbe(StringBuilder sb, CarAccess access) {
        Map<String, Integer> found = new TreeMap<>();
        List<String> presentClasses = new ArrayList<>();
        for (String fqcn : ECARX_CLASSES) {
            try {
                Class<?> cls = Class.forName(fqcn);
                String simple = cls.getSimpleName();
                presentClasses.add(simple);
                for (Field f : cls.getFields()) {
                    int mods = f.getModifiers();
                    if (!Modifier.isStatic(mods) || !Modifier.isPublic(mods) || f.getType() != int.class) {
                        continue;
                    }
                    String name = f.getName();
                    if (!matchesProximityName(name)) {
                        continue;
                    }
                    try {
                        found.put(simple + "." + name, f.getInt(null));
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        sb.append("  ECARX classes available: ").append(presentClasses.size())
                .append("/").append(ECARX_CLASSES.length)
                .append(" ").append(presentClasses)
                .append(", matched constants: ").append(found.size()).append('\n');
        if (found.isEmpty()) {
            return;
        }
        int allZone = CarNames.zone(CarNames.ALL);
        int shown = 0;
        for (Map.Entry<String, Integer> e : found.entrySet()) {
            if (shown >= MAX_FIELDS_REPORTED) {
                sb.append("  ... (").append(found.size() - shown).append(" more omitted)\n");
                break;
            }
            shown++;
            String fullName = e.getKey();
            int id = e.getValue();
            sb.append("  ").append(fullName).append(" = ").append(hex(id));
            if (access != null) {
                List<String> readings = new ArrayList<>();
                if (fullName.startsWith("ISensor.") && (id & 0xFF) == 0) {
                    Float sf = safeSensor(access, id);
                    if (sf != null) {
                        readings.add("sensorVal=" + sf);
                    }
                    Integer se = safeSensorEvent(access, id);
                    if (se != null) {
                        readings.add("sensorEvt=" + se + "(" + hex(se) + ")");
                    }
                } else if (isFunctionLike(fullName, id)) {
                    readings.addAll(probeFunctionZones(access, fullName, id, allZone));
                }
                if (!readings.isEmpty()) {
                    sb.append("  ").append(readings);
                }
            }
            sb.append('\n');
        }
    }

    private static boolean isFunctionLike(String fullName, int id) {
        return (fullName.contains("_FUNC_") || fullName.startsWith("IPas.")) && (id & 0xFF) == 0;
    }

    private static List<String> probeFunctionZones(CarAccess access, String fullName, int id, int allZone) {
        List<String> out = new ArrayList<>();
        Integer plain = safeReadPlain(access, id);
        if (plain != null) {
            out.add("plain=" + plain + "(" + hex(plain) + ")");
        }
        Integer allVal = safeReadZone(access, id, allZone);
        if (allVal != null && !allVal.equals(plain)) {
            out.add("all=" + allVal + "(" + hex(allVal) + ")");
        }
        if (isDistanceLikeName(fullName)) {
            int zoneHits = 0;
            for (int z : PROBE_ZONES) {
                if (z == 0 || z == allZone) {
                    continue;
                }
                Integer v = safeReadZone(access, id, z);
                if (!isPlaceholderValue(v)) {
                    out.add("z" + Integer.toHexString(z) + "=" + v);
                    zoneHits++;
                    if (zoneHits >= 8) {
                        break;
                    }
                }
            }
        }
        return out;
    }

    private static Integer safeReadPlain(CarAccess access, int id) {
        try {
            return access.read(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer safeReadZone(CarAccess access, int id, int zone) {
        try {
            return access.read(id, zone);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Float safeSensor(CarAccess access, int id) {
        try {
            return access.sensor(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer safeSensorEvent(CarAccess access, int id) {
        try {
            return access.sensorEvent(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static void appendSettingZeekrProbe(StringBuilder sb, Context context) {
        if (context == null) {
            sb.append("  setting_zeekr: skipped (no context)\n");
            return;
        }
        Class<?> carCls;
        Class<?> lifecycleCls;
        Method createCar;
        try {
            carCls = Class.forName("android.car.Car");
            lifecycleCls = Class.forName("android.car.Car$CarServiceLifecycleListener");
            createCar = carCls.getMethod("createCar", Context.class, android.os.Handler.class,
                    long.class, lifecycleCls);
        } catch (Throwable t) {
            sb.append("  setting_zeekr: unavailable on this device\n");
            return;
        }

        Object car = null;
        try {
            Object listener = Proxy.newProxyInstance(
                    lifecycleCls.getClassLoader(),
                    new Class<?>[]{lifecycleCls},
                    (proxy, method, args) -> null);
            car = createCar.invoke(null, context.getApplicationContext(), null, 500L, listener);
            if (car == null) {
                sb.append("  setting_zeekr: Car.createCar returned null\n");
                return;
            }
            Method getCarManager = carCls.getMethod("getCarManager", String.class);
            Object mgr = getCarManager.invoke(car, "setting_zeekr");
            if (mgr == null) {
                sb.append("  setting_zeekr: service manager unavailable\n");
                return;
            }

            // Access underlying mMgr property manager (same proven path as MirrorLampSource)
            Object baseMgr = null;
            Method getProperty = null;
            Map<Integer, Object> configById = new HashMap<>();
            try {
                Field mgrField = findField(mgr.getClass(), "mMgr");
                if (mgrField != null) {
                    mgrField.setAccessible(true);
                    baseMgr = mgrField.get(mgr);
                }
                if (baseMgr != null) {
                    getProperty = baseMgr.getClass().getMethod("getProperty", Class.class, int.class, int.class);
                    Object listObj = baseMgr.getClass().getMethod("getPropertyList").invoke(baseMgr);
                    if (listObj instanceof List<?>) {
                        for (Object cfg : (List<?>) listObj) {
                            if (cfg == null) continue;
                            Object pid = cfg.getClass().getMethod("getPropertyId").invoke(cfg);
                            if (pid instanceof Integer) {
                                configById.put((Integer) pid, cfg);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            Map<String, Integer> matched = new TreeMap<>();
            for (Field f : mgr.getClass().getFields()) {
                int mods = f.getModifiers();
                if (!Modifier.isStatic(mods) || f.getType() != int.class) {
                    continue;
                }
                String name = f.getName();
                if (!matchesProximityName(name)) {
                    continue;
                }
                try {
                    matched.put(name, f.getInt(null));
                } catch (Throwable ignored) {
                }
            }
            sb.append("  setting_zeekr matched constants: ").append(matched.size())
                    .append(" (listedConfigs=").append(configById.size()).append(")\n");
            int shown = 0;
            for (Map.Entry<String, Integer> e : matched.entrySet()) {
                if (shown >= MAX_SETTING_FIELDS_REPORTED) {
                    sb.append("  ... (").append(matched.size() - shown).append(" more omitted)\n");
                    break;
                }
                shown++;
                String name = e.getKey();
                int propId = e.getValue();
                sb.append("  setting_zeekr.").append(name).append(" = ").append(hex(propId));
                Object cfg = configById.get(propId);
                if (cfg != null && baseMgr != null && getProperty != null) {
                    String liveRead = readSettingPropertyAreas(baseMgr, getProperty, cfg, propId);
                    if (!liveRead.isEmpty()) {
                        sb.append("  ").append(liveRead);
                    }
                } else if (cfg == null && !configById.isEmpty()) {
                    sb.append("  [unlisted]");
                }
                sb.append('\n');
            }
        } catch (Throwable t) {
            sb.append("  setting_zeekr inspect failed: ").append(t.getClass().getSimpleName())
                    .append('\n');
        } finally {
            if (car != null) {
                try {
                    carCls.getMethod("disconnect").invoke(car);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readSettingPropertyAreas(
            Object baseMgr, Method getProperty, Object cfg, int propId) {
        try {
            Object typeObj = cfg.getClass().getMethod("getPropertyType").invoke(cfg);
            Class<?> propType = (typeObj instanceof Class<?>) ? (Class<?>) typeObj : Integer.class;
            Object areasObj = cfg.getClass().getMethod("getAreaIds").invoke(cfg);
            int[] areas = (areasObj instanceof int[]) ? (int[]) areasObj : new int[]{0};
            if (areas.length == 0) {
                areas = new int[]{0};
            }
            List<String> parts = new ArrayList<>();
            int limit = Math.min(areas.length, 8);
            for (int i = 0; i < limit; i++) {
                int area = areas[i];
                try {
                    Object propVal = getProperty.invoke(baseMgr, propType, propId, area);
                    if (propVal != null) {
                        Object v = propVal.getClass().getMethod("getValue").invoke(propVal);
                        parts.add("a" + Integer.toHexString(area) + "=" + formatValue(v));
                    }
                } catch (Throwable t) {
                    parts.add("a" + Integer.toHexString(area) + "=err");
                }
            }
            return parts.isEmpty() ? "" : parts.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String formatValue(Object v) {
        if (v == null) return "null";
        if (v instanceof int[]) return Arrays.toString((int[]) v);
        if (v instanceof float[]) return Arrays.toString((float[]) v);
        if (v instanceof byte[]) return Arrays.toString((byte[]) v);
        if (v instanceof Object[]) return Arrays.toString((Object[]) v);
        return String.valueOf(v);
    }
}
