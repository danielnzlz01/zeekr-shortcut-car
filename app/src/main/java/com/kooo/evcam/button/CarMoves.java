/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * Portions Copyright (C) 2026 jlunnn - https://github.com/jlunnn
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.button;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.camera.CameraKeeper;
import com.kooo.evcam.telemetry.CarAccess;
import com.kooo.evcam.telemetry.CarNames;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.BiPredicate;

/**
 * 灵动贴写车的那些动作：驾驶模式（项目所有者 2026-10-30）和 2026-11-04 车主定的那一套。
 * 每一项读什么、怎么换下一个值、什么时候不执行照 zeekr-shortcut-lab 3.5.x 在车上试过的（Lab findings §2.92、§2.93），
 * 代码在这里按本项目重写；功能号、区域按系统里的常量名取（{@link CarNames}），这台车机上没有的就是做不了。
 *
 * <ul>
 *   <li>按了先读现在的值，照规则写下一个；写完每 {@link #BACK_STEP_MS} 读回一次，{@link #BACK_MS} 内变成写的值才算成了（{@link Result#DONE}；
 *       关门等得久一些，{@link #DOOR_BACK_MS}）。
 *       车机受理了、车没变是 {@link Result#NO_CHANGE}：这台车多半没有这个功能（比如这台车的座椅加热，Lab 3.5.3 车上），选项照留，
 *       给别的地区的车用（项目所有者 2026-11-04）。</li>
 *   <li>执行前看：超级省电时座椅、方向盘、音量、一键运动不执行（{@link #saving}）。座椅恢复会动座椅，后视镜、充电口盖、关门
 *       会动车身，要车停稳才执行：车速读得到、不超过 {@link #STANDSTILL_KMH}（{@link #standstill}；座椅恢复的是 Lab 加的，关车门的
 *       照 Lab 车上用的做法，后视镜、充电口盖、关后备箱的是我们加的）。不看挡位，按了就写、不恢复（项目所有者 2026-10-27、11-04）。</li>
 *   <li>全车的读写先带「全车」区域，车机不认（读不到、写不进）再不带区域（Lab：驾驶模式以前就是不带区域写通的）。
 *       驾驶模式、一键运动照本项目车上验证过的不带区域读写（{@link Car#setPlain}）。</li>
 *   <li>一件一件做，在自己的线程上（{@code SmartButtonCar}）：读回要等，不占主线程，也不占车辆信号的线程（{@link CarAccess}）。
 *       每件一行黑匣子「灵动贴动作」：哪一件、结果、读到写下的值。结果交给主线程（提示在 {@code SmartButtons}）。</li>
 * </ul>
 *
 * <p>判断和换值都在 {@link Car} 和下面的纯函数里，测试换上假的车辆接口（{@code CarMovesTest}）。</p>
 *
 * <p>地点与自动化（ui-spec §十八）不是按键按的，读写车也走这里（{@link #automationWrite}、{@link #automationRead}、
 * {@link #automationRestore}）：排在同一条线程上，和按键的动作一件一件做。读写的做法照 Calvin 的 PR 261
 * （上车切驾驶模式、空调重新打开后恢复循环模式和二排空调、陡坡缓降能用时打开它，issue 138）。</p>
 */
public final class CarMoves {

    /** 读回最多等多久（Lab 3.5.4：座椅通风这些车上慢的要 600 毫秒）。 */
    static final long BACK_MS = 1000;
    static final long BACK_STEP_MS = 100;
    /** 超过这个车速（km/h）不算停稳。 */
    static final double STANDSTILL_KMH = 1.0;
    /** 香氛刚打开时隔这么久再看一眼开关，没开上再写一次。 */
    static final long FRAGRANCE_RECHECK_MS = 400;
    /**
     * 关门读回最多等多久：门、后备箱从开到关要几秒，1 秒肯定不够。电动门、电动尾门关上要多久车上还没量过
     * （Lab 2026-11-15：等后备箱的实测再改），先放宽到 15 秒，读到关好就停。
     */
    static final long DOOR_BACK_MS = 15_000;
    /** 关门读回多久看一次。 */
    static final long DOOR_STEP_MS = 200;
    /** 几扇一起关时，两扇之间隔多久写：车自己的设置页逐扇关就是隔 200 ms（Lab findings §2.139）。 */
    static final long DOOR_GAP_MS = 200;
    static final int VOLUME_UP_MAX = 5;
    static final long VOLUME_GAP_MS = 40;
    static final String TEMP_FIELD = "HVAC_FUNC_TEMP";
    static final float TEMP_STEP = 0.5f;
    static final float TEMP_MIN = 15.5f;
    static final float TEMP_MAX = 28.5f;
    static final long SUNSHADE_WAIT_MS = 1800;
    /** Zeekr Settings (WindowCloseSunCurtainRequest / DoorAndLockFragment): 0x20080100 position 1..26 (1=closed, 26/0x1a=open). */
    static final int SHADE_POS_CLOSED = 1;
    static final int SHADE_POS_OPEN = 26;
    /** IVehicle.SETTING_FUNC_SUNCURT_SOFT_SWITCH: 1 while roof sunshade motor is moving. */
    static final int SHADE_MOVING_FALLBACK_ID = 0x20319500;
    /** 一键运动记下的原来的驾驶模式（运行状态，在 {@code smart_button_state} 里）。 */
    static final String SPORT_SAVED = "sport_saved_mode";

    /** 循环模式的值是功能号加几（{@link #circulation}）：内循环、外循环、自动。自动化的循环模式（{@link Target#CIRCULATION}）用它。 */
    public static final int CIRCULATION_INNER = 1;
    public static final int CIRCULATION_OUTER = 2;
    public static final int CIRCULATION_AUTO = 3;

    /** 后雾灯闪烁：闪几下（照 jlunnn 的 7X-U，fog_count 默认 3）。 */
    static final int FOG_FLASHES = 3;
    /** 后雾灯闪烁：亮多久 ms（7X-U 的 fog_on_ms 默认 350）。 */
    static final long FOG_ON_MS = 350;
    /** 后雾灯闪烁：灭多久 ms（7X-U 的 fog_off_ms 默认 350）。 */
    static final long FOG_OFF_MS = 350;

    /** 一件的结果。 */
    public enum Result {
        /** 读回变成写的值了。 */
        DONE,
        /** 车机受理了，车上没变。 */
        NO_CHANGE,
        /** 做不了：车辆接口没连上、这台车机没有这个功能号、读到的值不认识、车机不受理；关门时门停在半路（受阻）。 */
        UNAVAILABLE,
        /** 超级省电模式下不执行。 */
        POWER_SAVING,
        /** 车没停稳（或者读不到车速）不执行。 */
        MOVING,
        /** 香氛没装。 */
        NOT_FITTED
    }

    /** 一件写车的事。 */
    interface Job {
        Result run(Car car);
    }

    /** 功能号、区域从哪来（真的是 {@link CarNames}；测试里换成假的）。 */
    interface Names {
        Integer function(String iface, String field);

        int zone(String name);

        default int window(String name) {
            return CarNames.window(name);
        }

        default int sunroofShadeWindow() {
            return CarNames.sunroofShadeWindow();
        }
    }

    /** 记一个数（一键运动记下原来的模式）。 */
    interface Memory {
        int get(String key, int fallback);

        void put(String key, int value);
    }

    /** 等一会儿（真的是 {@link SystemClock#sleep}；测试里不等）。 */
    interface Sleeper {
        void sleep(long ms);
    }

    private static final Names SYSTEM_NAMES = new Names() {
        @Override
        public Integer function(String iface, String field) {
            return CarNames.function(iface, field);
        }

        @Override
        public int zone(String name) {
            return CarNames.zone(name);
        }
    };

    private CarMoves() {
    }

    // ================================================================= 做（自己的线程）

    /** 写车的线程、主线程：第一次排的时候才建（动作表在类加载时就建好了，用不着它们）。 */
    private static Handler handler;
    private static Handler main;

    private static synchronized Handler handler() {
        if (handler == null) {
            HandlerThread thread = new HandlerThread("SmartButtonCar");
            thread.start();
            handler = new Handler(thread.getLooper());
            main = new Handler(Looper.getMainLooper());
        }
        return handler;
    }

    /** 排一件（主线程上叫），黑匣子记成灵动贴按的（主界面的哨兵键也走这里）。 */
    static void run(Context app, String key, Job job, Consumer<Result> done) {
        run(app, CameraKeeper.Why.BUTTON, key, job, done);
    }

    /**
     * 排一件（主线程上叫）：在写车的线程上做，结果在主线程上交给 {@code done}。{@code key} 是动作的名字，黑匣子用；
     * {@code why} 是谁按的：悬浮按钮按的记「悬浮按钮动作」，别的照旧记「灵动贴动作」。
     */
    static void run(Context app, CameraKeeper.Why why, String key, Job job, Consumer<Result> done) {
        run(app, why == CameraKeeper.Why.FLOATING ? By.FLOATING : By.BUTTON, key, job, done);
    }

    /** 这一件是谁要做的：黑匣子那一行开头照它写。 */
    private enum By {
        BUTTON, FLOATING, AUTOMATION, REMOTE
    }

    /** 手机命令通道（{@code TOPIC-cmd}）排一件本机写车动作（天窗遮阳帘），在主线程回传结果与诊断串。 */
    public static void runRemote(Context app, String key, Job job,
                                 java.util.function.BiConsumer<Result, String> done) {
        runWithDetail(app, By.REMOTE, key, job, done);
    }

    private static void run(Context app, By by, String key, Job job, Consumer<Result> done) {
        runWithDetail(app, by, key, job, (r, d) -> done.accept(r));
    }

