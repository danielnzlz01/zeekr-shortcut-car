package com.kooo.evcam.telemetry;

import android.content.Context;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Strictly read-only diagnostic probe for ECARX / setting_zeekr ultrasonic parking sensor (PDC /
 * PAS / radar obstacle distance) properties. Output is appended to {@code DiagnosticsCollector}
 * so real Zeekr 7X sensor IDs can be verified before enabling proximity-aware trunk guardrails.
 */
public final class RearProximityProbe {

    private static final String[] ECARX_CLASSES = {
            "com.ecarx.xui.adaptapi.car.vehicle.IPas",
            "com.ecarx.xui.adaptapi.car.sensor.ISensor",
            "com.ecarx.xui.adaptapi.car.vehicle.IVehicle",
            "com.ecarx.xui.adaptapi.car.vehicle.IAdas",
            "com.ecarx.xui.adaptapi.car.vehicle.ISafety",
    };

    private static final int[] PROBE_ZONES = {
            0x0, 0x1, 0x2, 0x4, 0x8, 0x10, 0x20, 0x40, 0x80,
            0x100, 0x200, 0x400, 0x800, 0x1000, 0x2000, 0x4000, 0x8000
    };

    private static final int MAX_FIELDS_REPORTED = 120;

    private RearProximityProbe() {
    }

    /** Returns true if a constant or property name likely relates to parking radar / proximity. */
    static boolean matchesProximityName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return false;
        }
        String u = rawName.toUpperCase(Locale.US);
        // Exclude unrelated passenger-seat/door constants that happen to contain "PAS"
        if (u.contains("PASSENGER") || u.contains("PASSWORD") || u.contains("BYPASS")) {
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
                || u.contains("PARK_DIST")
                || u.contains("REAR_DIST")
                || u.contains("DIST_REAR")
                || u.contains("DISTANCE_ZONE");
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

    /**
     * Collects a read-only English summary of ECARX and {@code setting_zeekr} proximity constants
     * and any live non-placeholder readbacks. Never throws.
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
        int classesFound = 0;
        for (String fqcn : ECARX_CLASSES) {
            try {
                Class<?> cls = Class.forName(fqcn);
                classesFound++;
                String simple = cls.getSimpleName();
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
        sb.append("  ECARX classes available: ").append(classesFound)
                .append("/").append(ECARX_CLASSES.length)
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
            if (access != null && isFunctionLike(fullName, id)) {
                List<String> readings = probeFunctionZones(access, fullName, id, allZone);
                if (!readings.isEmpty()) {
                    sb.append("  ").append(readings);
                }
            }
            sb.append('\n');
        }
    }

    private static boolean isFunctionLike(String fullName, int id) {
        // ECARX ICarFunction IDs are typically 0x2xxxxxxx (low byte 0x00)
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
            sb.append("  setting_zeekr matched constants: ").append(matched.size()).append('\n');
            int shown = 0;
            for (Map.Entry<String, Integer> e : matched.entrySet()) {
                if (shown >= 60) {
                    sb.append("  ... (").append(matched.size() - shown).append(" more omitted)\n");
                    break;
                }
                shown++;
                sb.append("  setting_zeekr.").append(e.getKey())
                        .append(" = ").append(hex(e.getValue())).append('\n');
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
}