    private static void runWithDetail(Context app, By by, String key, Job job,
                                      java.util.function.BiConsumer<Result, String> done) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            Result result;
            String detail;
            if (by != By.BUTTON && by != By.FLOATING && UserExit.isExited(app)) {
                // 不是人按的那几件：用户退出以后不写车，到人再打开应用
                result = Result.UNAVAILABLE;
                detail = "user exited";
            } else if (access == null) {
                result = Result.UNAVAILABLE;
                detail = "car interface not connected";
            } else {
                Car car = new Car(access, SYSTEM_NAMES, SystemClock::sleep, memory(app), app);
                if (by != By.BUTTON && by != By.FLOATING) {
                    // 一件里的每一笔写之前再看一次（等读回的时候退出了的，后面的不写）
                    car.blocked = () -> UserExit.isExited(app);
                }
                try {
                    result = job.run(car);
                } catch (RuntimeException e) {
                    result = Result.UNAVAILABLE;
                    car.note("failed: " + e);
                }
                detail = car.detail();
            }
            BlackBox.note((by == By.AUTOMATION ? "自动化 "
                    : by == By.REMOTE ? "远程车控 "
                    : by == By.FLOATING ? "悬浮按钮动作 "
                    : "灵动贴动作 ") + key + "：" + result + "（" + detail + "）");
            Result r = result;
            String d = detail;
            back.post(() -> done.accept(r, d));
        });
    }

    // ================================================================= 自动化（ui-spec §十八）

    /**
     * 自动化能读、能设的那几样（{@code automation.Setting} 对到这里）。值是这里的码：开关类 1 开、0 关；驾驶模式是
     * {@link Signal#DRIVE_MODE_COMFORT} 这几个；循环模式是 {@link #CIRCULATION_AUTO}、{@link #CIRCULATION_OUTER}、
     * {@link #CIRCULATION_INNER}。前排空调（{@link #FRONT_CLIMATE}）只读：空调开没开，车辆状态的触发用。
     */
    public enum Target {
        SENTRY, DRIVE_MODE, CIRCULATION, REAR_CLIMATE, HILL_DESCENT, LOW_SPEED_BRAKING, TAILGATE_LIMIT, FRONT_CLIMATE
    }

    /** 尾门开启上限能写的范围（%）：车机设置页的滑条两头（Lab 2026-11-24 车上看到）。范围外的不写。 */
    public static final int TAILGATE_MIN = 50;
    public static final int TAILGATE_MAX = 95;

    /** 自动化写一项的结果和写之前读到的值（{@link #before}，读不到 null；结束时恢复要它）。 */
    public static final class Outcome {
        public final Result result;
        public final Integer before;

        public Outcome(Result result, Integer before) {
            this.result = result;
            this.before = before;
        }
    }

    /**
     * 读一项此刻的值（主线程上叫）：在写车的线程上读，换成 {@link Target} 的码，在主线程上交给 {@code seen}（读不到 null）。
     * 只读，不记黑匣子；轮到时用户退出了（{@code UserExit}）不读车，是 null。前排空调的电源、陡坡缓降都是每秒问一次
     * （Calvin，PR 261）。
     */
    public static void automationRead(Context app, Target target, Consumer<Integer> seen) {
        query(app, c -> value(c, target), seen);
    }

    /** 一项此刻能不能写（主线程上叫）：1 能、0 车机说暂时不能（陡坡缓降刚通电时）、问不了 null。别的那几样总是 1。 */
    public static void automationAvailable(Context app, Target target, Consumer<Integer> seen) {
        query(app, c -> available(c, target), seen);
    }

    /**
     * 把一项设成 {@code value}（自动化，主线程上叫）。黑匣子记「自动化 {key}：…」。结果和写之前读到的值在主线程上交给 {@code done}。
     * 做法见 {@link #automationJob}。
     */
    public static void automationWrite(Context app, String key, Target target, int value,
                                       BiPredicate<Integer, String> stillWanted, Consumer<Outcome> done) {
        Integer[] before = {null};
        run(app, By.AUTOMATION, key, automationJob(target, value, stillWanted, before),
                result -> done.accept(new Outcome(result, before[0])));
    }

    /**
     * 结束时恢复（自动化，主线程上叫）：此刻读到的还是自动化写的 {@code ours}，才写回 {@code previous}；中途被人改过的不动，算做成。
     * 黑匣子记「自动化 {key} restore：…」。
     */
    public static void automationRestore(Context app, String key, Target target, int ours, int previous,
                                         Consumer<Result> done) {
        run(app, By.AUTOMATION, key + " restore", restoreJob(target, ours, previous), done);
    }

    /**
     * 自动化设一项：读到已经是它就不写、算做成；写之前读到的值放进 {@code before[0]}。临写之前现读点火、再现读挡位
     * （最后问车的一件是挡位），点火的原值、挡位字母（读不到 null）交给 {@code stillWanted}，说不要了（挂出 P 挡了、车没通电了、
     * 这一次已经作废）不写，是 {@link Result#MOVING} —— 这一件排在写车的线程上，前面的一件（比如关门）可能要等好几秒
     * （Calvin，PR 261：发布出来的读数合并发布，会晚几十毫秒，所以现读）。问完它到写之间不再读车。
     */
    static Job automationJob(Target target, int value, BiPredicate<Integer, String> stillWanted, Integer[] before) {
        return c -> {
            Integer cur = value(c, target);
            before[0] = cur;
            if (cur != null && cur == value) {
                c.note("already " + hex(cur));
                return Result.DONE;
            }
            Integer ignition = c.access.read(Signal.IGNITION.id);
            Object gear = Signal.GEAR.decode(c.access.sensorEvent(Signal.GEAR.id));
            String letter = gear instanceof String ? (String) gear : null;
            if (!stillWanted.test(ignition, letter)) {
                c.note("no longer wanted (gear " + (letter == null ? "?" : letter) + "), not written");
                return Result.MOVING;
            }
            return set(c, target, value, cur);
        };
    }

    /** 结束时恢复（{@link #automationRestore}）。 */
    static Job restoreJob(Target target, int ours, int previous) {
        return c -> {
            Integer cur = value(c, target);
            if (cur == null || cur != ours) {
                c.note("now " + hex(cur) + ", not " + hex(ours) + ": changed since, left");
                return Result.DONE;
            }
            return set(c, target, previous, cur);
        };
    }

    /** 在写车的线程上读一个数（{@link #automationRead}、{@link #automationAvailable}）。 */
    private static void query(Context app, java.util.function.Function<Car, Integer> read, Consumer<Integer> seen) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            Integer v = null;
            if (access != null && !UserExit.isExited(app)) {
                try {
                    v = read.apply(new Car(access, SYSTEM_NAMES, SystemClock::sleep, null, null));
                } catch (RuntimeException e) {
                    v = null;
                }
            }
            Integer out = v;
            back.post(() -> seen.accept(out));
        });
    }

    /** 一项此刻的值，换成 {@link Target} 的码；读不到、读到不认识的是 null。 */
    static Integer value(Car c, Target target) {
        switch (target) {
            case SENTRY: {
                Integer id = c.function(SENTRY_FIELD, SENTRY_IFACE);
                Integer v = id == null ? null : c.read(id, c.zone(CarNames.ALL));
                // 锁车后布防（2）也算开着，同 sentryOn
                return v == null ? null : v == 1 || v == 2 ? Integer.valueOf(1) : v == 0 ? Integer.valueOf(0) : null;
            }
            case DRIVE_MODE:
                return c.access.read(Signal.DRIVE_MODE.id);
            case CIRCULATION: {
                Integer id = c.function("HVAC_FUNC_CIRCULATION", "IHvac");
                Integer v = id == null ? null : c.read(id, c.all());
                if (v == null) {
                    return null;
                }
                int offset = v - id;
                return offset >= CIRCULATION_INNER && offset <= CIRCULATION_AUTO ? Integer.valueOf(offset) : null;
            }
            case REAR_CLIMATE:
                return power(c, CarNames.ROW_2);
            case FRONT_CLIMATE:
                return power(c, CarNames.ROW_1);
            case HILL_DESCENT: {
                Integer id = c.function("SETTING_FUNC_HDC_SWITCH", "IADAS");
                Integer v = id == null ? null : c.access.read(id);
                return v != null && (v == 0 || v == 1) ? v : null;
            }
            case LOW_SPEED_BRAKING: {
                Integer id = c.function("SETTING_FUNC_PEB_MODE", "IADAS");
                Integer on = c.function("PEB_MODE_PEB", "IVehicle");
                Integer v = id == null ? null : c.access.read(id);
                if (v == null) {
                    return null;
                }
                return v == 0 ? Integer.valueOf(0) : on != null && v.intValue() == on ? Integer.valueOf(1) : null;
            }
            case TAILGATE_LIMIT: {
                // 整数百分比（不带区域读；Lab 2026-11-24：设置那一组里另一个「回执」读数只在 2–6 之间变，不是百分比，不用）
                Integer id = c.function("BCM_FUN_TAILGATE_PERC", "IBcm");
                Integer v = id == null ? null : c.access.read(id);
                return v != null && v >= 0 && v <= 100 ? v : null;
            }
            default:
                return null;
        }
    }

    /** 能不能写（{@link #automationAvailable}）：陡坡缓降照车机说的（{@link #hillDescentAvailable(Car)}）；别的总是 1。 */
    static Integer available(Car c, Target target) {
        return target == Target.HILL_DESCENT ? hillDescentAvailable(c) : Integer.valueOf(1);
    }

    /**
     * 写一项（{@code before} 是刚读到的，换成 {@link Target} 的码）。各样的写法：
     *
     * <ul>
     *   <li>哨兵模式：全车区域写 1 或 0、读回（同 {@link #sentryOn}）。</li>
     *   <li>驾驶模式：不带区域写（本项目车上验证过的写法），读回拿 {@code before} 比：写之前不再读车。</li>
     *   <li>循环模式：写功能号加几、读回。要写内循环时，前挡除雾读到的不是关着（开着、读不到）就不写、也不算没做成：
     *       除雾时不往内循环切（Calvin 实测时也是读到关着才写）。</li>
     *   <li>二排空调：电源按排写（{@link CarNames#ROW_2}）；读回比写晚一两百毫秒，{@link Car#set} 等得到。前排空调只读，不写。</li>
     *   <li>陡坡缓降：车机说能用（active）才写，不带区域，0 关 1 开（Calvin 车上实测的写法）。</li>
     *   <li>低速紧急制动：不带区域写，开是车机的 PEB 那个值、关是 0（澳洲车主实测过 P 挡静止时写关闭）。</li>
     *   <li>尾门开启上限：区域 0 写整数百分比（车机设置页自己的写法，Lab 2026-11-24 车上读写都通：P 挡、停着、尾门关着时写，
     *       尾门不动，车尾响两声）。只在 {@link #TAILGATE_MIN}–{@link #TAILGATE_MAX} 之间写；尾门不是读到关着就不写
     *       （开着时写会怎样没测过），说不要了（{@link Result#MOVING}），等它关上。新值 200–280 ms 后才读得到，读回等得到。</li>
     * </ul>
     */
    static Result set(Car c, Target target, int value, Integer before) {
        switch (target) {
            case SENTRY: {
                Integer id = c.function(SENTRY_FIELD, SENTRY_IFACE);
                return id == null ? Result.UNAVAILABLE : c.set(id, c.zone(CarNames.ALL), value == 1 ? 1 : 0);
            }
            case DRIVE_MODE:
                return c.writePlain(Signal.DRIVE_MODE.id, value, before);
            case CIRCULATION: {
                Integer id = c.function("HVAC_FUNC_CIRCULATION", "IHvac");
                if (id == null || value < CIRCULATION_INNER || value > CIRCULATION_AUTO) {
                    return Result.UNAVAILABLE;
                }
                int zone = c.all();
                if (value == CIRCULATION_INNER) {
                    Integer defrost = c.function("HVAC_FUNC_DEFROST_FRONT_MAX", "IHvac");
                    Integer on = defrost == null ? null : c.read(defrost, zone);
                    if (on == null || on != 0) {
                        c.note("front defrost " + hex(on) + ", circulation left at " + hex(before));
                        return Result.DONE;
                    }
                }
                return c.set(id, zone, id + value);
            }
            case REAR_CLIMATE: {
                Integer power = c.function("HVAC_FUNC_POWER", "IHvac");
                return power == null ? Result.UNAVAILABLE : c.set(power, c.zone(CarNames.ROW_2), value == 1 ? 1 : 0);
            }
            case HILL_DESCENT: {
                Integer id = c.function("SETTING_FUNC_HDC_SWITCH", "IADAS");
                if (id == null) {
                    return Result.UNAVAILABLE;
                }
                String status = c.access.status(id, c.all());
                if (!active(status)) {
                    c.note("hill descent " + status);
                    return Result.UNAVAILABLE;
                }
                if (before == null) {
                    // 开关读不到、读到别的值：不当它关着（Calvin 车上只试过读到 0 / 1 时写）
                    c.note("hill descent switch unreadable, not written");
                    return Result.UNAVAILABLE;
                }
                return c.writePlain(id, value == 1 ? 1 : 0, before);
            }
            case LOW_SPEED_BRAKING: {
                Integer id = c.function("SETTING_FUNC_PEB_MODE", "IADAS");
                Integer on = c.function("PEB_MODE_PEB", "IVehicle");
                if (id == null || (value == 1 && on == null)) {
                    return Result.UNAVAILABLE;
                }
                return c.setPlain(id, value == 1 ? on : 0);
            }
            case TAILGATE_LIMIT: {
                Integer id = c.function("BCM_FUN_TAILGATE_PERC", "IBcm");
                if (id == null || value < TAILGATE_MIN || value > TAILGATE_MAX) {
                    return Result.UNAVAILABLE;
                }
                Integer trunk = c.read(Signal.DOOR_TRUNK.id, Signal.DOOR_TRUNK.zone);
                if (trunk == null || trunk != 0) {
                    c.note("tailgate " + (trunk == null ? "?" : "open") + ", limit not written");
                    return Result.MOVING;
                }
                if (!c.write(id, 0, value)) {
                    return Result.UNAVAILABLE;
                }
                return c.back(() -> c.access.read(id), value, before);
            }
            default:
                c.note(target + " is read-only");
                return Result.UNAVAILABLE;
        }
    }

    /**
     * 陡坡缓降的开关车机说能不能用：active 是 1；notactive 是 0（ACC 时、上电后还没挂过 D 挡时是它，Calvin 实测，PR 145；
     * 车机把出错也报成它）；别的（notavailable：这台车没有；问不了；这台车机没有这个号）是 null。
     */
    static Integer hillDescentAvailable(Car c) {
        Integer id = c.function("SETTING_FUNC_HDC_SWITCH", "IADAS");
        if (id == null) {
            return null;
        }
        String status = c.access.status(id, c.all());
        if (active(status)) {
            return 1;
        }
        if (status != null) {
            String s = status.trim().toLowerCase(Locale.US);
            if (s.equals("notactive") || s.endsWith(".notactive")) {
                return 0;
            }
        }
        return null;
    }

    /** 空调的电源按排读（{@link CarNames#ROW_1}、{@link CarNames#ROW_2}），同 {@link #openClimate}：1 开、0 关，别的 null。 */
    private static Integer power(Car c, String row) {
        Integer power = c.function("HVAC_FUNC_POWER", "IHvac");
        Integer v = power == null ? null : c.read(power, c.zone(row));
        return v != null && (v == 0 || v == 1) ? v : null;
    }

    private static final java.util.Map<String, Turning> turning = new java.util.HashMap<>();

    private static final class Turning {
        int delta;
        java.util.function.BiConsumer<Result, String> done;
    }

    static void dial(Context app, String key, KnobDials.Dial dial, int delta,
                     java.util.function.BiConsumer<Result, String> done) {
        if (delta != 0) {
            synchronized (turning) {
                Turning t = turning.get(key);
                if (t != null) {
                    t.delta += delta;
                    t.done = done;
                    return;
                }
                t = new Turning();
                t.delta = delta;
                t.done = done;
                turning.put(key, t);
            }
        }
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            Car car = access == null ? null : new Car(access, SYSTEM_NAMES, SystemClock::sleep, memory(app), app);
            Result result = car == null ? Result.UNAVAILABLE : Result.DONE;
            String text = null;
            int total = 0;
            int writes = 0;
            java.util.function.BiConsumer<Result, String> finish = done;
            if (delta != 0) {
                for (Turning got = claim(key); got.delta != 0; got = claim(key)) {
                    finish = got.done;
                    total += got.delta;
                    writes++;
                    if (car != null) {
                        try {
                            result = dial.turn(car, got.delta);
                        } catch (RuntimeException e) {
                            result = Result.UNAVAILABLE;
                            car.note("failed: " + e);
                        }
                    }
                }
            }
            if (car != null) {
                try {
                    text = dial.shown(car, app, total);
                } catch (RuntimeException e) {
                    car.note("failed: " + e);
                }
            }
            if (delta != 0) {
                String detail = car == null ? "car interface not connected" : car.detail();
                BlackBox.note("X旋钮动作 " + key + " " + total + (writes > 1 ? "（并成 " + writes + " 次写）" : "")
                        + "：" + result + "（" + detail + "）");
            }
            Result r = result;
            String t = text;
            java.util.function.BiConsumer<Result, String> callback = finish;
            back.post(() -> callback.accept(r, t));
        });
    }

    private static Turning claim(String key) {
        synchronized (turning) {
            Turning t = turning.get(key);
            Turning got = new Turning();
            if (t == null) {
                return got;
            }
            got.delta = t.delta;
            got.done = t.done;
            t.delta = 0;
            if (got.delta == 0) {
                turning.remove(key);
            }
            return got;
        }
    }

    static void look(Context app, KnobDials.Dial dial, Consumer<KnobDials.Positions> seen) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            KnobDials.Positions positions = null;
            if (access != null) {
                Car car = new Car(access, SYSTEM_NAMES, SystemClock::sleep, memory(app), app);
                try {
                    positions = dial.positions(car, app);
                } catch (RuntimeException e) {
                    positions = null;
                }
            }
            KnobDials.Positions p = positions;
            back.post(() -> seen.accept(p));
        });
    }

    private static Memory memory(Context app) {
        SharedPreferences prefs = app.getSharedPreferences(SmartButtons.STATE, Context.MODE_PRIVATE);
        return new Memory() {
            @Override
            public int get(String key, int fallback) {
                return prefs.getInt(key, fallback);
            }

            @Override
            public void put(String key, int value) {
                prefs.edit().putInt(key, value).apply();
            }
        };
    }

    static int glow() {
        CarAccess access = Telemetry.get().carAccess();
        return access == null ? -1 : glow(new Car(access, SYSTEM_NAMES, SystemClock::sleep, null, null));
    }

    static final int KEEP_TINT = -2;
    static final int[] THEMES = {0xE9947D, 0xD6ADF1, 0x78E8C9, 0xED9049, 0x76ABE8, 0xD1E259};

    static int glow(Car car) {
        Integer zones = car.function("SETTING_FUNC_AMBIENCE_LIGHT_MAINZONES", "IAmbienceLight");
        Integer on = zones == null ? null : car.access.read(zones);
        if (on == null || on != 1) {
            return -1;
        }
        Integer main = car.function("SETTING_FUNC_AMBIENCE_LIGHT_MAINCOLOR", "IAmbienceLight", "IVehicle");
        Integer mode = main == null ? null : car.access.read(main);
        if (main != null && mode != null && mode == main + 4) {
            return KEEP_TINT;
        }
        if (main != null && mode != null && mode == main + 1) {
            Integer theme = car.function("SETTING_FUNC_AMBIENCE_LIGHT_THEME_COLOR", "IAmbienceLight");
            Integer n = theme == null ? null : car.access.read(theme);
            return THEMES[n != null && n >= 1 && n <= THEMES.length ? n - 1 : 0];
        }
        for (String field : new String[] {"SETTING_FUNC_AMBIENCE_LIGHT_MAINZONES_COLOR_SET",
                "SETTING_FUNC_AMBIENCE_LIGHT_TOPZONES_COLOR_SET"}) {
            Integer id = car.function(field, "IAmbienceLight");
            Integer color = id == null ? null : car.access.read(id);
            if (color != null && (color >>> 24) != 0) {
                return color & 0xFFFFFF;
            }
        }
        return -1;
    }

    // ================================================================= 读写车（写车的线程）

    /** 一件事里的读写：全车的带不带区域、读回、执行前的两样检查，读到写下的记一笔（ASCII，进黑匣子）。 */
    static final class Car {
        final CarAccess access;
        final Names names;
        final Sleeper sleeper;
        final Memory memory;
        /** 音量那两件要；测试里是 null。 */
        final Context app;
        /**
         * 这一件不该再写车了没有：每一笔写之前问一次，说是就不写。不是人按的那几件设它（用户退出了，{@link #run}）——
         * 一件里有几笔写、中间等读回的，等的时候退出了，后面的不再写。按键的动作不设（null）。
         */
        BooleanSupplier blocked;
        private final StringBuilder detail = new StringBuilder();

        Car(CarAccess access, Names names, Sleeper sleeper, Memory memory, Context app) {
            this.access = access;
            this.names = names;
            this.sleeper = sleeper;
            this.memory = memory;
            this.app = app;
        }

        void note(String text) {
            if (detail.length() > 0) {
                detail.append("; ");
            }
            detail.append(text);
        }

        String detail() {
            return detail.toString();
        }

        int zone(String name) {
            return names.zone(name);
        }

        int all() {
            return names.zone(CarNames.ALL);
        }

        /** 功能号；这台车机没有就记一笔、返回 null。按 {@code ifaces} 的次序找（同一个常量在两个接口上都有的）。 */
        Integer function(String field, String... ifaces) {
            for (String iface : ifaces) {
                Integer id = names.function(iface, field);
                if (id != null) {
                    return id;
                }
            }
            note("no " + field);
            return null;
        }

        /** 读：全车先带「全车」区域，读不到再不带区域；别的区域只带区域读。 */
        Integer read(int id, int zone) {
            if (zone == all()) {
                Integer v = access.read(id, zone);
                return v != null ? v : access.read(id);
            }
            return access.read(id, zone);
        }

        /** 写（不读回）：全车先带「全车」区域，车机不受理再不带区域。车机受理了返回 true。 */
        boolean write(int id, int zone, int value) {
            if (blocked()) {
                return false;
            }
            boolean accepted = access.write(id, zone, value);
            if (!accepted && zone == all()) {
                // 带区域的那一笔等车机回话的时候也可能退出了：不带区域的这一笔之前再看一次
                if (blocked()) {
                    return false;
                }
                accepted = access.write(id, value);
            }
            note(String.format(Locale.US, "write %s@%s=%s %s", hex(id), hex(zone), hex(value), accepted ? "ok" : "refused"));
            return accepted;
        }

        /** Write strictly with an explicit zone (no automatic un-zoned fallback), honoring {@link #blocked()}. */
        boolean writeZonedDirect(int id, int zone, int value) {
            if (blocked()) {
                return false;
            }
            boolean accepted = access.write(id, zone, value);
            note(String.format(Locale.US, "write %s@%s=%s %s", hex(id), hex(zone), hex(value), accepted ? "ok" : "refused"));
            return accepted;
        }

        /** Write strictly un-zoned ({@code setFunctionValue(id, value)}), honoring {@link #blocked()}. */
        boolean writePlainDirect(int id, int value) {
            if (blocked()) {
                return false;
            }
            boolean accepted = access.write(id, value);
            note(String.format(Locale.US, "write %s=%s %s", hex(id), hex(value), accepted ? "ok" : "refused"));
            return accepted;
        }

        /** Write float position with an explicit zone, honoring {@link #blocked()}. */
        boolean writeFloatChecked(int id, int zone, float value) {
            if (blocked()) {
                return false;
            }
            boolean accepted = access.writeFloat(id, zone, value);
            note(String.format(Locale.US, "writeFloat %s@%s=%.0f %s", hex(id), hex(zone), value, accepted ? "ok" : "refused"));
            return accepted;
        }

        /** 写一个值、读回来：{@link #BACK_MS} 内变成写的值是 {@link Result#DONE}，没变是 {@link Result#NO_CHANGE}，车机不受理是做不了。 */
        Result set(int id, int zone, int value) {
            Integer before = read(id, zone);
            if (!write(id, zone, value)) {
                return Result.UNAVAILABLE;
            }
            return back(() -> read(id, zone), value, before);
        }

        /** 不该再写了（{@link #blocked}）：记一笔。 */
        private boolean blocked() {
            if (blocked == null || !blocked.getAsBoolean()) {
                return false;
            }
            note("user exited, not written");
            return true;
        }

        /** 不带区域写、读回（驾驶模式：本项目车上验证过的写法）。 */
        Result setPlain(int id, int value) {
            return writePlain(id, value, access.read(id));
        }

        /** 同上，写之前的值（{@code before}）调用方已经读过了：到写为止不再读车。 */
        Result writePlain(int id, int value, Integer before) {
            if (blocked()) {
                return Result.UNAVAILABLE;
            }
            boolean accepted = access.write(id, value);
            note(String.format(Locale.US, "write %s=%s %s", hex(id), hex(value), accepted ? "ok" : "refused"));
            if (!accepted) {
                return Result.UNAVAILABLE;
            }
            return back(() -> access.read(id), value, before);
        }

        /** 读回：{@link #BACK_MS} 内读到的跟写之前的不一样了算成了（读、写意思反着的那种号用，{@link #mirrors}）。 */
        Result changed(java.util.function.Supplier<Integer> reader, int before) {
            Integer seen = null;
            for (long n = BACK_MS / BACK_STEP_MS, waited = BACK_STEP_MS; n > 0; n--, waited += BACK_STEP_MS) {
                sleeper.sleep(BACK_STEP_MS);
                seen = reader.get();
                if (seen != null && seen != before) {
                    note("changed to " + hex(seen) + " after " + waited + " ms");
                    return Result.DONE;
                }
            }
            note("still " + hex(seen) + " after " + BACK_MS + " ms");
            return Result.NO_CHANGE;
        }

        private Result back(java.util.function.Supplier<Integer> reader, int value, Integer before) {
            Integer seen = null;
            for (long n = BACK_MS / BACK_STEP_MS, waited = BACK_STEP_MS; n > 0; n--, waited += BACK_STEP_MS) {
                sleeper.sleep(BACK_STEP_MS);
                seen = reader.get();
                if (seen != null && seen == value) {
                    note("back after " + waited + " ms");
                    return Result.DONE;
                }
            }
            note("before " + hex(before) + ", still " + hex(seen) + " after " + BACK_MS + " ms");
            return Result.NO_CHANGE;
        }

        /**
         * 写了关的那几扇：{@link #DOOR_BACK_MS} 内都读到 0（关好了）算成了。到时有一扇读到号加 1（受阻、停在半路，
         * Lab findings §2.139）是做不了；还开着是没生效。关门途中一直读 1，不提前停。
         */
        Result closed(List<Signal> doors) {
            for (long waited = DOOR_STEP_MS; waited <= DOOR_BACK_MS; waited += DOOR_STEP_MS) {
                sleeper.sleep(DOOR_STEP_MS);
                if (allClosed(doors)) {
                    note("closed after " + waited + " ms");
                    return Result.DONE;
                }
            }
            StringBuilder still = new StringBuilder();
            boolean stopped = false;
            for (Signal door : doors) {
                Integer v = read(door.id, door.zone);
                stopped |= v != null && v == door.id + 1;
                still.append(' ').append(hex(door.zone)).append('=').append(hex(v));
            }
            note((stopped ? "stopped halfway" : "not closed") + " after " + DOOR_BACK_MS + " ms:" + still);
            return stopped ? Result.UNAVAILABLE : Result.NO_CHANGE;
        }

        private boolean allClosed(List<Signal> doors) {
            for (Signal door : doors) {
                Integer v = read(door.id, door.zone);
                if (v == null || v != 0) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Waits up to 5 s for motorized door(s) to confirm opening ({@code 1} = opening/open,
         * {@code id + 1} = stopped halfway by factory obstacle detection).
         */
        Result opened(List<Signal> doors) {
            final long maxWaitMs = 5_000L;
            for (long waited = DOOR_STEP_MS; waited <= maxWaitMs; waited += DOOR_STEP_MS) {
                sleeper.sleep(DOOR_STEP_MS);
                if (allOpened(doors)) {
                    boolean obstructed = false;
                    for (Signal door : doors) {
                        Integer v = read(door.id, door.zone);
                        if (v != null && v == door.id + 1) {
                            obstructed = true;
                        }
                    }
                    note((obstructed ? "opened (obstacle stop) after " : "opened after ") + waited + " ms");
                    return Result.DONE;
                }
            }
            StringBuilder still = new StringBuilder();
            for (Signal door : doors) {
                Integer v = read(door.id, door.zone);
                still.append(' ').append(hex(door.zone)).append('=').append(hex(v));
            }
            note("not opened after " + maxWaitMs + " ms:" + still);
            return Result.NO_CHANGE;
        }

        private boolean allOpened(List<Signal> doors) {
            for (Signal door : doors) {
                Integer v = read(door.id, door.zone);
                if (v == null || (v != 1 && v != door.id + 1)) {
                    return false;
                }
            }
            return true;
        }

        /** 超级省电开着（读不到当没开：这台车机没有这个号，就没有这件事）。 */
        boolean powerSaving() {
            Integer id = names.function("IVehicle", "SETTING_FUNC_POWER_SAVING_MODE");
            if (id == null) {
                return false;
            }
            Integer v = read(id, all());
            return v != null && v == 1;
        }

        /** 车停稳了：车速读得到、不超过 {@link #STANDSTILL_KMH}。 */
        boolean standingStill() {
            Float mps = access.sensor(Signal.SPEED.id);
            note("speed " + (mps == null ? "?" : String.format(Locale.US, "%.1f km/h", mps * 3.6f)));
            return mps != null && mps * 3.6 <= STANDSTILL_KMH;
        }
    }

    // ================================================================= 执行前的检查

    /** 超级省电时不执行（座椅、方向盘、音量、一键运动）。 */
    static Job saving(Job job) {
        return c -> c.powerSaving() ? Result.POWER_SAVING : job.run(c);
    }

    /** 车没停稳不执行（座椅恢复、后视镜、充电口盖、关门）。 */
    static Job standstill(Job job) {
        return c -> c.standingStill() ? job.run(c) : Result.MOVING;
    }

    // ================================================================= 几种换法

    /** 哨兵模式的开关：灵动贴的「哨兵模式」（互换）和主界面录制键旁的「开启哨兵模式」（只开）写的是同一个。 */
    private static final String SENTRY_IFACE = "IVehicle";
    private static final String SENTRY_FIELD = "SETTING_FUNC_VSTD_MODE_STS";

    static Job sentryToggle() {
        return toggle(SENTRY_IFACE, SENTRY_FIELD, CarNames.ALL);
    }

    /** 哨兵模式只开不关：读到开着（1）或布防/警戒/报警（2–4）不写、算做成；别的写 1、读回。 */
    static Job sentryOn() {
        return c -> {
            Integer id = c.function(SENTRY_FIELD, SENTRY_IFACE);
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(CarNames.ALL);
            Integer cur = c.read(id, zone);
            if (cur != null && cur >= 1 && cur <= 4) {
                c.note("already " + hex(cur));
                return Result.DONE;
            }
            return c.set(id, zone, 1);
        };
    }

    /**
     * Offline Auto-Sentry arming job: enables Sentry Mode Standby ({@code 1}) via {@link #sentryOn()}
     * (no-op when already {@code 1..4}). Writing Standby ({@code 1}) lets Zeekr's BCM arm Sentry
     * ({@code 1 -> 2}) automatically once exterior lock finishes AND keeps {@code CameraKeeper}
     * dark-recording alive inside {@code HOLD_MS} without being blocked by interior central-lock
     * readback quirks.
     */
    public static Job sentryOnIfLocked() {
        return sentryOn();
    }

    /**
     * 哨兵模式只关不开（主界面那个键亮着时再点一下：反悔）：读到关着（0）不写、算做成；开着（1）写 0、读回；
     * 读到别的（锁车后布防的那个值、读不到）不写，同 {@link #toggle}。
     */
    static Job sentryOff() {
        return c -> {
            Integer id = c.function(SENTRY_FIELD, SENTRY_IFACE);
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(CarNames.ALL);
            Integer cur = c.read(id, zone);
            if (cur != null && cur == 0) {
                c.note("already " + hex(cur));
                return Result.DONE;
            }
            if (cur == null || cur != 1) {
                c.note(SENTRY_FIELD + " read " + hex(cur) + ", not 0/1");
                return Result.UNAVAILABLE;
            }
            return c.set(id, zone, 0);
        };
    }

    /** 没做成时提示哪一句（做成了是 null：车上看得到）。灵动贴的写车动作、主界面的「开启哨兵模式」共用。 */
    static String failureText(Context app, String label, Result result) {
        switch (result) {
            case DONE:
                return null;
            case NO_CHANGE:
                return app.getString(com.kooo.evcam.R.string.msg_car_action_no_change, label);
            case POWER_SAVING:
                return app.getString(com.kooo.evcam.R.string.msg_car_action_power_saving);
            case MOVING:
                return app.getString(com.kooo.evcam.R.string.msg_car_action_standstill);
            case NOT_FITTED:
                return app.getString(com.kooo.evcam.R.string.msg_car_action_no_fragrance);
            case UNAVAILABLE:
            default:
                return app.getString(com.kooo.evcam.R.string.msg_car_action_unavailable, label);
        }
    }

    /** 0 / 1 互换（读到别的不写：比如哨兵锁车后的那个值）。 */
    static Job toggle(String iface, String field, String zoneName) {
        return toggleAny(field, zoneName, iface);
    }

    /** 同 {@link #toggle}，常量在几个接口上都有的（中控锁），按 {@code ifaces} 的次序找。 */
    static Job toggleAny(String field, String zoneName, String... ifaces) {
        return c -> {
            Integer id = c.function(field, ifaces);
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(zoneName);
            Integer cur = c.read(id, zone);
            Integer next = flipped(cur);
            if (next == null) {
                c.note(field + " read " + hex(cur) + ", not 0/1");
                return Result.UNAVAILABLE;
            }
            return c.set(id, zone, next);
        };
    }

    /**
     * 后视镜折叠 / 展开（读到几就写几，这个号读、写的意思像是反着的，Lab findings §2.92；这台车上还没试）：
     * 只认 0 / 1；写完读到的变了算成了。
     */
    static Job mirrors() {
        return c -> {
            Integer id = c.function("BCM_FUNC_FOLD_REAR_MIRROR", "IBcm");
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.all();
            Integer cur = c.read(id, zone);
            if (cur == null || (cur != 0 && cur != 1)) {
                c.note("mirror read " + hex(cur) + ", not 0/1");
                return Result.UNAVAILABLE;
            }
            if (!c.write(id, zone, cur)) {
                return Result.UNAVAILABLE;
            }
            return c.changed(() -> c.read(id, zone), cur);
        };
    }

    /**
     * 关门（项目所有者 2026-11-15）：只关不开，一扇或几扇（「关闭所有车门」是四扇侧门，后备箱单独一项）。
     * 号、区域用车辆信号表里车上对过的那几项（{@link Signal#DOOR_DRIVER} 这些，信息条读的也是它们）。
     * 照 Lab findings §2.93、§2.139：读到 0 是关着、1 是开着（关门途中也是 1）、号加 1 是受阻或停在半路；开着、停在半路的写 0；
     * 车机说这一扇不是 active（没有电动门的车、没有电动门的那一扇）就不写。
     * 项目所有者的车侧门用不了（副驾那扇是 notavailable），选项照留，给有电动门的车用（项目所有者 2026-11-15）。
     *
     * <p>几扇一起关时一扇一扇写，两扇之间隔 {@link #DOOR_GAP_MS}（同车自己的设置页）。
     * 读不到、读到别的值的那一扇跳过（几扇一起关时不影响别的）；一扇都读不到是做不了。都关着算做成；
     * 有开着的、一扇都写不了是做不了；写了的 {@link #DOOR_BACK_MS} 内都读到关好算做成，到时停在半路是做不了，还开着是没生效。</p>
     */
    static Job closeDoors(Signal... doors) {
        return c -> {
            List<Signal> closing = new ArrayList<>();
            int known = 0;
            int open = 0;
            for (Signal door : doors) {
                String which = "door " + hex(door.zone);
                Integer cur = c.read(door.id, door.zone);
                if (cur == null || (cur != 0 && cur != 1 && cur != door.id + 1)) {
                    c.note(which + " read " + hex(cur));
                    continue;
                }
                known++;
                if (cur == 0) {
                    c.note(which + " closed");
                    continue;
                }
                open++;
                String status = c.access.status(door.id, door.zone);
                if (!active(status)) {
                    c.note(which + " " + (status == null ? "status ?" : status));
                    continue;
                }
                if (!closing.isEmpty()) {
                    c.sleeper.sleep(DOOR_GAP_MS);
                }
                if (c.write(door.id, door.zone, 0)) {
                    closing.add(door);
                }
            }
            if (known == 0) {
                return Result.UNAVAILABLE;
            }
            if (open == 0) {
                return Result.DONE;
            }
            if (closing.isEmpty()) {
                return Result.UNAVAILABLE;
            }
            return c.closed(closing);
        };
    }

    /**
     * Opens one or more motorized doors / frunk via ECARX ({@code 0x21020100}, write {@code 1}).
     * Uses the same BCM/door-controller path as Zeekr's own touchscreen door button so factory
     * ultrasonic/radar obstacle detection and anti-pinch remain fully active.
     */
    static Job openDoors(Signal... doors) {
        return c -> {
            List<Signal> opening = new ArrayList<>();
            int known = 0;
            int closed = 0;
            for (Signal door : doors) {
                String which = "door " + hex(door.zone);
                Integer cur = c.read(door.id, door.zone);
                if (cur == null || (cur != 0 && cur != 1 && cur != door.id + 1)) {
                    c.note(which + " read " + hex(cur));
                    continue;
                }
                known++;
                if (cur == 1) {
                    c.note(which + " already open");
                    continue;
                }
                closed++;
                String status = c.access.status(door.id, door.zone);
                if (status != null && !active(status)) {
                    c.note(which + " " + status);
                    continue;
                }
                if (!opening.isEmpty()) {
                    c.sleeper.sleep(DOOR_GAP_MS);
                }
                if (c.write(door.id, door.zone, 1)) {
                    opening.add(door);
                }
            }
            if (known == 0) {
                return Result.UNAVAILABLE;
            }
            if (closed == 0) {
                return Result.DONE;
            }
            if (opening.isEmpty()) {
                return Result.UNAVAILABLE;
            }
            return c.opened(opening);
        };
    }

    /**
     * 天窗遮阳帘打开 / 关闭：不走远控 T-Box，因此行驶中（D 挡）到了日落也能正常开关。
     * <p>
     * 实测及原厂设置（{@code DoorAndLockFragment} / {@code WindowCloseSunCurtainRequest}）协议：
     * <ul>
     *   <li>{@link Signal#SUNROOF_SHADE}（{@code IVehicle.SETTING_FUNC_WINDOW_CLOSE_SUNCURTAIN = 0x20080100}）：
     *       区域 {@code VehicleZone.ALL (0x80000000)}，步进位置 {@code 1..26}——{@code 1 (0x1)} 全关，{@code 26 (0x1a)} 全开。
     *       运行中 {@code IVehicle.SETTING_FUNC_SUNCURT_SOFT_SWITCH (0x20319500)} 会置 {@code 1}。</li>
     *   <li>部分车机在 {@code IBcm.BCM_FUNC_WINDOW_POS (0x21030300)} @ {@code 0x8} 上返回非百分比占位值（如 7X 实测 {@code 1016.0}），
     *       只认 {@code 0..100} 为有效百分比，避免误判或被静默忽略。</li>
     *   <li>若 {@code 0x20080100} 在 {@code ALL} / {@code 0x8} / 无区域均未触发运动，依次降级尝试
     *       {@code IBcm.BCM_FUNC_WINDOW (0x21030100)} @ {@code 0x8} 与 {@code IBcm.BCM_FUNC_WINDOW_POS}。</li>
     * </ul>
     */
    public static Job sunshade(boolean open) {
        return c -> {
            int allZone = c.all();
            int shadeZone = c.names.sunroofShadeWindow();
            int shadeId = Signal.SUNROOF_SHADE.id; // 0x20080100 IVehicle.SETTING_FUNC_WINDOW_CLOSE_SUNCURTAIN
            Integer movingIdObj = c.names.function("IVehicle", "SETTING_FUNC_SUNCURT_SOFT_SWITCH");
            int movingId = movingIdObj != null ? movingIdObj : SHADE_MOVING_FALLBACK_ID;
            Integer posId = c.names.function("IBcm", "BCM_FUNC_WINDOW_POS");
            Integer winId = c.names.function("IBcm", "BCM_FUNC_WINDOW");

            int targetStep = open ? SHADE_POS_OPEN : SHADE_POS_CLOSED; // 26 (0x1a) open, 1 (0x1) closed
            float targetPos = open ? 100f : 0f;

            Integer rawAllBefore = c.access.read(shadeId, allZone);
            Integer rawShadeBefore = c.access.read(shadeId, shadeZone);
            Integer rawPlainBefore = c.access.read(shadeId);
            Integer movingBefore = readShadeMoving(c, movingId, allZone);
            Float posBefore = posId == null ? null : c.access.readFloat(posId, shadeZone);
            boolean posValid = isValidPercent(posBefore);

            c.note(String.format(Locale.US, "shade rawAll=%s raw0x8=%s raw0=%s mov=%s pos=%s target=%s",
                    hex(rawAllBefore),
                    hex(rawShadeBefore),
                    hex(rawPlainBefore),
                    hex(movingBefore),
                    posBefore == null ? "?" : String.format(Locale.US, "%.1f", posBefore),
                    hex(targetStep)));

            Integer bestRaw = firstNonNull(rawAllBefore, rawShadeBefore, rawPlainBefore);
            boolean rawInScale = bestRaw != null && bestRaw >= SHADE_POS_CLOSED && bestRaw <= SHADE_POS_OPEN;

            if (rawInScale && bestRaw == targetStep && (movingBefore == null || movingBefore != 1)) {
                if (!posValid || Math.abs(posBefore - targetPos) < 1.0f) {
                    c.note("already at target");
                    return Result.DONE;
                }
            } else if (!rawInScale && posValid && Math.abs(posBefore - targetPos) < 1.0f) {
                c.note("already at target");
                return Result.DONE;
            }

            boolean anyAccepted = false;
            boolean triedFloat = false;

            // If this head unit only reports a valid 0..100% float sensor (and no 1..26 step reading), try float first.
            if (!rawInScale && posValid && posId != null) {
                triedFloat = true;
                String st = c.access.status(posId, shadeZone);
                if (st == null || active(st)) {
                    if (c.writeFloatChecked(posId, shadeZone, targetPos)) {
                        anyAccepted = true;
                        if (waitSunshadeMove(c, shadeId, allZone, shadeZone, movingId, posId,
                                rawAllBefore, rawShadeBefore, rawPlainBefore, movingBefore, posBefore,
                                targetStep, targetPos, BACK_MS)) {
                            return Result.DONE;
                        }
                    }
                } else {
                    c.note("pos status " + st);
                }
            }

            // Step 1: Official Zeekr Settings protocol — 0x20080100 with step 26 (0x1a)=open / 1 (0x1)=closed.
            // 1a: VehicleZone.ALL (0x80000000) — exact WindowCloseSunCurtainRequest zone.
            if (c.writeZonedDirect(shadeId, allZone, targetStep)) {
                anyAccepted = true;
                if (waitSunshadeMove(c, shadeId, allZone, shadeZone, movingId, posId,
                        rawAllBefore, rawShadeBefore, rawPlainBefore, movingBefore, posBefore,
                        targetStep, targetPos, SUNSHADE_WAIT_MS)) {
                    return Result.DONE;
                }
            }

            // 1b: Roof shade zone (VehicleWindow.WINDOW_ROOF_ABAT_VENT = 0x8).
            if (shadeZone != allZone && c.writeZonedDirect(shadeId, shadeZone, targetStep)) {
                anyAccepted = true;
                if (waitSunshadeMove(c, shadeId, allZone, shadeZone, movingId, posId,
                        rawAllBefore, rawShadeBefore, rawPlainBefore, movingBefore, posBefore,
                        targetStep, targetPos, BACK_MS)) {
                    return Result.DONE;
                }
            }

            // 1c: Un-zoned 2-arg setFunctionValue(0x20080100, targetStep).
            if (c.writePlainDirect(shadeId, targetStep)) {
                anyAccepted = true;
                if (waitSunshadeMove(c, shadeId, allZone, shadeZone, movingId, posId,
                        rawAllBefore, rawShadeBefore, rawPlainBefore, movingBefore, posBefore,
                        targetStep, targetPos, BACK_MS)) {
                    return Result.DONE;
                }
            }

            // Step 2: Fallback to IBcm.BCM_FUNC_WINDOW (0x21030100) @ shadeZone (0x8) with WINDOW_OPEN(1)/WINDOW_CLOSE(0).
            if (winId != null) {
                Integer cmdConst = c.names.function("IBcm", open ? "WINDOW_OPEN" : "WINDOW_CLOSE");
                int cmdVal = cmdConst != null ? cmdConst : (open ? 1 : 0);
                if (c.writeZonedDirect(winId, shadeZone, cmdVal)) {
                    anyAccepted = true;
                    if (waitSunshadeMove(c, shadeId, allZone, shadeZone, movingId, posId,
                            rawAllBefore, rawShadeBefore, rawPlainBefore, movingBefore, posBefore,
                            targetStep, targetPos, BACK_MS)) {
                        return Result.DONE;
                    }
                }
            }

            // Step 3: Fallback to IBcm.BCM_FUNC_WINDOW_POS (0x21030300) @ shadeZone (0x8) 100f/0f if not already tried.
            if (!triedFloat && posId != null) {
                String st = c.access.status(posId, shadeZone);
                if (st == null || active(st)) {
                    if (c.writeFloatChecked(posId, shadeZone, targetPos)) {
                        anyAccepted = true;
                        if (waitSunshadeMove(c, shadeId, allZone, shadeZone, movingId, posId,
                                rawAllBefore, rawShadeBefore, rawPlainBefore, movingBefore, posBefore,
                                targetStep, targetPos, BACK_MS)) {
                            return Result.DONE;
                        }
                    }
                } else {
                    c.note("pos status " + st);
                }
            }

            if (!anyAccepted) {
                return Result.UNAVAILABLE;
            }
            // Some head units do not expose any shade position/moving sensor; if no sensor existed before and write succeeded, treat as DONE.
            if (bestRaw == null && !posValid && movingBefore == null) {
                c.note("accepted (position sensor not exposed during travel)");
                return Result.DONE;
            }
            return Result.NO_CHANGE;
        };
    }

    private static boolean isValidPercent(Float value) {
        return value != null && !Float.isNaN(value) && value >= 0f && value <= 100f;
    }

    private static Integer firstNonNull(Integer a, Integer b, Integer c) {
        if (a != null) {
            return a;
        }
        return b != null ? b : c;
    }

    private static Integer readShadeMoving(Car c, int movingId, int allZone) {
        Integer v = c.access.read(movingId);
        return v != null ? v : c.access.read(movingId, allZone);
    }

    private static boolean rawChanged(Integer before, Integer now, int targetStep) {
        if (now == null) {
            return false;
        }
        if (before != null) {
            return !now.equals(before);
        }
        return now == targetStep;
    }

    private static boolean waitSunshadeMove(Car c, int shadeId, int allZone, int shadeZone,
                                            int movingId, Integer posId,
                                            Integer rawAllBefore, Integer rawShadeBefore,
                                            Integer rawPlainBefore, Integer movingBefore,
                                            Float posBefore, int targetStep, float targetPos,
                                            long waitMs) {
        boolean posBeforeValid = isValidPercent(posBefore);
        for (long waited = BACK_STEP_MS; waited <= waitMs; waited += BACK_STEP_MS) {
            c.sleeper.sleep(BACK_STEP_MS);
            Integer rawAllNow = c.access.read(shadeId, allZone);
            Integer rawShadeNow = c.access.read(shadeId, shadeZone);
            Integer rawPlainNow = c.access.read(shadeId);
            Integer movingNow = readShadeMoving(c, movingId, allZone);
            Float posNow = posId == null ? null : c.access.readFloat(posId, shadeZone);

            boolean rawMoved = rawChanged(rawAllBefore, rawAllNow, targetStep)
                    || rawChanged(rawShadeBefore, rawShadeNow, targetStep)
                    || rawChanged(rawPlainBefore, rawPlainNow, targetStep);
            boolean motorMoving = movingNow != null && movingNow == 1
                    && (movingBefore == null || movingBefore != 1);
            boolean posMoved = isValidPercent(posNow) && (Math.abs(posNow - targetPos) < 1.0f
                    || (posBeforeValid && Math.abs(posNow - posBefore) >= 1.0f));
            if (rawMoved || motorMoving || posMoved) {
                c.note(String.format(Locale.US, "moving after %d ms (rawAll=%s raw0x8=%s mov=%s pos=%s)",
                        waited,
                        hex(rawAllNow),
                        hex(rawShadeNow),
                        hex(movingNow),
                        posNow == null ? "?" : String.format(Locale.US, "%.1f", posNow)));
                return true;
            }
        }
        return false;
    }

    /** 是 1 写 0，别的都写 1（360、充电灯语）。 */
    static Job onUnlessOn(String iface, String field, String zoneName) {
        return c -> {
            Integer id = c.function(field, iface);
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(zoneName);
            Integer cur = c.read(id, zone);
            return c.set(id, zone, cur != null && cur == 1 ? 0 : 1);
        };
    }

    /** 加热、通风：关 → 3 档 → 2 档 → 1 档 → 关；读到别的写 3 档。档位的值是功能号加 3、2、1。 */
    static Job levels(String iface, String field, String zoneName) {
        return c -> {
            Integer id = c.function(field, iface);
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(zoneName);
            return c.set(id, zone, nextLevel(id, c.read(id, zone)));
        };
    }

    /** 二排座椅加热两侧一起：照左边换到下一档，两侧写同一档。 */
    static Job rearSeatsHeat() {
        return c -> {
            Integer id = c.function("HVAC_FUNC_SEAT_HEATING", "IHvac");
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int left = c.zone(CarNames.ROW_2_LEFT);
            int v = nextLevel(id, c.read(id, left));
            Result l = c.set(id, left, v);
            Result r = c.set(id, c.zone(CarNames.ROW_2_RIGHT), v);
            return l == Result.DONE ? r : l;
        };
    }

    /** 座椅按摩：开关关着就打开、调到 3 档；已经 1 档就关开关；不然往下一档。 */
    static Job massage(String zoneName) {
        return c -> {
            Integer sw = c.function("HVAC_FUNC_SEAT_MASSAGE_SWITCH", "IHvac");
            Integer level = c.function("HVAC_FUNC_SEAT_MASSAGE", "IHvac");
            if (sw == null || level == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(zoneName);
            Integer on = c.read(sw, zone);
            Integer cur = c.read(level, zone);
            if (on == null || on == 0) {
                c.write(sw, zone, 1);
                return c.set(level, zone, level + 3);
            }
            if (cur != null && cur == level + 1) {
                return c.set(sw, zone, 0);
            }
            return c.set(level, zone, nextLevel(level, cur));
        };
    }

    /** 循环模式：自动 → 外循环 → 内循环 → 自动；读到别的写外循环。值是功能号加 3（自动）、2（外）、1（内）。 */
    static Job circulation() {
        return c -> {
            Integer id = c.function("HVAC_FUNC_CIRCULATION", "IHvac");
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.all();
            return c.set(id, zone, next(c.read(id, zone), id + 2, id + 3, id + 2, id + 1));
        };
    }

    /** 写一个固定的值（座椅恢复写 1）。 */
    static Job write(String iface, String field, String zoneName, int value) {
        return c -> {
            Integer id = c.function(field, iface);
            return id == null ? Result.UNAVAILABLE : c.set(id, c.zone(zoneName), value);
        };
    }

    /** 行车灯语：照位置灯那个开关现在的状态，日行灯、位置灯两个开关一起换（是 1 写 0，别的写 1）。 */
    static Job drivingLights() {
        return c -> {
            Integer day = c.function("BCM_FUNC_AUX_DAY_TI_RUNNG_LI_SWITCH", "ILamp");
            Integer position = c.function("BCM_FUNC_AUX_POSN_LAMP_SWITCH", "ILamp");
            if (day == null || position == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.all();
            Integer cur = c.read(position, zone);
            int v = cur != null && cur == 1 ? 0 : 1;
            c.write(day, zone, v);
            return c.set(position, zone, v);
        };
    }

    /**
     * 后雾灯闪烁（jlunnn 的 PR #160，项目所有者 2026-11-06 收录：从他的 7X-U 搬来，他在 7X 车上实测过）：
     * {@link Signal#REAR_FOG} 不带区域写，闪三下（亮 {@link #FOG_ON_MS}、灭 {@link #FOG_OFF_MS}，最后回到 0）。
     * 这是 hazard 式的行车灯语，不看车速、不看省电（跟行车灯语一样）；定时一串写，读回不像别的那样等满一秒，
     * 闪的时候每步读一笔记在 detail 里：有一下读到 1 就算闪成了；车机全部拒绝是做不了、受理了但一直读回原值是没生效。
     */
    static Job rearFogFlash() {
        return c -> {
            int id = Signal.REAR_FOG.id;
            Integer before = c.access.read(id);
            c.note("before " + hex(before));
            boolean accepted = false;
            boolean sawOn = false;
            for (int i = 0; i < FOG_FLASHES; i++) {
                boolean on = c.access.write(id, 1);
                accepted |= on;
                c.sleeper.sleep(FOG_ON_MS);
                Integer mid = c.access.read(id);
                boolean off = c.access.write(id, 0);
                accepted |= off;
                c.sleeper.sleep(FOG_OFF_MS);
                Integer after = c.access.read(id);
                sawOn |= mid != null && mid == 1;
                c.note("flash " + (i + 1) + ": on " + (on ? "ok" : "refused") + "->" + hex(mid)
                        + ", off " + (off ? "ok" : "refused") + "->" + hex(after));
            }
            if (!accepted) {
                return Result.UNAVAILABLE;
            }
            return sawOn ? Result.DONE : Result.NO_CHANGE;
        };
    }

    /**
     * 香氛：三个香槽有一个装了才算有。开关关着就打开、在用的那个香槽调到淡雅（{@link #FRAGRANCE_RECHECK_MS} 后开关还关着
     * 就再写一次）；开着就往下一档：淡雅 → 适中 → 馥郁 → 关，到关把开关也关掉。香槽、档位的值是各自的功能号加 1、2、3。
     */
    static Job fragrance() {
        return c -> {
            Integer sw = c.function("HVAC_FUNC_AIR_FRAGRANCE_SWITCH", "IHvac");
            Integer level = c.function("HVAC_FUNC_AIR_FRAGRANCE_LEVEL", "IFragrance", "IHvac");
            Integer slots = c.function("HVAC_FUNC_AIR_FRAGRANCE_SLOT", "IFragrance");
            Integer type = c.function("HVAC_FUNC_AIR_FRAGRANCE_TYPE_ID", "IFragrance");
            if (sw == null || level == null || slots == null || type == null) {
                return Result.UNAVAILABLE;
            }
            boolean fitted = false;
            int slot = 0;
            for (int n = 1; n <= 3; n++) {
                int s = slots + n;
                fitted |= fitted(c.access.read(type, s));
                Integer inUse = c.access.read(slots, s);
                if (inUse != null && inUse == 1 && slot == 0) {
                    slot = s;
                }
            }
            if (!fitted) {
                return Result.NOT_FITTED;
            }
            if (slot == 0) {
                slot = slots + 1;
            }
            Integer on = c.access.read(sw, 0);
            if (on == null || on == 0) {
                c.write(level, slot, level + 1);
                c.write(sw, 0, 1);
                c.sleeper.sleep(FRAGRANCE_RECHECK_MS);
                Integer again = c.access.read(sw, 0);
                if (again == null || again == 0) {
                    c.write(sw, 0, 1);
                    c.write(level, slot, level + 1);
                }
                return c.back(() -> c.access.read(sw, 0), 1, on);
            }
            int v = next(c.access.read(level, slot), level + 1, 0, level + 1, level + 2, level + 3);
            Result r = c.set(level, slot, v);
            if (v == 0) {
                c.write(sw, 0, 0);
            }
            return r;
        };
    }

    /** 切到一种驾驶模式（不带区域，本项目车上验证过的写法）。 */
    public static Job driveMode(int mode) {
        return c -> c.setPlain(Signal.DRIVE_MODE.id, mode);
    }

    /** 一键运动：不在运动就记下现在的模式、切运动；已经是运动就回到记下的（没记过是标准）。 */
    static Job sport() {
        return c -> {
            int id = Signal.DRIVE_MODE.id;
            Integer cur = c.access.read(id);
            if (cur != null && cur == Signal.DRIVE_MODE_SPORT) {
                return c.setPlain(id, c.memory.get(SPORT_SAVED, Signal.DRIVE_MODE_STANDARD));
            }
            if (cur != null) {
                c.memory.put(SPORT_SAVED, cur);
            }
            return c.setPlain(id, Signal.DRIVE_MODE_SPORT);
        };
    }

    static Job volume(int steps) {
        return volume(steps, AudioManager.STREAM_MUSIC);
    }

    static Job volume(int steps, int stream) {
        return c -> {
            AudioManager audio = c.app == null ? null : c.app.getSystemService(AudioManager.class);
            if (audio == null || steps == 0) {
                return Result.UNAVAILABLE;
            }
            int n = steps > 0 ? Math.min(steps, VOLUME_UP_MAX) : -steps;
            int direction = steps > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            for (int i = 0; i < n; i++) {
                audio.adjustSuggestedStreamVolume(direction, stream, AudioManager.FLAG_SHOW_UI);
                if (i + 1 < n) {
                    c.sleeper.sleep(VOLUME_GAP_MS);
                }
            }
            c.note("volume " + (steps > 0 ? "+" : "-") + n + " via the suggested stream " + stream);
            return Result.DONE;
        };
    }

    static Job temperature(int steps) {
        return temperature(steps, true, CarNames.DRIVER, CarNames.PASSENGER);
    }

    static Job temperature(int steps, boolean open, String... zoneNames) {
        return c -> {
            Integer id = c.function(TEMP_FIELD, "IHvac");
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int first = c.zone(zoneNames[0]);
            Float now = c.access.readFloat(id, first);
            if (now == null) {
                c.note("temperature unreadable");
                return Result.UNAVAILABLE;
            }
            float to = nextTemperature(now, steps);
            c.note(String.format(Locale.US, "temperature %.1f -> %.1f", now, to));
            if (to == now) {
                return Result.DONE;
            }
            if (open) {
                openClimate(c, c.zone(CarNames.ROW_1));
            }
            boolean accepted = true;
            for (String name : zoneNames) {
                accepted &= c.access.writeFloat(id, c.zone(name), to);
            }
            c.note(accepted ? "written" : "refused");
            if (!accepted) {
                return Result.UNAVAILABLE;
            }
            for (long n = BACK_MS / BACK_STEP_MS, waited = BACK_STEP_MS; n > 0; n--, waited += BACK_STEP_MS) {
                c.sleeper.sleep(BACK_STEP_MS);
                Float seen = c.access.readFloat(id, first);
                if (seen != null && Math.abs(seen - to) < 0.01f) {
                    c.note("back after " + waited + " ms");
                    return Result.DONE;
                }
            }
            c.note("not back after " + BACK_MS + " ms");
            return Result.NO_CHANGE;
        };
    }

    /**
     * 先开空调：电源按排读写（前排 {@link CarNames#ROW_1}、二排 {@link CarNames#ROW_2}），读到的不是开着（1）就写开。
     * 车上开、关空调变的是排的区域；按主驾、副驾的座位读一直是 0，看不出开没开（澳洲 7X 车主实测，PR #145）。
     */
    static void openClimate(Car c, int row) {
        Integer power = c.function("HVAC_FUNC_POWER", "IHvac");
        if (power == null) {
            return;
        }
        Integer on = c.read(power, row);
        if (on == null || on != 1) {
            c.write(power, row, 1);
        }
    }

    /** 切到舒适驾驶模式（Ready-to-Drive / Valet 共用）。 */
    public static Job driveModeComfort() {
        return driveMode(Signal.DRIVE_MODE_COMFORT);
    }

    /** Sentinel level requesting Zeekr native Auto seat ventilation instead of manual levels 1..3. */
    public static final int SEAT_VENT_AUTO = -1;
    /** Sentinel level requesting Zeekr native Auto seat heating instead of manual levels 1..3. */
    public static final int SEAT_HEAT_AUTO = -1;

    /**
     * Option 2B delta-based manual fan speed ({@code 1..9}) on car entry after Smart Climate Hold
     * disables HVAC {@code AUTO}: blasts up to Level 9 when cabin is still far from target,
     * tapering smoothly down to Level 2 once near target.
     */
    public static int computeHandoffFanSpeed(float targetTempC, Float cabinTempC) {
        if (cabinTempC == null || Float.isNaN(cabinTempC)) {
            return 3;
        }
        float delta = Math.abs(cabinTempC - targetTempC);
        if (delta >= 6.0f) return 9;
        if (delta >= 4.0f) return 7;
        if (delta >= 2.5f) return 5;
        if (delta >= 1.0f) return 3;
        return 2;
    }

    /** True when parked Smart Cool/Heat is still in its rapid blast phase (cabin hasn't reached target). */
    public static boolean isRapidClimateNeeded(float targetTempC, String mode, Float cabinTempC, Boolean rapidHint) {
        if (rapidHint != null) {
            return rapidHint;
        }
        if (cabinTempC == null || Float.isNaN(cabinTempC)) {
            return true;
        }
        if ("heat".equalsIgnoreCase(mode)) {
            return cabinTempC < targetTempC - 0.5f;
        }
        return cabinTempC > targetTempC + 0.5f;
    }

    /**
     * Parked Smart Cool/Heat local boost (when head unit is awake during Sentry / remote pre-cool):
     * always locks inner air recirculation (with Front Defrost safety guard) and blasts Fan Level 9
     * while in rapid phase (stepping down to calm Level 3 once target temp is reached).
     */
    public static Job parkedClimateBoost(float targetTempC, String mode, Float cabinTempC, Boolean rapidHint) {
        return c -> {
            int row1 = c.zone(CarNames.ROW_1);
            boolean rapid = isRapidClimateNeeded(targetTempC, mode, cabinTempC, rapidHint);
            int targetFan = rapid ? 9 : 3;

            Integer autoId = c.function("HVAC_FUNC_AUTO", "IHvac");
            boolean autoOff = disableHvacAuto(c, autoId, row1);

            boolean fanOk = false;
            Integer fanId = c.function("HVAC_FUNC_FAN_SPEED", "IHvac");
            if (fanId != null) {
                int fanVal = fanId + targetFan;
                fanOk = c.write(fanId, row1, fanVal) || c.write(fanId, c.all(), fanVal);
            }

            Integer curCirc = value(c, Target.CIRCULATION);
            Result recircRes;
            if (curCirc != null && curCirc == CIRCULATION_INNER) {
                recircRes = Result.DONE;
            } else {
                recircRes = set(c, Target.CIRCULATION, CIRCULATION_INNER, curCirc);
            }

            c.note(String.format(Locale.US, "parkedBoost mode=%s rapid=%b autoOff=%b fan=%d(%b) recirc=%s",
                    mode, rapid, autoOff, targetFan, fanOk, recircRes));
            return (fanOk || recircRes == Result.DONE) ? Result.DONE : recircRes;
        };
    }

    /** Backwards-compatible 1-arg overload using default mid-low handoff fan speed (3). */
    public static Job climateHandoff(float targetTempC) {
        return climateHandoff(targetTempC, null);
    }

    /**
     * 远程预冷/预热无缝接力（Smart Heat/Cool Handoff）：上车时把手机设定的目标温度交给车机原生空调
     * 持续保持（开启前排电源 + 关闭 AUTO + 写入主副驾温度 + 按温差设手动风量 + 切到内循环 + 主驾座椅通风切回自动），
     * 直到车主在车内手动关闭空调。
     */
    public static Job climateHandoff(float targetTempC, Float cabinTempC) {
        return c -> {
            float to = Math.round(Math.max(TEMP_MIN, Math.min(TEMP_MAX, targetTempC)) * 2f) / 2f;
            int row1 = c.zone(CarNames.ROW_1);
            openClimate(c, row1);

            Integer autoId = c.function("HVAC_FUNC_AUTO", "IHvac");
            boolean autoOff = disableHvacAuto(c, autoId, row1);

            Integer tempId = c.function(TEMP_FIELD, "IHvac");
            if (tempId == null) {
                return Result.UNAVAILABLE;
            }
            int drv = c.zone(CarNames.DRIVER);
            int pas = c.zone(CarNames.PASSENGER);
            boolean drvOk = c.access.writeFloat(tempId, drv, to);
            boolean pasOk = c.access.writeFloat(tempId, pas, to);
            if (!drvOk && !pasOk) {
                c.note(String.format(Locale.US, "handoff %.1fC drv=%b pas=%b autoOff=%b", to, drvOk, pasOk, autoOff));
                return Result.UNAVAILABLE;
            }
            boolean tempReadback = false;
            for (long n = BACK_MS / BACK_STEP_MS, waited = BACK_STEP_MS; n > 0; n--, waited += BACK_STEP_MS) {
                c.sleeper.sleep(BACK_STEP_MS);
                Float seen = c.access.readFloat(tempId, drv);
                if (seen != null && Math.abs(seen - to) < 0.05f) {
                    c.note("temp back after " + waited + " ms");
                    tempReadback = true;
                    break;
                }
            }
            if (!tempReadback) {
                c.sleeper.sleep(BACK_STEP_MS);
            }

            // Set delta-based manual fan speed (1..9) since AUTO is disabled.
            int fanStep = computeHandoffFanSpeed(to, cabinTempC);
            boolean fanOk = false;
            Integer fanId = c.function("HVAC_FUNC_FAN_SPEED", "IHvac");
            if (fanId != null) {
                int fanVal = fanId + fanStep;
                fanOk = c.write(fanId, row1, fanVal) || c.write(fanId, c.all(), fanVal);
            }

            // Switch air intake to inner recirculation (respecting Front Defrost safety guard)
            // instead of leaving Zeekr HVAC on "A" (auto circulation) which lets city fumes in.
            Integer curCirc = value(c, Target.CIRCULATION);
            Result recircRes;
            if (curCirc != null && curCirc == CIRCULATION_INNER) {
                recircRes = Result.DONE;
            } else {
                recircRes = set(c, Target.CIRCULATION, CIRCULATION_INNER, curCirc);
            }

            // Return driver seat thermal mode from parked boost back to Zeekr native Auto:
            // if seat heating was active (Smart Heat), switch seat heating to native Auto;
            // otherwise (Smart Cool / neutral), switch seat ventilation to native Auto.
            Integer heatId = c.function("HVAC_FUNC_SEAT_HEATING", "IHvac");
            boolean driverHeatWasActive = heatId != null && isSeatLevelActive(c.read(heatId, drv), heatId);
            boolean seatAutoOk = driverHeatWasActive
                    ? setSeatHeatAuto(c, drv)
                    : setSeatVentAuto(c, drv);

            // Re-assert AUTO=0 if writing temp or waking HVAC re-enabled AUTO mode.
            if (autoId != null) {
                Integer autoNow = c.read(autoId, row1);
                if (autoNow != null && autoNow == 1) {
                    autoOff = disableHvacAuto(c, autoId, row1);
                }
            }

            c.note(String.format(Locale.US, "handoff %.1fC drv=%b pas=%b autoOff=%b fan=%d(%b) recirc=%s %s=%b",
                    to, drvOk, pasOk, autoOff, fanStep, fanOk, recircRes,
                    driverHeatWasActive ? "seatHeatAuto" : "seatVentAuto", seatAutoOk));
            return Result.DONE;
        };
    }

    private static boolean disableHvacAuto(Car c, Integer autoId, int row1) {
        if (autoId == null) {
            return false;
        }
        if (c.write(autoId, row1, 0)) {
            return true;
        }
        if (c.write(autoId, c.all(), 0)) {
            return true;
        }
        return c.access.write(autoId, 0);
    }

    private static volatile java.util.Map<String, Integer> cachedHvacSeatVentFields;
    private static volatile boolean loggedSeatVentProbeOnce;

    /** Reflects all {@code public static int} fields containing {@code SEAT} or {@code VENT} on ECARX {@code IHvac}. */
    static java.util.Map<String, Integer> discoverHvacSeatVentConstants() {
        java.util.Map<String, Integer> cached = cachedHvacSeatVentFields;
        if (cached != null) {
            return cached;
        }
        java.util.TreeMap<String, Integer> found = new java.util.TreeMap<>();
        try {
            Class<?> cls = Class.forName("com.ecarx.xui.adaptapi.car.hvac.IHvac");
            for (java.lang.reflect.Field f : cls.getFields()) {
                int mod = f.getModifiers();
                if (!java.lang.reflect.Modifier.isStatic(mod) || f.getType() != int.class) {
                    continue;
                }
                String name = f.getName();
                if (name.contains("SEAT") || name.contains("VENT")) {
                    try {
                        found.put(name, f.getInt(null));
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
            // Host JVM unit tests without BOOTCLASSPATH IHvac
        }
        cachedHvacSeatVentFields = found;
        return found;
    }

    /** True when an {@code IHvac} constant name represents an Auto Seat Ventilation function ID. */
    static boolean isAutoSeatVentFunctionName(String name) {
        if (name == null || !name.startsWith("HVAC_FUNC_")) return false;
        if (name.contains("AIRVENT") || name.contains("TIME") || name.contains("HEAT") || name.contains("MASSAGE")) {
            return false;
        }
        return name.contains("AUTO") && name.contains("VENT");
    }

    /** True when an {@code IHvac} constant name represents an Auto level value for {@code HVAC_FUNC_SEAT_VENTILATION}. */
    static boolean isAutoSeatVentValueName(String name) {
        if (name == null || name.startsWith("HVAC_FUNC_")) return false;
        if (name.contains("AIRVENT") || name.contains("TIME") || name.contains("HEAT") || name.contains("MASSAGE")) {
            return false;
        }
        return name.contains("AUTO") && name.contains("VENT");
    }

    /**
     * Switches a seat's ventilation to Zeekr native Auto mode via ECARX {@code IHvac} reflection.
     * Verified on Zeekr 7X via live {@code IHvac} probe: {@code HVAC_FUNC_SEAT_VENTILATION}
     * ({@code 0x10050100}) accepts {@code SEAT_VENTILATION_LEVEL_AUTO} ({@code 0x1005010F} =
     * {@code funcId + 0x0F}), whereas {@code HVAC_FUNC_AUTO_SEAT_VENTILATION} ({@code 0x10050300})
     * reports {@code 0xFF} (unsupported) and must only be used as a last-resort fallback.
     */
    static boolean setSeatVentAuto(Car c, int zone) {
        java.util.Map<String, Integer> discovered = discoverHvacSeatVentConstants();

        // 1. Primary Zeekr 7X path: write SEAT_VENTILATION_LEVEL_AUTO (0x1005010F / ventId + 0x0F)
        // directly to HVAC_FUNC_SEAT_VENTILATION (0x10050100).
        Integer ventId = c.function("HVAC_FUNC_SEAT_VENTILATION", "IHvac");
        if (ventId != null) {
            java.util.LinkedHashMap<String, Integer> valCandidates = new java.util.LinkedHashMap<>();
            String[] knownVals = {
                    "SEAT_VENTILATION_LEVEL_AUTO",
                    "SEAT_VENTILATION_AUTO",
                    "HVAC_SEAT_VENTILATION_AUTO"
            };
            for (String name : knownVals) {
                Integer v = c.function(name, "IHvac");
                if (v != null) {
                    valCandidates.put(name, v);
                }
            }
            for (java.util.Map.Entry<String, Integer> e : discovered.entrySet()) {
                if (isAutoSeatVentValueName(e.getKey())) {
                    valCandidates.putIfAbsent(e.getKey(), e.getValue());
                }
            }
            // Fallback to the verified Zeekr/ECARX offset (ventId + 0x0F = 0x1005010F) if reflection missed the field.
            valCandidates.putIfAbsent("SEAT_VENTILATION_LEVEL_AUTO_OFFSET", ventId + 0x0F);

            for (java.util.Map.Entry<String, Integer> e : valCandidates.entrySet()) {
                int val = e.getValue();
                boolean ok = c.write(ventId, zone, val);
                c.note("seatVentAuto(lvl " + e.getKey() + "=" + hex(val) + ")=" + ok);
                if (ok) {
                    logSeatVentProbeOnce(c, zone, discovered);
                    return true;
                }
            }
        }

        // 2. Last-resort fallback for other ECARX firmwares exposing a dedicated boolean auto function.
        java.util.LinkedHashMap<String, Integer> fnCandidates = new java.util.LinkedHashMap<>();
        String[] knownFns = {
                "HVAC_FUNC_AUTO_SEAT_VENTILATION",
                "HVAC_FUNC_AUTO_SEAT_VENTILATION_SWITCH",
                "HVAC_FUNC_SEAT_VENTILATION_AUTO",
                "HVAC_FUNC_SEAT_VENTILATION_AUTO_SWITCH"
        };
        for (String name : knownFns) {
            Integer id = c.function(name, "IHvac");
            if (id != null) {
                fnCandidates.put(name, id);
            }
        }
        for (java.util.Map.Entry<String, Integer> e : discovered.entrySet()) {
            if (isAutoSeatVentFunctionName(e.getKey())) {
                fnCandidates.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        for (java.util.Map.Entry<String, Integer> e : fnCandidates.entrySet()) {
            int fnId = e.getValue();
            Integer cur = c.read(fnId, zone);
            if (cur != null && cur == 0xFF) {
                continue;
            }
            boolean ok = c.write(fnId, zone, 1) || c.write(fnId, c.all(), 1);
            c.note("seatVentAuto(" + e.getKey() + "=" + hex(fnId) + ")=" + ok);
            if (ok) {
                logSeatVentProbeOnce(c, zone, discovered);
                return true;
            }
        }

        logSeatVentProbeOnce(c, zone, discovered);
        c.note("seatVentAuto=unavailable");
        return false;
    }

    /** True when an {@code IHvac} constant name represents an Auto Seat Heating function ID. */
    static boolean isAutoSeatHeatFunctionName(String name) {
        if (name == null || !name.startsWith("HVAC_FUNC_")) return false;
        if (name.contains("TIME") || name.contains("VENT") || name.contains("MASSAGE")
                || name.contains("STEER") || name.contains("BACK") || name.contains("CUSH")) {
            return false;
        }
        return name.contains("AUTO") && name.contains("SEAT") && name.contains("HEAT");
    }

    /** True when an {@code IHvac} constant name represents an Auto level value for {@code HVAC_FUNC_SEAT_HEATING}. */
    static boolean isAutoSeatHeatValueName(String name) {
        if (name == null || name.startsWith("HVAC_FUNC_")) return false;
        if (name.contains("TIME") || name.contains("VENT") || name.contains("MASSAGE")
                || name.contains("STEER") || name.contains("BACK") || name.contains("CUSH")) {
            return false;
        }
        return name.contains("AUTO") && name.contains("SEAT") && name.contains("HEAT");
    }

    /**
     * Switches a seat's heating to Zeekr native Auto mode via ECARX {@code IHvac} reflection.
     * Verified on Zeekr 7X via live {@code IHvac} probe: {@code HVAC_FUNC_SEAT_HEATING}
     * ({@code 0x10050200}) accepts {@code SEAT_HEATING_LEVEL_AUTO} ({@code 0x1005020F} =
     * {@code funcId + 0x0F}), whereas {@code HVAC_FUNC_AUTO_SEAT_HEATING} ({@code 0x10050500})
     * reports {@code 0xFF} (unsupported) and is only tried as a last-resort fallback.
     */
    static boolean setSeatHeatAuto(Car c, int zone) {
        java.util.Map<String, Integer> discovered = discoverHvacSeatVentConstants();

        // 1. Primary Zeekr 7X path: write SEAT_HEATING_LEVEL_AUTO (0x1005020F / heatId + 0x0F)
        // directly to HVAC_FUNC_SEAT_HEATING (0x10050200).
        Integer heatId = c.function("HVAC_FUNC_SEAT_HEATING", "IHvac");
        if (heatId != null) {
            java.util.LinkedHashMap<String, Integer> valCandidates = new java.util.LinkedHashMap<>();
            String[] knownVals = {
                    "SEAT_HEATING_LEVEL_AUTO",
                    "SEAT_HEATING_AUTO",
                    "HVAC_SEAT_HEATING_AUTO"
            };
            for (String name : knownVals) {
                Integer v = c.function(name, "IHvac");
                if (v != null) {
                    valCandidates.put(name, v);
                }
            }
            for (java.util.Map.Entry<String, Integer> e : discovered.entrySet()) {
                if (isAutoSeatHeatValueName(e.getKey())) {
                    valCandidates.putIfAbsent(e.getKey(), e.getValue());
                }
            }
            // Fallback to the verified Zeekr/ECARX offset (heatId + 0x0F = 0x1005020F) if reflection missed the field.
            valCandidates.putIfAbsent("SEAT_HEATING_LEVEL_AUTO_OFFSET", heatId + 0x0F);

            for (java.util.Map.Entry<String, Integer> e : valCandidates.entrySet()) {
                int val = e.getValue();
                boolean ok = c.write(heatId, zone, val);
                c.note("seatHeatAuto(lvl " + e.getKey() + "=" + hex(val) + ")=" + ok);
                if (ok) {
                    return true;
                }
            }
        }

        // 2. Last-resort fallback for other ECARX firmwares exposing a dedicated boolean auto function.
        java.util.LinkedHashMap<String, Integer> fnCandidates = new java.util.LinkedHashMap<>();
        String[] knownFns = {
                "HVAC_FUNC_AUTO_SEAT_HEATING",
                "HVAC_FUNC_AUTO_SEAT_HEATING_SWITCH",
                "HVAC_FUNC_SEAT_HEATING_AUTO",
                "HVAC_FUNC_SEAT_HEATING_AUTO_SWITCH"
        };
        for (String name : knownFns) {
            Integer id = c.function(name, "IHvac");
            if (id != null) {
                fnCandidates.put(name, id);
            }
        }
        for (java.util.Map.Entry<String, Integer> e : discovered.entrySet()) {
            if (isAutoSeatHeatFunctionName(e.getKey())) {
                fnCandidates.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        for (java.util.Map.Entry<String, Integer> e : fnCandidates.entrySet()) {
            int fnId = e.getValue();
            Integer cur = c.read(fnId, zone);
            if (cur != null && cur == 0xFF) {
                continue;
            }
            boolean ok = c.write(fnId, zone, 1) || c.write(fnId, c.all(), 1);
            c.note("seatHeatAuto(" + e.getKey() + "=" + hex(fnId) + ")=" + ok);
            if (ok) {
                return true;
            }
        }

        c.note("seatHeatAuto=unavailable");
        return false;
    }

    private static void logSeatVentProbeOnce(Car c, int zone, java.util.Map<String, Integer> discovered) {
        if (loggedSeatVentProbeOnce) return;
        loggedSeatVentProbeOnce = true;
        StringBuilder sb = new StringBuilder("IHvac seat/vent probe:");
        int shown = 0;
        for (java.util.Map.Entry<String, Integer> e : discovered.entrySet()) {
            if (!e.getKey().contains("VENT")) continue;
            if (shown++ >= 24) {
                sb.append(" ...(+").append(discovered.size() - shown + 1).append(')');
                break;
            }
            int id = e.getValue();
            sb.append(' ').append(e.getKey()).append('=').append(hex(id));
            if (e.getKey().startsWith("HVAC_FUNC_")) {
                Integer cur = c.read(id, zone);
                if (cur != null) {
                    sb.append("[drv=").append(hex(cur)).append(']');
                }
            }
        }
        if (shown == 0) {
            sb.append(" none");
        }
        BlackBox.note(sb.toString());
    }

    /**
     * Builds a diagnostic dump of all ECARX {@code IHvac} constants containing {@code SEAT} or {@code VENT},
     * along with live {@code DRIVER} readback values for every {@code HVAC_FUNC_*} ID.
     */
    public static String hvacSeatVentDiagnostics(CarAccess access) {
        java.util.Map<String, Integer> fields = discoverHvacSeatVentConstants();
        if (fields.isEmpty()) {
            return "  (IHvac not available on this device / no SEAT|VENT constants)\n";
        }
        int drv = CarNames.zone(CarNames.DRIVER);
        int all = CarNames.zone(CarNames.ALL);
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : fields.entrySet()) {
            String name = e.getKey();
            int val = e.getValue();
            sb.append("  ").append(name).append(" = ").append(hex(val));
            if (access != null && name.startsWith("HVAC_FUNC_")) {
                Integer drvVal = null;
                Integer allVal = null;
                try {
                    drvVal = access.read(val, drv);
                } catch (Throwable ignored) {
                }
                if (drvVal == null) {
                    try {
                        allVal = access.read(val, all);
                    } catch (Throwable ignored) {
                    }
                }
                if (drvVal != null) {
                    sb.append("  [drv=").append(hex(drvVal)).append(" (").append(drvVal).append(")]");
                } else if (allVal != null) {
                    sb.append("  [all=").append(hex(allVal)).append(" (").append(allVal).append(")]");
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Verified Zeekr 7X optical rainfall sensor ({@code IVehicle.SETTING_FUNC_OMS_DETECTION_RAIN_FALL_STATUS}: 0=dry, 1..10=rain). */
    static final int RAIN_FALL_STATUS_ID = 0x20314900;
    /** Verified Zeekr 7X AUTO-wiper stalk indicator ({@code IVehicle.SETTING_FUNC_RAIN_SNSR_TO_HMI_STS}: 1=AUTO, 0=OFF/LOW/HIGH). */
    static final int RAIN_SENSOR_AUTO_STALK_ID = 0x20311C00;

    /** Snapshot of the calibrated Zeekr 7X optical rainfall sensor and AUTO-wiper stalk state. */
    public static final class RainSensorReading {
        public final Boolean rainActive;
        public final Boolean autoWiperStalkOn;

        public RainSensorReading(Boolean rainActive, Boolean autoWiperStalkOn) {
            this.rainActive = rainActive;
            this.autoWiperStalkOn = autoWiperStalkOn;
        }
    }

    private static volatile java.util.Map<String, Integer> cachedRainWiperFields;
    private static volatile java.util.List<java.util.Map.Entry<String, Integer>> cachedReadableWashIds;
    private static volatile java.util.List<java.util.Map.Entry<String, Integer>> cachedAllReadableRainWiperIds;
    private static final Object RAIN_LOG_LOCK = new Object();
    private static final int RAIN_TRANSITION_LOG_MAX = 80;
    private static final java.util.Map<String, String> rainLastSeenValues = new java.util.LinkedHashMap<>();
    private static final java.util.ArrayDeque<String> rainTransitionLog = new java.util.ArrayDeque<>();

    /** Reflects {@code public static int} fields containing {@code WIPER}, {@code RAIN}, {@code WASH}, {@code SPRAY}, or {@code FLUID}. */
    static java.util.Map<String, Integer> discoverRainWiperConstants() {
        java.util.Map<String, Integer> cached = cachedRainWiperFields;
        if (cached != null) {
            return cached;
        }
        java.util.TreeMap<String, Integer> found = new java.util.TreeMap<>();
        String[] classNames = {
                "com.ecarx.xui.adaptapi.car.sensor.ISensor",
                "com.ecarx.xui.adaptapi.car.sensor.ISensorEvent",
                "com.ecarx.xui.adaptapi.car.vehicle.IVehicle",
                "com.ecarx.xui.adaptapi.car.vehicle.IBcm",
                "com.ecarx.xui.adaptapi.car.vehicle.IWiper"
        };
        for (String fqcn : classNames) {
            try {
                Class<?> cls = Class.forName(fqcn);
                String simple = cls.getSimpleName();
                for (java.lang.reflect.Field f : cls.getFields()) {
                    int mod = f.getModifiers();
                    if (!java.lang.reflect.Modifier.isStatic(mod) || f.getType() != int.class) {
                        continue;
                    }
                    String name = f.getName();
                    if (name.contains("WIPER") || name.contains("RAIN")
                            || name.contains("WASH") || name.contains("SPRAY")
                            || name.contains("FLUID")) {
                        try {
                            found.put(simple + "." + name, f.getInt(null));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Class absent on this Zeekr OS build or host JVM unit test
            }
        }
        cachedRainWiperFields = found;
        return found;
    }

    /**
     * Pure filter selecting runtime front-wiper activity / rain-sensor IDs while excluding static
     * user settings (sensitivity, service mode, auto-wiper enable/HMI indicator, rear wiper, washer).
     */
    static boolean isWiperOrRainRuntimeCandidate(String qualifiedName) {
        if (qualifiedName == null) return false;
        String upper = qualifiedName.toUpperCase(Locale.US);
        if (upper.contains("REAR") || upper.contains("SENSITIV") || upper.contains("SERVICE")
                || upper.contains("MAINT") || upper.contains("WASH") || upper.contains("SWITCH")
                || upper.contains("ENABLE") || upper.contains("HEAT") || upper.contains("DEFROST")
                || upper.contains("PARK") || upper.contains("FOLD") || upper.contains("MIRROR")
                || upper.contains("DELAY") || upper.contains("THRESHOLD") || upper.contains("AUTO_WIPER")
                || upper.contains("OFFSET") || upper.contains("FAULT") || upper.contains("ERROR")
                || upper.contains("CLOSE_WINDOW") || upper.contains("RAIN_CLOSE")
                || upper.contains("TO_HMI_STS") || upper.contains("SPRAY") || upper.contains("FLUID")) {
            return false;
        }
        if (upper.startsWith("ISENSOR.SENSOR_TYPE_")) {
            return upper.contains("RAIN") || upper.contains("WIPER");
        }
        if (upper.contains("_FUNC_")) {
            return (upper.contains("WIPER") && (upper.contains("STATE") || upper.contains("STATUS")
                    || upper.contains("STS") || upper.contains("GEAR") || upper.contains("SPEED")
                    || upper.contains("ACTIVE") || upper.contains("FRONT")))
                    || (upper.contains("RAIN") && (upper.contains("STATE") || upper.contains("STATUS")
                    || upper.contains("STS") || upper.contains("LEVEL") || upper.contains("SENSOR")));
        }
        return false;
    }

    /**
     * Pure decoder deciding whether a live ECARX wiper/rain readback indicates active rain or
     * wiping (filtering out unavailable markers such as {@code 0xFF} / {@code -1} / {@code NaN}).
     */
    static boolean isWiperOrRainReadingActive(int funcId, Integer rawInt, Float rawFloat) {
        if (rawInt != null) {
            int v = rawInt;
            if (v == 0 || v == -1 || v == 0xFF || v == Integer.MIN_VALUE || v == Integer.MAX_VALUE) {
                return false;
            }
            if (funcId > 0 && v >= funcId && v <= funcId + 0x20) {
                return (v - funcId) > 0;
            }
            return v >= 1 && v <= 10;
        }
        if (rawFloat != null && !Float.isNaN(rawFloat) && !Float.isInfinite(rawFloat)) {
            return rawFloat > 0.5f && rawFloat < 100f;
        }
        return false;
    }

    /** Pure decoder for calibrated Zeekr 7X {@code SETTING_FUNC_OMS_DETECTION_RAIN_FALL_STATUS} (0=dry, 1..10=wet). */
    static Boolean decodeRainFallStatus(Integer rawInt) {
        if (rawInt == null) return null;
        int v = rawInt;
        if (v == 0) return Boolean.FALSE;
        if (v >= 1 && v <= 10) return Boolean.TRUE;
        return null;
    }

    /** Pure decoder for calibrated Zeekr 7X {@code SETTING_FUNC_RAIN_SNSR_TO_HMI_STS} (1=AUTO stalk, 0=OFF/LOW/HIGH). */
    static Boolean decodeAutoWiperStalkOn(Integer rawInt) {
        if (rawInt == null) return null;
        int v = rawInt;
        if (v == 0) return Boolean.FALSE;
        if (v == 1) return Boolean.TRUE;
        return null;
    }

    private static String formatRainWiperSample(Integer rawInt, Float rawFloat) {
        boolean hasInt = rawInt != null && rawInt != 0xFF && rawInt != -1 && rawInt != Integer.MIN_VALUE;
        boolean hasFloat = rawFloat != null && !Float.isNaN(rawFloat) && !Float.isInfinite(rawFloat);
        if (hasInt && hasFloat) {
            return hex(rawInt) + "(" + rawInt + ")/" + String.format(Locale.US, "%.2f", rawFloat);
        }
        if (hasInt) {
            return hex(rawInt) + "(" + rawInt + ")";
        }
        if (hasFloat) {
            return String.format(Locale.US, "%.2f", rawFloat);
        }
        return null;
    }

    /** Records initial dry baseline and every subsequent value transition in an in-memory ring buffer. */
    static void recordRainWiperObservation(String qname, String formattedValue) {
        if (qname == null || formattedValue == null) {
            return;
        }
        String ts = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
        synchronized (RAIN_LOG_LOCK) {
            String prev = rainLastSeenValues.get(qname);
            if (prev == null) {
                rainLastSeenValues.put(qname, formattedValue);
                if (rainTransitionLog.size() >= RAIN_TRANSITION_LOG_MAX) {
                    rainTransitionLog.pollFirst();
                }
                rainTransitionLog.addLast(ts + "  BASE    " + qname + " = " + formattedValue);
            } else if (!prev.equals(formattedValue)) {
                rainLastSeenValues.put(qname, formattedValue);
                if (rainTransitionLog.size() >= RAIN_TRANSITION_LOG_MAX) {
                    rainTransitionLog.pollFirst();
                }
                rainTransitionLog.addLast(ts + "  CHANGE  " + qname + ": " + prev + " -> " + formattedValue);
            }
        }
    }

    private static Integer readFuncWithFallback(CarAccess access, int id, int allZone) {
        Integer v = null;
        try { v = access.read(id, allZone); } catch (Throwable ignored) {}
        if (v == null) {
            try { v = access.read(id); } catch (Throwable ignored) {}
        }
        return v;
    }

    /**
     * Passive calibration sampler: reads every readable ECARX {@code WIPER}/{@code RAIN}/{@code WASH}/{@code SPRAY}/{@code FLUID}
     * {@code _FUNC_} / {@code SENSOR_TYPE_} property (without filtering candidates) on the
     * {@code SmartButtonCar} worker thread and logs any value transitions for DiagnosticsCollector.
     */
    public static void sampleAllRainWiperChanges(Context app, Runnable onDone) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            if (access != null && !UserExit.isExited(app)) {
                int all = CarNames.zone(CarNames.ALL);
                java.util.List<java.util.Map.Entry<String, Integer>> cachedList = cachedAllReadableRainWiperIds;
                Iterable<java.util.Map.Entry<String, Integer>> candidates =
                        cachedList != null ? cachedList : discoverRainWiperConstants().entrySet();
                java.util.List<java.util.Map.Entry<String, Integer>> discoveredReadable =
                        cachedList == null ? new ArrayList<>() : null;
                for (java.util.Map.Entry<String, Integer> e : candidates) {
                    String qname = e.getKey();
                    if (cachedList == null
                            && !qname.contains("SENSOR_TYPE_")
                            && !qname.contains("_FUNC_")) {
                        continue;
                    }
                    int id = e.getValue();
                    Integer rawInt = null;
                    Float rawFloat = null;
                    try {
                        if (qname.startsWith("ISensor.")) {
                            rawInt = access.sensorEvent(id);
                            rawFloat = access.sensor(id);
                        } else {
                            rawInt = readFuncWithFallback(access, id, all);
                        }
                    } catch (Throwable ignored) {
                    }
                    String formatted = formatRainWiperSample(rawInt, rawFloat);
                    if (formatted != null) {
                        if (discoveredReadable != null) {
                            discoveredReadable.add(e);
                        }
                        recordRainWiperObservation(qname, formatted);
                    }
                }
                if (discoveredReadable != null && !discoveredReadable.isEmpty()) {
                    cachedAllReadableRainWiperIds = java.util.Collections.unmodifiableList(discoveredReadable);
                }
            }
            if (onDone != null) {
                back.post(onDone);
            }
        });
    }

    /** Diagnostic dump of all discovered ECARX {@code WIPER}/{@code RAIN}/{@code WASH}/{@code SPRAY} constants, live readbacks, and transitions. */
    public static String rainWiperDiagnostics(CarAccess access) {
        java.util.Map<String, Integer> fields = discoverRainWiperConstants();
        if (fields.isEmpty()) {
            return "  (no ECARX WIPER/RAIN/WASH constants found)\n";
        }
        int all = CarNames.zone(CarNames.ALL);
        StringBuilder sb = new StringBuilder();
        StringBuilder enumSb = new StringBuilder();
        int enumCount = 0;
        for (java.util.Map.Entry<String, Integer> e : fields.entrySet()) {
            String qname = e.getKey();
            int id = e.getValue();
            boolean isFuncOrSensor = qname.contains("SENSOR_TYPE_") || qname.contains("_FUNC_");
            if (!isFuncOrSensor) {
                if (enumCount < 120) {
                    enumCount++;
                    enumSb.append("  ").append(qname).append(" = ").append(hex(id))
                            .append(" (").append(id).append(")\n");
                }
                continue;
            }
            sb.append("  ").append(qname).append(" = ").append(hex(id));
            if (id == RAIN_FALL_STATUS_ID) {
                sb.append(" [CALIBRATED_RAIN]");
            } else if (id == RAIN_SENSOR_AUTO_STALK_ID) {
                sb.append(" [AUTO_STALK]");
            } else if (isWiperOrRainRuntimeCandidate(qname)) {
                sb.append(" [cand]");
            }
            if (access != null) {
                Integer rawInt = null;
                Float rawFloat = null;
                if (qname.startsWith("ISensor.")) {
                    try { rawInt = access.sensorEvent(id); } catch (Throwable ignored) {}
                    try { rawFloat = access.sensor(id); } catch (Throwable ignored) {}
                    if (rawInt != null || rawFloat != null) {
                        sb.append("  [ev=").append(rawInt != null ? hex(rawInt) + "(" + rawInt + ")" : "null")
                                .append(" val=").append(rawFloat != null ? String.format(Locale.US, "%.2f", rawFloat) : "null")
                                .append(']');
                    }
                } else {
                    rawInt = readFuncWithFallback(access, id, all);
                    if (rawInt != null) {
                        sb.append("  [val=").append(hex(rawInt)).append(" (").append(rawInt).append(")]");
                    }
                }
            }
            sb.append('\n');
        }
        if (enumCount > 0) {
            sb.append("\n  Enum Value Constants (").append(enumCount).append("):\n");
            sb.append(enumSb);
        }
        sb.append("\n  Observed Baseline & Transitions (session ring buffer):\n");
        synchronized (RAIN_LOG_LOCK) {
            if (rainTransitionLog.isEmpty()) {
                sb.append("  (none captured yet)\n");
            } else {
                for (String line : rainTransitionLog) {
                    sb.append("  ").append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    /**
     * Reads the calibrated Zeekr 7X optical rain sensor ({@link #RAIN_FALL_STATUS_ID}) and
     * AUTO-wiper stalk indicator ({@link #RAIN_SENSOR_AUTO_STALK_ID}) on the {@code SmartButtonCar}
     * worker thread, and passively logs any readable {@code WASH}/{@code SPRAY}/{@code FLUID}
     * properties for diagnostics.
     */
    public static void readRainSensorState(Context app,
                                           java.util.function.Consumer<RainSensorReading> seen) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            Boolean rainActive = null;
            Boolean autoStalkOn = null;
            CarAccess access = Telemetry.get().carAccess();
            if (access != null && !UserExit.isExited(app)) {
                int all = CarNames.zone(CarNames.ALL);
                Integer rawRain = readFuncWithFallback(access, RAIN_FALL_STATUS_ID, all);
                rainActive = decodeRainFallStatus(rawRain);
                recordRainWiperObservation("IVehicle.SETTING_FUNC_OMS_DETECTION_RAIN_FALL_STATUS",
                        formatRainWiperSample(rawRain, null));

                Integer rawStalk = readFuncWithFallback(access, RAIN_SENSOR_AUTO_STALK_ID, all);
                autoStalkOn = decodeAutoWiperStalkOn(rawStalk);
                recordRainWiperObservation("IVehicle.SETTING_FUNC_RAIN_SNSR_TO_HMI_STS",
                        formatRainWiperSample(rawStalk, null));
            }
            RainSensorReading out = new RainSensorReading(rainActive, autoStalkOn);
            back.post(() -> seen.accept(out));
        });
    }

    /** Lightweight on-demand snapshot of verified Zeekr 7X chassis/drive/door/light ECARX values (zero background polling). */
    public static String chassisDriveModeDiagnostics(CarAccess access) {
        StringBuilder sb = new StringBuilder();
        if (access == null) {
            sb.append("  (CarAccess unavailable)\n");
            return sb.toString();
        }
        int all = CarNames.zone(CarNames.ALL);
        Object[][] props = {
                {"DRIVE_MODE (0x22010100)", Signal.DRIVE_MODE.id},
                {"STEERING_FEEL (0x22030900)", FUNC_STEERING_FEEL},
                {"DAMPING_MODE (0x20311F00)", FUNC_DAMPING_MODE},
                {"BRAKE_ASSIST (0x20317100)", FUNC_BRAKE_ASSIST},
                {"SUSPENSION_HEIGHT (0x20190100)", FUNC_SUSPENSION_HEIGHT},
                {"ONE_PEDAL (0x20180100)", FUNC_ONE_PEDAL},
                {"AMBIENT_ALL (0x2A080600)", FUNC_AMBIENT_ALL},
                {"EXTERIOR_LIGHT (0x20040E00)", FUNC_EXTERIOR_LIGHT},
        };
        for (Object[] row : props) {
            String label = (String) row[0];
            int id = (Integer) row[1];
            Integer v = readFuncWithFallback(access, id, all);
            sb.append("  ").append(label).append(" = ")
                    .append(v != null ? hex(v) + "(" + v + ")" : "null").append('\n');
        }
        return sb.toString();
    }

    /** Backwards-compatible wrapper delivering only the calibrated optical rain-sensor boolean. */
    public static void readRainWiperActive(Context app,
                                           java.util.function.Consumer<Boolean> seen) {
        readRainSensorState(app, r -> seen.accept(r != null ? r.rainActive : null));
    }

    private static Integer firstNonNull(Integer a, Integer b) {
        return a != null ? a : b;
    }

    /**
     * Reads front HVAC power ({@link Target#FRONT_CLIMATE}) and air circulation mode
     * ({@link Target#CIRCULATION}) in a single {@code SmartButtonCar} worker hop for
     * {@code AirRecircKeeper}.
     */
    public static void readHvacRecircState(Context app,
                                           java.util.function.BiConsumer<Boolean, Integer> seen) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            Boolean acOn = null;
            Integer circ = null;
            if (access != null && !UserExit.isExited(app)) {
                try {
                    Car car = new Car(access, SYSTEM_NAMES, SystemClock::sleep, null, null);
                    Integer pwr = value(car, Target.FRONT_CLIMATE);
                    if (pwr != null) {
                        acOn = (pwr == 1);
                    }
                    circ = value(car, Target.CIRCULATION);
                } catch (RuntimeException ignored) {
                    acOn = null;
                    circ = null;
                }
            }
            Boolean outAc = acOn;
            Integer outCirc = circ;
            back.post(() -> seen.accept(outAc, outCirc));
        });
    }

    /**
     * Reads front HVAC power ({@link Target#FRONT_CLIMATE}) and driver target temperature
     * ({@code HVAC_FUNC_TEMP}) on the {@code SmartButtonCar} worker thread for trip energy logging.
     */
    public static void readHvacTelemetry(Context app,
                                         java.util.function.BiConsumer<Boolean, Float> seen) {
        Handler h = handler();
        Handler back = main;
        h.post(() -> {
            CarAccess access = Telemetry.get().carAccess();
            Boolean acOn = null;
            Float setTempC = null;
            if (access != null && !UserExit.isExited(app)) {
                try {
                    Car car = new Car(access, SYSTEM_NAMES, SystemClock::sleep, null, null);
                    Integer pwr = value(car, Target.FRONT_CLIMATE);
                    if (pwr != null) {
                        acOn = (pwr == 1);
                    }
                    Integer tempId = car.function(TEMP_FIELD, "IHvac");
                    if (tempId != null) {
                        Float rawTemp = access.readFloat(tempId, car.zone(CarNames.DRIVER));
                        if (rawTemp != null && rawTemp >= 14.0f && rawTemp <= 32.0f) {
                            setTempC = rawTemp;
                        }
                    }
                } catch (RuntimeException ignored) {
                    acOn = null;
                    setTempC = null;
                }
            }
            Boolean outAc = acOn;
            Float outTemp = setTempC;
            back.post(() -> seen.accept(outAc, outTemp));
        });
    }

    /**
     * Restores inner air recirculation ({@link #CIRCULATION_INNER}) once after front A/C turns off,
     * preserving the Front Defrost safety guard built into {@link #set(Car, Target, int, Integer)}.
     */
    public static Job setCirculationInner() {
        return c -> {
            Integer cur = value(c, Target.CIRCULATION);
            if (cur != null && cur == CIRCULATION_INNER) {
                c.note("already inner");
                return Result.DONE;
            }
            return set(c, Target.CIRCULATION, CIRCULATION_INNER, cur);
        };
    }

    /**
     * Applies Smart Seat & Cabin Comfort levels ({@code 1..3} or native Auto) without fighting
     * seats that are already active. Respects Super Power Saving mode via {@link #saving(Job)}.
     */
    public static Job smartComfortSeats(int driverVent, int passVent,
                                        int driverHeat, int passHeat,
                                        int rearLeftHeat, int rearRightHeat,
                                        int steerHeat) {
        return saving(c -> {
            boolean anyAttempt = false;
            boolean anySuccess = false;
            if (driverVent != 0 || passVent != 0) {
                Integer ventId = c.function("HVAC_FUNC_SEAT_VENTILATION", "IHvac");
                if (driverVent == SEAT_VENT_AUTO) {
                    anyAttempt = true;
                    anySuccess |= setSeatVentAutoIfOff(c, ventId, c.zone(CarNames.DRIVER));
                } else if (driverVent > 0 && ventId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, ventId, c.zone(CarNames.DRIVER), driverVent);
                }
                if (passVent == SEAT_VENT_AUTO) {
                    anyAttempt = true;
                    anySuccess |= setSeatVentAutoIfOff(c, ventId, c.zone(CarNames.PASSENGER));
                } else if (passVent > 0 && ventId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, ventId, c.zone(CarNames.PASSENGER), passVent);
                }
            }
            if (driverHeat != 0 || passHeat != 0 || rearLeftHeat != 0 || rearRightHeat != 0) {
                Integer heatId = c.function("HVAC_FUNC_SEAT_HEATING", "IHvac");
                if (driverHeat == SEAT_HEAT_AUTO) {
                    anyAttempt = true;
                    anySuccess |= setSeatHeatAutoIfOff(c, heatId, c.zone(CarNames.DRIVER));
                } else if (driverHeat > 0 && heatId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, heatId, c.zone(CarNames.DRIVER), driverHeat);
                }
                if (passHeat == SEAT_HEAT_AUTO) {
                    anyAttempt = true;
                    anySuccess |= setSeatHeatAutoIfOff(c, heatId, c.zone(CarNames.PASSENGER));
                } else if (passHeat > 0 && heatId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, heatId, c.zone(CarNames.PASSENGER), passHeat);
                }
                if (rearLeftHeat == SEAT_HEAT_AUTO) {
                    anyAttempt = true;
                    anySuccess |= setSeatHeatAutoIfOff(c, heatId, c.zone(CarNames.ROW_2_LEFT));
                } else if (rearLeftHeat > 0 && heatId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, heatId, c.zone(CarNames.ROW_2_LEFT), rearLeftHeat);
                }
                if (rearRightHeat == SEAT_HEAT_AUTO) {
                    anyAttempt = true;
                    anySuccess |= setSeatHeatAutoIfOff(c, heatId, c.zone(CarNames.ROW_2_RIGHT));
                } else if (rearRightHeat > 0 && heatId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, heatId, c.zone(CarNames.ROW_2_RIGHT), rearRightHeat);
                }
            }
            if (steerHeat > 0) {
                Integer steerId = c.function("HVAC_FUNC_STEERING_WHEEL_HEAT", "IHvac");
                if (steerId != null) {
                    anyAttempt = true;
                    anySuccess |= setLevelIfOff(c, steerId, c.zone(CarNames.ALL), steerHeat);
                }
            }
            if (!anyAttempt) {
                return Result.NO_CHANGE;
            }
            return anySuccess ? Result.DONE : Result.UNAVAILABLE;
        });
    }

    private static boolean isSeatLevelActive(Integer cur, int funcId) {
        return cur != null && cur != 0
                && ((cur >= funcId + 1 && cur <= funcId + 3) || cur == funcId + 0x0F);
    }

    private static boolean setSeatVentAutoIfOff(Car c, Integer ventId, int zone) {
        if (ventId != null) {
            Integer cur = c.read(ventId, zone);
            if (isSeatLevelActive(cur, ventId)) {
                c.note(cur == ventId + 0x0F ? "vent already auto" : ("vent already level " + (cur - ventId)));
                return true;
            }
        }
        return setSeatVentAuto(c, zone);
    }

    private static boolean setSeatHeatAutoIfOff(Car c, Integer heatId, int zone) {
        if (heatId != null) {
            Integer cur = c.read(heatId, zone);
            if (isSeatLevelActive(cur, heatId)) {
                c.note(cur == heatId + 0x0F ? "heat already auto" : ("heat already level " + (cur - heatId)));
                return true;
            }
        }
        return setSeatHeatAuto(c, zone);
    }

    private static boolean setLevelIfOff(Car c, int funcId, int zone, int level) {
        int clamped = Math.max(1, Math.min(3, level));
        Integer cur = c.read(funcId, zone);
        if (isSeatLevelActive(cur, funcId)) {
            c.note(cur == funcId + 0x0F ? "already auto" : ("already level " + (cur - funcId)));
            return true;
        }
        Result res = c.set(funcId, zone, funcId + clamped);
        return res == Result.DONE;
    }

    /**
     * Starts driver and/or passenger seat massage at the requested level (1..3) if currently off,
     * never overriding an already active massage session.
     */
    public static Job seatsMassageOn(boolean driver, boolean passenger, int level) {
        int clamped = Math.max(1, Math.min(3, level));
        return saving(c -> {
            if (!driver && !passenger) {
                return Result.NO_CHANGE;
            }
            Integer sw = c.function("HVAC_FUNC_SEAT_MASSAGE_SWITCH", "IHvac");
            Integer lvlId = c.function("HVAC_FUNC_SEAT_MASSAGE", "IHvac");
            if (sw == null || lvlId == null) {
                return Result.UNAVAILABLE;
            }
            boolean anyOk = false;
            if (driver) {
                anyOk |= startSeatMassageIfOff(c, sw, lvlId, c.zone(CarNames.DRIVER), clamped);
            }
            if (passenger) {
                anyOk |= startSeatMassageIfOff(c, sw, lvlId, c.zone(CarNames.PASSENGER), clamped);
            }
            return anyOk ? Result.DONE : Result.UNAVAILABLE;
        });
    }

    private static boolean startSeatMassageIfOff(Car c, int swId, int lvlId, int zone, int level) {
        Integer on = c.read(swId, zone);
        if (on != null && on == 1) {
            c.note("massage already on zone=" + zone);
            return true;
        }
        c.write(swId, zone, 1);
        return c.set(lvlId, zone, lvlId + level) == Result.DONE;
    }

    /**
     * One-tap Smart Comfort action for Bluetooth Smart Buttons and remote Quick Car Actions:
     * cools seats when hot, warms occupied seats + steering wheel when cold, or toggles
     * driver seat massage in mild weather.
     */
    public static Job smartComfortNow() {
        return saving(c -> {
            int ventMinC = com.kooo.evcam.automation.CarConfigStore.DEFAULT_SEAT_VENT_MIN_C;
            int ventSeats = com.kooo.evcam.automation.CarConfigStore.DEFAULT_SEAT_VENT_SEATS;
            int ventLevel = com.kooo.evcam.automation.CarConfigStore.DEFAULT_SEAT_VENT_LEVEL;
            int heatMaxC = com.kooo.evcam.automation.CarConfigStore.DEFAULT_SEAT_HEAT_MAX_C;
            int heatSeats = com.kooo.evcam.automation.CarConfigStore.DEFAULT_SEAT_HEAT_SEATS;
            int heatLevel = com.kooo.evcam.automation.CarConfigStore.DEFAULT_SEAT_HEAT_LEVEL;
            int steerLevel = com.kooo.evcam.automation.CarConfigStore.DEFAULT_STEER_HEAT_LEVEL;
            if (c.app != null) {
                com.kooo.evcam.automation.CarConfigStore cfg =
                        com.kooo.evcam.automation.CarConfigStore.of(c.app);
                ventMinC = cfg.autoSeatVentMinC();
                ventSeats = cfg.autoSeatVentSeats();
                ventLevel = cfg.autoSeatVentLevel();
                heatMaxC = cfg.autoSeatHeatMaxC();
                heatSeats = cfg.autoSeatHeatSeats();
                heatLevel = cfg.autoSeatHeatLevel();
                steerLevel = cfg.autoSteerHeatLevel();
            }
            Float cabinC = c.access.sensor(Signal.TEMP_INSIDE.id);
            Float outC = c.access.sensor(Signal.TEMP_OUTSIDE.id);
            Float temp = (cabinC != null && !Float.isNaN(cabinC) && cabinC > -30f && cabinC < 70f)
                    ? cabinC
                    : ((outC != null && !Float.isNaN(outC) && outC > -30f && outC < 70f) ? outC : null);
            boolean passOcc = Boolean.TRUE.equals(
                    Signal.SEAT_PASSENGER.decode(c.access.sensorEvent(Signal.SEAT_PASSENGER.id)));
            boolean rlOcc = Boolean.TRUE.equals(
                    Signal.SEAT_REAR_LEFT.decode(c.access.read(Signal.SEAT_REAR_LEFT.id, Signal.SEAT_REAR_LEFT.zone)));
            boolean rrOcc = Boolean.TRUE.equals(
                    Signal.SEAT_REAR_RIGHT.decode(c.access.read(Signal.SEAT_REAR_RIGHT.id, Signal.SEAT_REAR_RIGHT.zone)));

            com.kooo.evcam.automation.ReadyToDrive.ComfortPlan plan =
                    com.kooo.evcam.automation.ReadyToDrive.evaluateComfort(
                            true, false, temp, temp,
                            true, ventMinC, ventSeats, ventLevel,
                            true, heatMaxC, heatSeats, heatLevel,
                            true, steerLevel,
                            passOcc, rlOcc, rrOcc);
            if (plan.hasAnyAction()) {
                c.note(String.format(Locale.US, "smartComfort temp=%s vent=%d/%d heat=%d/%d/%d/%d steer=%d",
                        temp == null ? "?" : String.format(Locale.US, "%.1fC", temp),
                        plan.driverVentLevel, plan.passengerVentLevel,
                        plan.driverHeatLevel, plan.passengerHeatLevel,
                        plan.rearLeftHeatLevel, plan.rearRightHeatLevel,
                        plan.steerHeatLevel));
                return smartComfortSeats(
                        plan.driverVentLevel, plan.passengerVentLevel,
                        plan.driverHeatLevel, plan.passengerHeatLevel,
                        plan.rearLeftHeatLevel, plan.rearRightHeatLevel,
                        plan.steerHeatLevel
                ).run(c);
            }
            c.note("smartComfort mild -> driver massage toggle");
            return massage(CarNames.DRIVER).run(c);
        });
    }

    /**
     * Resolves a remote Quick Car Action wire key (from OpenZeekr BT RFCOMM or {@code ntfy})
     * into a verified ECARX {@link Job}, or {@code null} if unknown.
     */
    static Job quickAction(String action) {
        if (action == null) {
            return null;
        }
        switch (action.trim().toLowerCase(Locale.ROOT)) {
            case "camp_toggle":
                return toggle("IVehicle", "SETTING_FUNC_CAMPING_MOD_SWITCH", CarNames.ALL);
            case "camp_on":
                return campMode(true);
            case "camp_off":
                return campMode(false);
            case "theater_toggle":
                return toggle("ISceneMode", "SCENE_FUNC_THEATER_MODE", CarNames.ALL);
            case "mirror_fold":
                return standstill(mirrors());
            case "charge_port":
                return standstill(toggle("IBcm", "BCM_FUNC_CHARGING_CAP", CarNames.ROW_2));
            case "charge_port_open":
                return standstill(chargePort(true));
            case "charge_port_close":
                return standstill(chargePort(false));
            case "window_open":
                return windowsToPos(new float[] {100f, 100f, 100f, 100f});
            case "window_close":
                return windowsToPos(new float[] {0f, 0f, 0f, 0f});
            case "window_vent":
                return windowsToPos(new float[] {12f, 12f, 20f, 20f});
            case "close_doors":
                return standstill(closeDoors(
                        Signal.DOOR_DRIVER,
                        Signal.DOOR_PASSENGER,
                        Signal.DOOR_REAR_LEFT,
                        Signal.DOOR_REAR_RIGHT,
                        Signal.DOOR_TRUNK
                ));
            case "open_doors":
                return standstill(openDoors(
                        Signal.DOOR_DRIVER,
                        Signal.DOOR_PASSENGER,
                        Signal.DOOR_REAR_LEFT,
                        Signal.DOOR_REAR_RIGHT
                ));
            case "open_driver_door":
                return standstill(openDoors(Signal.DOOR_DRIVER));
            case "open_passenger_door":
                return standstill(openDoors(Signal.DOOR_PASSENGER));
            case "open_rear_left_door":
                return standstill(openDoors(Signal.DOOR_REAR_LEFT));
            case "open_rear_right_door":
                return standstill(openDoors(Signal.DOOR_REAR_RIGHT));
            case "close_driver_door":
                return standstill(closeDoors(Signal.DOOR_DRIVER));
            case "close_passenger_door":
                return standstill(closeDoors(Signal.DOOR_PASSENGER));
            case "close_rear_left_door":
                return standstill(closeDoors(Signal.DOOR_REAR_LEFT));
            case "close_rear_right_door":
                return standstill(closeDoors(Signal.DOOR_REAR_RIGHT));
            case "open_frunk":
                return standstill(openDoors(Signal.DOOR_FRUNK));
            case "drive_mode_comfort":
                return driveMode(Signal.DRIVE_MODE_COMFORT);
            case "drive_mode_standard":
                return driveMode(Signal.DRIVE_MODE_STANDARD);
            case "drive_mode_sport":
                return driveMode(Signal.DRIVE_MODE_SPORT);
            case "drive_mode_snow":
                return driveMode(Signal.DRIVE_MODE_SNOW);
            case "drive_profile_default":
                return applyDriveProfile("default");
            case "drive_profile_sport":
                return applyDriveProfile("sport");
            case "drive_profile_comfort":
                return applyDriveProfile("comfort");
            case "suspension_very_high":
                return suspensionHeight(SUSPENSION_VERY_HIGH);
            case "suspension_high":
                return suspensionHeight(SUSPENSION_HIGH);
            case "suspension_standard":
                return suspensionHeight(SUSPENSION_STANDARD);
            case "suspension_low":
                return suspensionHeight(SUSPENSION_LOW);
            case "suspension_very_low":
                return suspensionHeight(SUSPENSION_VERY_LOW);
            case "one_pedal_on":
                return onePedal(true);
            case "one_pedal_off":
                return onePedal(false);
            case "ambient_light_on":
                return ambientLight(true);
            case "ambient_light_off":
                return ambientLight(false);
            case "headlights_off":
                return standstill(headlights(HEADLIGHTS_OFF));
            case "headlights_position":
                return headlights(HEADLIGHTS_POSITION);
            case "headlights_low":
                return headlights(HEADLIGHTS_LOW);
            case "headlights_auto":
                return headlights(HEADLIGHTS_AUTO);
            case "display_off":
                return displayBlackout(true);
            case "display_on":
                return displayBlackout(false);
            case "volume_up":
                return volume(2);
            case "volume_down":
                return volume(-2);
            case "media_play_pause":
                return mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
            case "media_next":
                return mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT);
            case "media_previous":
                return mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS);
            case "defrost_front":
                return toggle("IHvac", "HVAC_FUNC_DEFROST_FRONT_MAX", CarNames.ALL);
            case "defrost_rear":
                return toggle("IHvac", "HVAC_FUNC_DEFROST_REAR", CarNames.ROW_1_CENTER);
            case "massage_driver":
                return saving(massage(CarNames.DRIVER));
            case "massage_passenger":
                return saving(massage(CarNames.PASSENGER));
            case "massage_driver_off":
                return saving(setSeatMassage(CarNames.DRIVER, 0));
            case "massage_driver_1":
                return saving(setSeatMassage(CarNames.DRIVER, 1));
            case "massage_driver_2":
                return saving(setSeatMassage(CarNames.DRIVER, 2));
            case "massage_driver_3":
                return saving(setSeatMassage(CarNames.DRIVER, 3));
            case "massage_passenger_off":
                return saving(setSeatMassage(CarNames.PASSENGER, 0));
            case "massage_passenger_1":
                return saving(setSeatMassage(CarNames.PASSENGER, 1));
            case "massage_passenger_2":
                return saving(setSeatMassage(CarNames.PASSENGER, 2));
            case "massage_passenger_3":
                return saving(setSeatMassage(CarNames.PASSENGER, 3));
            case "smart_comfort":
                return saving(smartComfortNow());
            case "recirc_toggle":
                return circulation();
            case "test_rear_shades":
                return standstill(testRearShades());
            case "test_rear_shade_a":
                return standstill(testRearShadeCandidate("A"));
            case "test_rear_shade_b":
                return standstill(testRearShadeCandidate("B"));
            case "test_rear_shade_c":
                return standstill(testRearShadeCandidate("C"));
            case "rear_shade_p1":
                return standstill(rearShadeProbeStep(1));
            case "rear_shade_p2":
                return standstill(rearShadeProbeStep(2));
            case "rear_shade_p3":
                return standstill(rearShadeProbeStep(3));
            case "rear_shade_p4":
                return standstill(rearShadeProbeStep(4));
            case "rear_shade_p5":
                return standstill(rearShadeProbeStep(5));
            default:
                return null;
        }
    }

    /** Verified Zeekr 7X ECARX constants (confirmed live on 7X AWD). */
    static final int FUNC_SUSPENSION_HEIGHT = 0x20190100;
    static final int SUSPENSION_VERY_HIGH = 0x20190101;
    static final int SUSPENSION_HIGH = 0x20190102;
    static final int SUSPENSION_STANDARD = 0x20190103;
    static final int SUSPENSION_LOW = 0x20190104;
    static final int SUSPENSION_VERY_LOW = 0x20190105;

    static final int FUNC_STEERING_FEEL = 0x22030900;
    static final int STEERING_COMFORT = 0x22030901;
    static final int STEERING_STANDARD = 0x22030902;
    static final int STEERING_SPORT = 0x22030903;
    static final int FUNC_STEERING_ASSIST_ALT = 0x20070800;
    static final int STEERING_ALT_SPORT = 0x20070801;
    static final int STEERING_ALT_STANDARD = 0x20070802;
    static final int STEERING_ALT_COMFORT = 0x20070803;

    static final int FUNC_DAMPING_MODE = 0x20311F00;
    /** Verified Zeekr 7X Brake Assistance (`IVehicle.SETTING_FUNC_BRK_MOD_SOFT_SWT`): 0=Standard, 1=Comfort, 2=Sport. */
    static final int FUNC_BRAKE_ASSIST = 0x20317100;
    static final int BRAKE_STANDARD = 0;
    static final int BRAKE_COMFORT = 1;
    static final int BRAKE_SPORT = 2;

    static final int FUNC_ONE_PEDAL = 0x20180100;

    static final int FUNC_AMBIENT_ALL = 0x2A080600;
    static final int FUNC_AMBIENT_BOT = 0x200A0300;
    static final int FUNC_AMBIENT_TOP = 0x200A0400;
    static final int FUNC_AMBIENT_MAIN = 0x200A0500;

    static final int FUNC_EXTERIOR_LIGHT = 0x20040E00;
    static final int HEADLIGHTS_OFF = 0x0;
    static final int HEADLIGHTS_POSITION = 0x20040E01;
    static final int HEADLIGHTS_LOW = 0x20040E02;
    static final int HEADLIGHTS_AUTO = 0x20040E03;

    /** Sets air suspension height on Zeekr 7X (`0x20190100`). */
    static Job suspensionHeight(int levelCode) {
        return c -> {
            int zone = c.zone(CarNames.ALL);
            return c.set(FUNC_SUSPENSION_HEIGHT, zone, levelCode);
        };
    }

    /** Sets Brake Assistance mode (`IVehicle.SETTING_FUNC_BRK_MOD_SOFT_SWT = 0x20317100`: 0=Standard, 1=Comfort, 2=Sport). */
    public static Job brakeAssist(int modeCode) {
        return c -> c.set(FUNC_BRAKE_ASSIST, c.zone(CarNames.ALL), modeCode);
    }

    /** Explicitly enables or disables One-Pedal Driving (`IVehicle.SETTING_FUNC_E_PEDAL = 0x20180100`). */
    static Job onePedal(boolean on) {
        return c -> c.set(FUNC_ONE_PEDAL, c.zone(CarNames.ALL), on ? 1 : 0);
    }

    /** Turns cabin ambient lighting ON or OFF across master and zone switches. */
    static Job ambientLight(boolean on) {
        return c -> {
            int val = on ? 1 : 0;
            int zone = c.zone(CarNames.ALL);
            Result primary = c.set(FUNC_AMBIENT_ALL, zone, val);
            // Best-effort mirror to the individual zone switches observed toggling alongside ALL.
            c.write(FUNC_AMBIENT_BOT, zone, val);
            c.write(FUNC_AMBIENT_TOP, zone, val);
            c.write(FUNC_AMBIENT_MAIN, zone, val);
            return primary;
        };
    }

    /** Sets exterior headlights mode (`ILamp.SETTING_FUNC_LAMP_EXTERIOR_LIGHT_CONTROL = 0x20040E00`). */
    static Job headlights(int modeCode) {
        return c -> c.set(FUNC_EXTERIOR_LIGHT, c.zone(CarNames.ALL), modeCode);
    }

    /** Explicitly turns Camp Mode ON or OFF (`IVehicle.SETTING_FUNC_CAMPING_MOD_SWITCH`). */
    static Job campMode(boolean on) {
        return c -> {
            Integer id = c.function("SETTING_FUNC_CAMPING_MOD_SWITCH", "IVehicle");
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            return c.set(id, c.zone(CarNames.ALL), on ? 1 : 0);
        };
    }

    /** Shows or dismisses the pure-black Display 0 OLED blackout curtain (keeps music, Camp Mode, and Jarvis alive). */
    static Job displayBlackout(boolean blackout) {
        return c -> {
            if (c.app == null) {
                return Result.UNAVAILABLE;
            }
            com.kooo.evcam.voice.ScreenBlackoutOverlay.setBlackout(c.app, blackout);
            c.note("display blackout=" + blackout);
            return Result.DONE;
        };
    }

    /** Dispatches a media control key (play/pause, next, previous) to the active audio session. */
    static Job mediaKey(int keyCode) {
        return c -> {
            AudioManager audio = c.app == null ? null : c.app.getSystemService(AudioManager.class);
            if (audio == null) {
                return Result.UNAVAILABLE;
            }
            long now = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
            audio.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0));
            c.note("media key dispatched code=" + keyCode);
            return Result.DONE;
        };
    }

    /** State-aware charge port control: reads current BCM_FUNC_CHARGING_CAP and waits up to 4 s for the motorized flap. */
    static Job chargePort(boolean open) {
        return c -> {
            Integer id = c.names.function("IBcm", "BCM_FUNC_CHARGING_CAP");
            if (id == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(CarNames.ROW_2);
            Integer cur = c.access.read(id, zone);
            if (cur == null) {
                cur = c.access.read(id);
            }
            int target = open ? 1 : 0;
            if (cur != null && cur == target) {
                c.note("charge_port already " + (open ? "open" : "closed"));
                return Result.DONE;
            }
            boolean accepted = c.write(id, zone, target);
            if (!accepted) {
                return Result.UNAVAILABLE;
            }
            for (int elapsed = 0; elapsed < 4_000; elapsed += 250) {
                c.sleeper.sleep(250L);
                Integer after = c.access.read(id, zone);
                if (after == null) {
                    after = c.access.read(id);
                }
                if (after != null && after == target) {
                    c.note("charge_port " + (open ? "opened" : "closed") + " after " + (elapsed + 250) + " ms");
                    return Result.DONE;
                }
            }
            c.note("charge_port write accepted (" + (open ? "open" : "closed") + ")");
            return Result.DONE;
        };
    }

    /** Moves all 4 side windows to exact per-window percentages `{FL, FR, RL, RR}` (`0..100`). */
    static Job windowsToPos(float[] perWindow) {
        return c -> {
            if (perWindow == null || perWindow.length < 4) {
                return Result.UNAVAILABLE;
            }
            Integer posId = c.names.function("IBcm", "BCM_FUNC_WINDOW_POS");
            Integer winId = c.names.function("IBcm", "BCM_FUNC_WINDOW");
            int[] zones = {
                    c.names.window(CarNames.WINDOW_ROW_1_LEFT),
                    c.names.window(CarNames.WINDOW_ROW_1_RIGHT),
                    c.names.window(CarNames.WINDOW_ROW_2_LEFT),
                    c.names.window(CarNames.WINDOW_ROW_2_RIGHT)
            };
            int written = 0;
            if (posId != null) {
                for (int i = 0; i < zones.length; i++) {
                    int z = zones[i];
                    if (z == 0) continue;
                    String status = c.access.status(posId, z);
                    if (status != null && !active(status)) {
                        continue;
                    }
                    if (written > 0) {
                        c.sleeper.sleep(3L);
                    }
                    float clamped = Math.max(0f, Math.min(100f, perWindow[i]));
                    if (c.access.writeFloat(posId, z, clamped)) {
                        written++;
                    }
                }
            }
            boolean allZero = perWindow[0] == 0f && perWindow[1] == 0f && perWindow[2] == 0f && perWindow[3] == 0f;
            boolean allFull = perWindow[0] == 100f && perWindow[1] == 100f && perWindow[2] == 100f && perWindow[3] == 100f;
            if (written == 0 && winId != null && (allZero || allFull)) {
                Integer cmdVal = c.names.function("IBcm", allZero ? "WINDOW_CLOSE" : "WINDOW_OPEN");
                int v = cmdVal != null ? cmdVal : (allZero ? 0 : 1);
                for (int z : zones) {
                    if (z == 0) continue;
                    if (c.write(winId, z, v)) {
                        written++;
                    }
                }
            }
            c.note(String.format(Locale.US, "windows_pos=[%.0f,%.0f,%.0f,%.0f]%% (written=%d)",
                    perWindow[0], perWindow[1], perWindow[2], perWindow[3], written));
            return written > 0 ? Result.DONE : Result.UNAVAILABLE;
        };
    }

    /**
     * Direct 5-step Rear Left sunshade probe (triggered from OpenZeekr Dev Bridge, skipping Jarvis):
     * shows a live car-screen Toast announcing the exact step right as it fires.
     */
    static Job rearShadeProbeStep(int step) {
        return c -> {
            int winRL = CarNames.window(CarNames.WINDOW_ROW_2_LEFT);
            int doorRL = Signal.DOOR_REAR_LEFT.zone;
            Integer posId = c.names.function("IBcm", "BCM_FUNC_WINDOW_POS");
            Float curPos = posId != null ? c.access.readFloat(posId, winRL) : null;
            final String label;
            final String detail;
            switch (step) {
                case 1:
                    label = "Rear Shade 1/5: OPEN_REQ @ winRL (0x100)";
                    showCarToast(c.app, label);
                    boolean p1 = c.write(0x20322200, winRL, 1);
                    detail = label + " -> ok=" + p1 + " winPos=" + curPos;
                    break;
                case 2:
                    label = "Rear Shade 2/5: OPEN_REQ @ doorRL (0x10)";
                    showCarToast(c.app, label);
                    boolean p2 = c.write(0x20322200, doorRL, 1);
                    detail = label + " -> ok=" + p2 + " winPos=" + curPos;
                    break;
                case 3:
                    label = "Rear Shade 3/5: CLOSE_REQ @ winRL (0x100)";
                    showCarToast(c.app, label);
                    boolean p3 = c.write(0x20322300, winRL, 1);
                    detail = label + " -> ok=" + p3 + " winPos=" + curPos;
                    break;
                case 4:
                    label = "Rear Shade 4/5: CLOSE_REQ @ doorRL (0x10)";
                    showCarToast(c.app, label);
                    boolean p4 = c.write(0x20322300, doorRL, 1);
                    detail = label + " -> ok=" + p4 + " winPos=" + curPos;
                    break;
                case 5:
                default:
                    label = "Rear Shade 5/5: WinClose HOLD 2.0s @ winRL";
                    showCarToast(c.app, label);
                    int okCount = 0;
                    for (int i = 0; i < 14; i++) {
                        if (c.write(0x21030100, winRL, 0)) {
                            okCount++;
                        }
                        if (i < 13) {
                            c.sleeper.sleep(150L);
                        }
                    }
                    detail = label + " -> pulsesOk=" + okCount + "/14 winPos=" + curPos;
                    break;
            }
            c.note(detail);
            BlackBox.note(detail);
            return Result.DONE;
        };
    }

    private static void showCarToast(Context app, String text) {
        if (app == null || text == null || text.isEmpty()) return;
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    android.widget.Toast.makeText(app.getApplicationContext(), text, android.widget.Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Isolated single-candidate Rear Left sunshade diagnostic (`"A"`, `"B"`, or `"C"`). */
    static Job testRearShadeCandidate(String which) {
        return c -> {
            int winRL = CarNames.window(CarNames.WINDOW_ROW_2_LEFT);
            int doorRL = Signal.DOOR_REAR_LEFT.zone;
            Integer posId = c.names.function("IBcm", "BCM_FUNC_WINDOW_POS");
            Float curPos = posId != null ? c.access.readFloat(posId, winRL) : null;
            StringBuilder log = new StringBuilder("rear_shade_" + which + "(winRL=" + hex(winRL)
                    + ",doorRL=" + hex(doorRL) + ",winPos=" + curPos + "): ");
            if ("A".equalsIgnoreCase(which)) {
                int winFunc = 0x21030100;
                Integer closeEnum = c.names.function("IBcm", "WINDOW_CLOSE");
                boolean a0 = c.write(winFunc, winRL, 0);
                boolean aEnum = (closeEnum != null && closeEnum != 0) && c.write(winFunc, winRL, closeEnum);
                log.append("A_winClose(0=").append(a0).append(",enum=").append(closeEnum).append(":").append(aEnum).append(")");
            } else if ("B".equalsIgnoreCase(which)) {
                int shadeCloseReq = 0x20322300;
                boolean bWin = c.write(shadeCloseReq, winRL, 1);
                boolean bDoor = c.write(shadeCloseReq, doorRL, 1);
                log.append("B_closeReq(win=").append(bWin).append(",door=").append(bDoor).append(")");
            } else {
                int shadeOpenReq = 0x20322200;
                boolean cWin = c.write(shadeOpenReq, winRL, 1);
                boolean cDoor = c.write(shadeOpenReq, doorRL, 1);
                log.append("C_openReq(win=").append(cWin).append(",door=").append(cDoor).append(")");
            }
            String summary = log.toString();
            c.note(summary);
            BlackBox.note(summary);
            return Result.DONE;
        };
    }

    /**
     * One-off parked diagnostic action to test whether Rear Left motorized window sunshade responds
     * to (A) an already-closed `IBcm.BCM_FUNC_WINDOW` close pulse, or (B) write-only
     * `IVehicle.SETTING_FUNC_SUN_SHADE_CLOSE_REQ` / `OPEN_REQ` on rear-left zones.
     */
    static Job testRearShades() {
        return c -> {
            int winRL = CarNames.window(CarNames.WINDOW_ROW_2_LEFT);
            int doorRL = Signal.DOOR_REAR_LEFT.zone;
            StringBuilder log = new StringBuilder("rear_shade_test(winRL=" + hex(winRL) + ",doorRL=" + hex(doorRL) + "): ");

            Integer posId = c.names.function("IBcm", "BCM_FUNC_WINDOW_POS");
            Float curPos = posId != null ? c.access.readFloat(posId, winRL) : null;
            log.append("winPos=").append(curPos).append(" | ");

            // Candidate A: IBcm.BCM_FUNC_WINDOW (0x21030100) close pulse while window is already closed
            int winFunc = 0x21030100;
            Integer closeEnum = c.names.function("IBcm", "WINDOW_CLOSE");
            boolean a0 = c.write(winFunc, winRL, 0);
            boolean aEnum = (closeEnum != null && closeEnum != 0) && c.write(winFunc, winRL, closeEnum);
            log.append("A_winClose(0=").append(a0).append(",enum=").append(closeEnum).append(":").append(aEnum).append(") | ");
            c.sleeper.sleep(3_000L);

            // Candidate B: write-only IVehicle.SETTING_FUNC_SUN_SHADE_CLOSE_REQ (0x20322300)
            int shadeCloseReq = 0x20322300;
            boolean bWin = c.write(shadeCloseReq, winRL, 1);
            boolean bDoor = c.write(shadeCloseReq, doorRL, 1);
            log.append("B_closeReq(win=").append(bWin).append(",door=").append(bDoor).append(") | ");
            c.sleeper.sleep(3_000L);

            // Candidate C: write-only IVehicle.SETTING_FUNC_SUN_SHADE_OPEN_REQ (0x20322200)
            int shadeOpenReq = 0x20322200;
            boolean cWin = c.write(shadeOpenReq, winRL, 1);
            boolean cDoor = c.write(shadeOpenReq, doorRL, 1);
            log.append("C_openReq(win=").append(cWin).append(",door=").append(cDoor).append(")");

            String summary = log.toString();
            c.note(summary);
            BlackBox.note(summary);
            return Result.DONE;
        };
    }

    /**
     * Applies a synced customizable Drive Profile (`"default"`, `"sport"`, or `"comfort"`):
     * Acceleration (`0x22010100`), Steering (`0x22030900` + `0x20070800` fallback), Damping (`0x20311F00`),
     * and Brake Assistance (`0x20317100` — applied immediately when stopped & unlocked, or queued in
     * {@link com.kooo.evcam.automation.ReadyToDrive} for automatic apply on the next stop in Drive).
     */
    public static Job applyDriveProfile(String profileKey) {
        return c -> {
            if (c.app != null) {
                com.kooo.evcam.automation.ReadyToDrive.markManualDriveProfileApplied();
            }
            com.kooo.evcam.automation.CarConfigStore.DriveProfile prof = c.app != null
                    ? com.kooo.evcam.automation.CarConfigStore.of(c.app).driveProfile(profileKey)
                    : com.kooo.evcam.automation.CarConfigStore.DriveProfile.builtInDefault(profileKey);
            int accelCode = "sport".equals(prof.accel) ? Signal.DRIVE_MODE_SPORT
                    : ("standard".equals(prof.accel) ? Signal.DRIVE_MODE_STANDARD : Signal.DRIVE_MODE_COMFORT);
            int steerCode = "sport".equals(prof.steer) ? STEERING_SPORT
                    : ("comfort".equals(prof.steer) ? STEERING_COMFORT : STEERING_STANDARD);
            int steerAltCode = "sport".equals(prof.steer) ? STEERING_ALT_SPORT
                    : ("comfort".equals(prof.steer) ? STEERING_ALT_COMFORT : STEERING_ALT_STANDARD);
            int dampCode = "sport".equals(prof.damp) ? 2 : ("comfort".equals(prof.damp) ? 0 : 1);
            int brakeCode = "sport".equals(prof.brake) ? BRAKE_SPORT
                    : ("comfort".equals(prof.brake) ? BRAKE_COMFORT : BRAKE_STANDARD);

            int zone = c.zone(CarNames.ALL);
            Result rAccel = c.setPlain(Signal.DRIVE_MODE.id, accelCode);
            // Brief settle after drive-mode switch so custom sub-settings stick on Zeekr 7X ECU.
            c.sleeper.sleep(150L);
            Result rSteer = c.set(FUNC_STEERING_FEEL, zone, steerCode);
            if (rSteer != Result.DONE) {
                Result rAlt = c.set(FUNC_STEERING_ASSIST_ALT, zone, steerAltCode);
                if (rAlt == Result.DONE) {
                    rSteer = rAlt;
                }
            }
            Result rDamp = c.set(FUNC_DAMPING_MODE, zone, dampCode);

            Integer curBrake = c.access.read(FUNC_BRAKE_ASSIST, zone);
            if (curBrake == null) {
                curBrake = c.access.read(FUNC_BRAKE_ASSIST);
            }
            Float spd = c.access.sensor(Signal.SPEED.id);
            boolean moving = spd != null && spd > STANDSTILL_KMH;
            String brakeState;
            if (curBrake != null && curBrake == brakeCode) {
                brakeState = "already_set";
                if (c.app != null) {
                    com.kooo.evcam.automation.ReadyToDrive.clearPendingBrakeAssist();
                }
            } else if (!moving) {
                Result rBrake = c.set(FUNC_BRAKE_ASSIST, zone, brakeCode);
                if (rBrake == Result.DONE) {
                    brakeState = "applied";
                    if (c.app != null) {
                        com.kooo.evcam.automation.ReadyToDrive.clearPendingBrakeAssist();
                    }
                } else {
                    brakeState = "deferred";
                    if (c.app != null) {
                        com.kooo.evcam.automation.ReadyToDrive.queuePendingBrakeAssist(c.app, brakeCode, prof.brake);
                    }
                }
            } else {
                brakeState = "deferred";
                if (c.app != null) {
                    com.kooo.evcam.automation.ReadyToDrive.queuePendingBrakeAssist(c.app, brakeCode, prof.brake);
                }
            }

            c.note("drive_profile[" + profileKey + "] " + prof.summary()
                    + " -> accel=" + rAccel + " steer=" + rSteer + " damp=" + rDamp
                    + " brake=" + brakeState);
            if (rAccel == Result.DONE || rSteer == Result.DONE || rDamp == Result.DONE) {
                return Result.DONE;
            }
            return rAccel;
        };
    }

    /** Explicitly turns driver or passenger seat massage OFF (0) or ON at level 1..3. */
    static Job setSeatMassage(String zoneName, int level) {
        return c -> {
            Integer sw = c.function("HVAC_FUNC_SEAT_MASSAGE_SWITCH", "IHvac");
            Integer lvlId = c.function("HVAC_FUNC_SEAT_MASSAGE", "IHvac");
            if (sw == null || lvlId == null) {
                return Result.UNAVAILABLE;
            }
            int zone = c.zone(zoneName);
            if (level <= 0) {
                return c.set(sw, zone, 0);
            }
            int clamped = Math.max(1, Math.min(3, level));
            c.write(sw, zone, 1);
            return c.set(lvlId, zone, lvlId + clamped);
        };
    }

    public static boolean isKnownQuickAction(String action) {
        return quickAction(action) != null;
    }

    public static void runQuickAction(Context app, String action,
                                      java.util.function.BiConsumer<Result, String> done) {
        Job job = quickAction(action);
        if (job == null) {
            done.accept(Result.UNAVAILABLE, "unknown action");
            return;
        }
        runRemote(app, "car_action_" + action, job, done);
    }

    /**
     * 一键关窗、关四门与尾门、落中控锁（可选顺带开哨兵）并读回确认。
     * 仅在车停稳（{@link #STANDSTILL_KMH} 以内）执行，绝不在行进中关门或落锁。
     */
    public static Job secureAll(boolean armSentry) {
        return standstill(c -> {
            // 1. 关四扇侧窗
            Integer posId = c.names.function("IBcm", "BCM_FUNC_WINDOW_POS");
            Integer winId = c.names.function("IBcm", "BCM_FUNC_WINDOW");
            int[] sideZones = {0x10, 0x20, 0x100, 0x200};
            int winSent = 0;
            if (posId != null) {
                for (int z : sideZones) {
                    if (c.access.writeFloat(posId, z, 0f)) {
                        winSent++;
                    }
                }
            } else if (winId != null) {
                Integer closeVal = c.names.function("IBcm", "WINDOW_CLOSE");
                int v = closeVal != null ? closeVal : 0;
                for (int z : sideZones) {
                    if (c.write(winId, z, v)) {
                        winSent++;
                    }
                }
            }
            c.note("windows=" + winSent);

            // 2. 关四门与电动尾门并读回
            Result doorsRes = closeDoors(
                    Signal.DOOR_DRIVER,
                    Signal.DOOR_PASSENGER,
                    Signal.DOOR_REAR_LEFT,
                    Signal.DOOR_REAR_RIGHT,
                    Signal.DOOR_TRUNK
            ).run(c);
            c.note("doors=" + doorsRes);

            // 3. 中控落锁并读回确认（兼容 IVehicle 与 ISafety 两种声明）
            Integer lockId = c.function("SETTING_FUNC_CENTRAL_LOCK", "IVehicle");
            if (lockId == null) {
                lockId = c.function("SETTING_FUNC_CENTRAL_LOCK", "ISafety");
            }
            boolean lockedOk = false;
            if (lockId != null) {
                int all = c.all();
                boolean accepted = c.write(lockId, all, 1);
                if (!accepted) {
                    accepted = c.access.write(lockId, 1);
                }
                if (accepted) {
                    for (int i = 0; i < 15; i++) {
                        c.sleeper.sleep(200);
                        Integer lv = c.read(lockId, all);
                        if (lv == null) lv = c.access.read(lockId);
                        if (lv != null && lv == 1) {
                            lockedOk = true;
                            break;
                        }
                    }
                }
            }
            c.note("locked=" + lockedOk);

            // 4. 可选开启哨兵（复用 sentryOn，已处于布防态 2 时不会误覆盖）
            if (armSentry) {
                Result sr = sentryOn().run(c);
                c.note("sentry=" + sr);
            }

            if (doorsRes == Result.UNAVAILABLE && !lockedOk) {
                return Result.UNAVAILABLE;
            }
            return lockedOk ? Result.DONE : (doorsRes == Result.DONE ? Result.NO_CHANGE : doorsRes);
        });
    }

    /**
     * Valet offline auto-secure wrapper: checks central lock first and skips window/door/lock
     * commands when the valet already locked the car (still ensuring Sentry Standby if requested),
     * preventing redundant writes or false "incomplete" alerts.
     */
    public static Job valetOfflineSecure(boolean armSentry) {
        return standstill(c -> {
            Integer lockId = c.function("SETTING_FUNC_CENTRAL_LOCK", "IVehicle");
            if (lockId == null) {
                lockId = c.function("SETTING_FUNC_CENTRAL_LOCK", "ISafety");
            }
            if (lockId != null) {
                Integer lv = c.read(lockId, c.all());
                if (lv == null) lv = c.access.read(lockId);
                if (lv != null && lv == 1) {
                    c.note("already_locked");
                    if (armSentry) {
                        Result sr = sentryOn().run(c);
                        c.note("sentry=" + sr);
                    }
                    return Result.NO_CHANGE;
                }
            }
            return secureAll(armSentry).run(c);
        });
    }

    /**
     * 寻车闪灯（优先用经 7X 实测可写的日行灯/位置灯 + 双闪探针，并验证状态回读；
     * 若所有车灯均未实际翻转则返回 NO_CHANGE，便于手机端自动回退到 Zeekr Cloud FLASH）。
     */
    public static Job findLights() {
        return c -> flashWarningLights(c, true, false, false, true, 3, 650L, 400L);
    }

    /**
     * 哨兵高危威慑灯光组合（日行灯/位置灯 + 双闪 + 后雾灯）：闪约 4 秒后全部精准恢复原状。
     */
    public static Job sentryLightDeterrence() {
        return sentryLightDeterrence(true, true, false, true, 4);
    }

    /**
     * Backwards-compatible 4-arg overload (delegates to 5-arg overload with {@code positionLights = false}).
     */
    public static Job sentryLightDeterrence(boolean hazard, boolean rearFog, boolean highBeam, int pulses) {
        return sentryLightDeterrence(hazard, rearFog, highBeam, false, pulses);
    }

    /**
     * Per-tier configurable light deterrence with strict ECARX readback verification:
     * independently controls DRL/position lamps (Zeekr 7X field-proven writable via
     * {@code BCM_FUNC_AUX_DAY_TI_RUNNG_LI_SWITCH} + {@code BCM_FUNC_AUX_POSN_LAMP_SWITCH}),
     * hazard blinkers, rear fog lamp, and high beam, restoring every lamp's original state in
     * {@code finally} and returning {@link Result#DONE} ONLY when at least one lamp's readback
     * actually changed state.
     */
    public static Job sentryLightDeterrence(boolean hazard, boolean rearFog, boolean highBeam,
                                            boolean positionLights, int pulses) {
        int clampedPulses = Math.max(1, Math.min(8, pulses));
        return c -> flashWarningLights(c, hazard, rearFog, highBeam, positionLights, clampedPulses, 600L, 400L);
    }

    private static Integer resolveFirstFunction(Car c, String[][] candidates) {
        for (String[] pair : candidates) {
            Integer id = c.names.function(pair[0], pair[1]);
            if (id != null) {
                return id;
            }
        }
        return null;
    }

    private static boolean writePulseQuiet(Car c, int id, int allZone, int value) {
        if (c.blocked()) {
            return false;
        }
        return c.access.write(id, allZone, value) || c.access.write(id, value);
    }

    private static Result flashWarningLights(Car c, boolean includeHazard, boolean includeRearFog,
                                             boolean includeHighBeam, boolean includePosition,
                                             int pulses, long onMs, long offMs) {
        if (!includeHazard && !includeRearFog && !includeHighBeam && !includePosition) {
            return Result.NO_CHANGE;
        }
        int all = c.all();

        // 1. DRL + Position lamps (field-proven writable on Zeekr 7X in CarMoves.drivingLights)
        Integer dayId = includePosition ? c.names.function("ILamp", "BCM_FUNC_AUX_DAY_TI_RUNNG_LI_SWITCH") : null;
        Integer posId = includePosition ? c.names.function("ILamp", "BCM_FUNC_AUX_POSN_LAMP_SWITCH") : null;
        Integer beforeDay = dayId != null ? c.read(dayId, all) : null;
        Integer beforePos = posId != null ? c.read(posId, all) : null;
        int posOrig = (beforePos != null && beforePos == 1) ? 1 : 0;
        int dayOrig = (beforeDay != null && beforeDay == 1) ? 1 : posOrig;
        int posPulse = posOrig == 1 ? 0 : 1;

        // 2. Hazard blinkers (probe ILamp & IBcm candidate names, fallback 0x2b030900)
        Integer hzrdResolved = includeHazard ? resolveFirstFunction(c, new String[][]{
                {"ILamp", "BCM_FUNC_SWT_LI_HZRD_WARN"},
                {"IBcm", "BCM_FUNC_SWT_LI_HZRD_WARN"},
                {"ILamp", "BCM_FUNC_LIGHT_HAZARD"},
                {"IBcm", "BCM_FUNC_LIGHT_HAZARD"},
                {"ILamp", "SETTING_FUNC_HAZARD_LIGHT"},
        }) : null;
        int hzrdId = hzrdResolved != null ? hzrdResolved : 0x2b030900;

        // 3. Rear fog (0x21050500 — note Lab 0.13.0: Zeekr BCM requires Low Beam ON for rear fog)
        int fogId = Signal.REAR_FOG.id;
        Integer lowBeamBefore = includeRearFog ? c.access.read(Signal.LOW_BEAM.id) : null;

        // 4. High beam (try both HIGH_BEAM 0x21050200 and HIGH_BEAM_FLASH 0x2A091300)
        int highBeamId = Signal.HIGH_BEAM.id;
        int highBeamFlashId = Signal.HIGH_BEAM_FLASH.id;

        boolean posAccepted = false, posVerified = false;
        boolean hzrdAccepted = false, hzrdVerified = false;
        boolean fogAccepted = false, fogVerified = false;
        boolean hbAccepted = false, hbVerified = false;

        boolean restored = true;
        try {
            for (int i = 0; i < pulses; i++) {
                restored = false;
                if (includePosition && (posId != null || dayId != null)) {
                    if (dayId != null) posAccepted |= writePulseQuiet(c, dayId, all, posPulse);
                    if (posId != null) posAccepted |= writePulseQuiet(c, posId, all, posPulse);
                }
                if (includeHazard) {
                    hzrdAccepted |= writePulseQuiet(c, hzrdId, all, 1);
                }
                if (includeRearFog) {
                    fogAccepted |= writePulseQuiet(c, fogId, all, 1);
                }
                if (includeHighBeam) {
                    hbAccepted |= writePulseQuiet(c, highBeamId, all, 1);
                    hbAccepted |= writePulseQuiet(c, highBeamFlashId, all, 1);
                }

                c.sleeper.sleep(onMs);

                // Mid-pulse readback verification (did each lamp ACTUALLY flip state?)
                if (includePosition && !posVerified) {
                    Integer pMid = posId != null ? c.read(posId, all) : null;
                    Integer dMid = dayId != null ? c.read(dayId, all) : null;
                    if ((pMid != null && pMid == posPulse) || (dMid != null && dMid == posPulse)) {
                        posVerified = true;
                    }
                }
                if (includeHazard && !hzrdVerified) {
                    Integer hMid = c.access.read(hzrdId);
                    if (hMid == null) hMid = c.read(hzrdId, all);
                    Integer indMid = c.access.read(Signal.INDICATOR_DISPLAY.id);
                    Integer tlMid = c.access.read(Signal.TURN_LEFT.id);
                    Integer trMid = c.access.read(Signal.TURN_RIGHT.id);
                    if ((hMid != null && hMid == 1)
                            || (indMid != null && indMid == 3)
                            || (tlMid != null && tlMid == 1 && trMid != null && trMid == 1)) {
                        hzrdVerified = true;
                    }
                }
                if (includeRearFog && !fogVerified) {
                    Integer fMid = c.access.read(fogId);
                    if (fMid == null) fMid = c.read(fogId, all);
                    if (fMid != null && fMid == 1) {
                        fogVerified = true;
                    }
                }
                if (includeHighBeam && !hbVerified) {
                    Integer hbMid = c.access.read(highBeamId);
                    Integer hbfMid = c.access.read(highBeamFlashId);
                    if ((hbMid != null && hbMid == 1) || (hbfMid != null && hbfMid == 1)) {
                        hbVerified = true;
                    }
                }

                // Off phase (restore exact original state)
                if (includePosition) {
                    if (dayId != null) writePulseQuiet(c, dayId, all, dayOrig);
                    if (posId != null) writePulseQuiet(c, posId, all, posOrig);
                }
                if (includeHazard) {
                    writePulseQuiet(c, hzrdId, all, 0);
                }
                if (includeRearFog) {
                    writePulseQuiet(c, fogId, all, 0);
                }
                if (includeHighBeam) {
                    writePulseQuiet(c, highBeamId, all, 0);
                    writePulseQuiet(c, highBeamFlashId, all, 0);
                }
                restored = true;
                if (i + 1 < pulses) {
                    c.sleeper.sleep(offMs);
                }
            }
        } finally {
            if (!restored) {
                if (includePosition) {
                    if (dayId != null) writePulseQuiet(c, dayId, all, dayOrig);
                    if (posId != null) writePulseQuiet(c, posId, all, posOrig);
                }
                if (includeHazard) {
                    writePulseQuiet(c, hzrdId, all, 0);
                }
                if (includeRearFog) {
                    writePulseQuiet(c, fogId, all, 0);
                }
                if (includeHighBeam) {
                    writePulseQuiet(c, highBeamId, all, 0);
                    writePulseQuiet(c, highBeamFlashId, all, 0);
                }
            }
        }

        List<String> summary = new ArrayList<>();
        if (includePosition) {
            summary.add(posVerified ? "DRL/Pos ✓"
                    : (posId == null && dayId == null ? "DRL/Pos ✗(no API)"
                    : (posAccepted ? "DRL/Pos ✗(rb=" + posOrig + ")" : "DRL/Pos ✗(refused)")));
        }
        if (includeHazard) {
            summary.add(hzrdVerified ? "Hazard ✓"
                    : (hzrdAccepted ? "Hazard ✗(rb=0)" : "Hazard ✗(refused)"));
        }
        if (includeRearFog) {
            boolean lowOff = lowBeamBefore == null || lowBeamBefore == 0;
            summary.add(fogVerified ? "RearFog ✓"
                    : (lowOff ? "RearFog ✗(needs low beam)"
                    : (fogAccepted ? "RearFog ✗(rb=0)" : "RearFog ✗(refused)")));
        }
        if (includeHighBeam) {
            summary.add(hbVerified ? "HighBeam ✓"
                    : (hbAccepted ? "HighBeam ✗(rb=0)" : "HighBeam ✗(refused)"));
        }
        c.note(String.join(", ", summary));

        boolean anyVerified = posVerified || hzrdVerified || fogVerified || hbVerified;
        boolean anyAccepted = posAccepted || hzrdAccepted || fogAccepted || hbAccepted;
        if (anyVerified) {
            return Result.DONE;
        }
        return anyAccepted ? Result.NO_CHANGE : Result.UNAVAILABLE;
    }

    // ================================================================= 纯函数

    static float nextTemperature(float now, int steps) {
        float to = Math.round((now + TEMP_STEP * steps) * 2) / 2f;
        return Math.max(TEMP_MIN, Math.min(TEMP_MAX, to));
    }

    /** 车机说能用：{@code active}（枚举的名字；带着类名的也认）。别的（notactive、notavailable、error、问不了）都不算。 */
    static boolean active(String status) {
        if (status == null) {
            return false;
        }
        String s = status.trim().toLowerCase(Locale.US);
        return s.equals("active") || s.endsWith(".active");
    }

    /** 0 → 1、1 → 0；别的是 null（不认识，不写）。 */
    static Integer flipped(Integer cur) {
        if (cur == null) {
            return null;
        }
        return cur == 0 ? Integer.valueOf(1) : cur == 1 ? Integer.valueOf(0) : null;
    }

    /** 在 {@code order} 里往后挪一个（到头回到第一个）；现在的值不在里面（或者读不到）是 {@code unknown}。 */
    static int next(Integer cur, int unknown, int... order) {
        if (cur != null) {
            for (int i = 0; i < order.length; i++) {
                if (order[i] == cur) {
                    return order[(i + 1) % order.length];
                }
            }
        }
        return unknown;
    }

    /** 档位（关 → 3 → 2 → 1 → 关）：功能号是 {@code id}，档位的值是它加 3、2、1；读到别的是 3 档。 */
    static int nextLevel(int id, Integer cur) {
        return next(cur, id + 3, 0, id + 3, id + 2, id + 1);
    }

    /** 香槽装了没有：不为 0 就算；255、负数这些占位值不算（这台车上读到过 -65535，Lab 3.5.3）。 */
    static boolean fitted(Integer type) {
        return type != null && type > 0 && type != 255;
    }

    static String hex(Integer v) {
        return v == null ? "?" : String.format(Locale.US, "0x%X", v);
    }
}
