/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;

import org.junit.Test;

/**
 * 诊断报告「3.1 熄屏」「6.2 车辆信号」和通道调度那一节登记表那一行共用的几处写法（熄屏 v3，设计 v3 §6）。
 *
 * <p>报告是下一次上车后对着黑匣子看的：谁判的熄屏、从什么时候起、两项车辆信号是什么，写错了就会看错。
 * 读不到（null）的每一项都要有字，不能在报告里抛出来。</p>
 */
public class DiagnosticsCollectorTest {

    @Test
    public void theDarkPeriodSaysWhoJudgedItAndSinceWhen() {
        assertEquals("vehicle signals, 12m 3s ago", DiagnosticsCollector.darkText(ScreenState.Source.VEHICLE, 723_400L));
        assertEquals("Android screen off, 31s ago", DiagnosticsCollector.darkText(ScreenState.Source.ANDROID, 31_000L));
        assertEquals("Started without human presence evidence",
                "no human presence evidence, dark since process start (start unknown)",
                DiagnosticsCollector.darkText(ScreenState.Source.VEHICLE_READ, -1L));
        assertEquals("vehicle signals lost (assumed absent), 40s ago",
                DiagnosticsCollector.darkText(ScreenState.Source.LOST, 40_000L));
        assertEquals("Dark since process start: start unknown",
                "Android screen off, dark since process start (start unknown)",
                DiagnosticsCollector.darkText(ScreenState.Source.ANDROID, -1L));
        assertEquals("Overnight parked with Sentry on", "vehicle signals, 2h 5m ago",
                DiagnosticsCollector.darkText(ScreenState.Source.VEHICLE, 7_500_000L));
    }

    @Test
    public void ignitionShowsItsNameAndRawCodeAndUnnamedCodesOnlyRaw() {
        assertEquals("ACC (0x00200104)", DiagnosticsCollector.ignitionText(Signal.IGNITION_ACC));
        assertEquals("ON (0x00200105)", DiagnosticsCollector.ignitionText(Signal.IGNITION_ON));
        assertEquals("Unnamed pre-sleep code", "0x00200102", DiagnosticsCollector.ignitionText(0x00200102));
        assertEquals("unreadable", DiagnosticsCollector.ignitionText(null));
    }

    @Test
    public void screenPowerEventShowsTheRawValueAndWhatItMeans() {
        assertEquals("1 (dark)", DiagnosticsCollector.eventText(Boolean.TRUE));
        assertEquals("0 (lit)", DiagnosticsCollector.eventText(Boolean.FALSE));
        assertEquals("unreadable", DiagnosticsCollector.eventText(null));
    }

    @Test
    public void verdictSentryAndDurations() {
        assertEquals("dark", DiagnosticsCollector.verdictText(Boolean.TRUE));
        assertEquals("lit", DiagnosticsCollector.verdictText(Boolean.FALSE));
        assertEquals("unknown", DiagnosticsCollector.verdictText(null));
        assertEquals("OFF (0)", DiagnosticsCollector.sentryText(0));
        assertEquals("ON (1)", DiagnosticsCollector.sentryText(1));
        assertEquals("ARMED (2)", DiagnosticsCollector.sentryText(2));
        assertEquals("unreadable", DiagnosticsCollector.sentryText(null));
        assertEquals("0s", DiagnosticsCollector.duration(-5L));
        assertEquals("59s", DiagnosticsCollector.duration(59_999L));
        assertEquals("1m 0s", DiagnosticsCollector.duration(60_000L));
    }

    @Test
    public void everyCarLinkResultHasItsOwnText() {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Telemetry.CarLink link : Telemetry.CarLink.values()) {
            String text = DiagnosticsCollector.linkText(link);
            assertFalse(link + " missing text", text.isEmpty());
            assertTrue(link + " duplicates another text", seen.add(text));
        }
        assertFalse("Core not registered", DiagnosticsCollector.linkText(null).isEmpty());
        assertFalse(seen.contains(DiagnosticsCollector.linkText(null)));
    }

    /**
     * 「2.3.3 相机步骤统计」（2.11.4 R2，项目所有者 2026-10-14）：按相机、动作数；按哨兵等分开数；备选方案「关座舱时先短暂关环视」
     * 要比的那一组（R3）；最近几步一步一行。没记下的时候也有一句。
     */
    @Test
    public void stepStatisticsCountByLaneAndMoveSplitByConditionsAndListTheLatestSteps() {
        assertEquals("No steps recorded yet\n",
                DiagnosticsCollector.stepStatsText(new java.util.ArrayList<>()));
        java.util.List<com.kooo.evcam.camera.StepStats.Entry> entries = java.util.Arrays.asList(
                com.kooo.evcam.camera.StepStats.parse(
                        "v1 t=1000 k=left c=1 m=CLOSE r=CLOSED ms=220 sen=1 fg=0 sur=STREAMING sg=0 sc=0"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=2000 k=left c=1 m=OPEN r=NO_FRAMES ms=15000 cfg=80"
                        + " cnt=HAL_HOLDING st=0 res=0 fail=1 lost=0 sen=1 fg=0 lc=4500 lcd=220 sur=STREAMING"),
                com.kooo.evcam.camera.StepStats.parse(
                        "v1 t=3000 k=left c=1 m=REOPEN r=FRAMED ms=8700 oc=8535 sen=1 fg=1 sur=STREAMING"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=4000 k=back c=0 m=OPEN r=FRAMED ms=100 sen=0 fg=1"));
        String text = DiagnosticsCollector.stepStatsText(entries);
        assertTrue(text, text.startsWith("Last 4 steps (max 200, cross-process): "));
        assertTrue(text, text.contains("  Rear Cabin OPEN: 1: framed 0, no-frames 1, error 0\n"));
        assertTrue(text, text.contains("  Rear Cabin CLOSE: 1: close 1, median 0.2s, max 0.2s, >1s 0\n"));
        assertTrue("Rear Cabin sorted before Front Cabin",
                text.indexOf("  Rear Cabin OPEN:") < text.indexOf("  Front Cabin OPEN:"));
        assertTrue(text, text.contains("  Rear Cabin OPEN · Sentry ON: 1: framed 0, no-frames 1, error 0\n"));
        assertTrue(text, text.contains("  Front Cabin OPEN · Main screen fg: 1: framed 1, no-frames 0, error 0\n"));
        assertTrue(text, text.contains("  Rear Cabin OPEN · closed 3-6s ago: 1"));
        assertTrue(text, text.contains("  Rear Cabin REOPEN · not just released: 1"));
        assertTrue(text, text.contains("  Surround streaming: 1: close 1, median 0.2s, max 0.2s, >1s 0;"
                + " next open 1, no-frames 1\n"));
        assertTrue(text, text.contains("Rear Cabin OPEN -> no frames in 15s (HAL silent (accepted request, no callbacks)"
                + ": starts=0 results=0 fail=1 lost=0); sentry=1, main=bg, sinceClose=4.5s (close took 0.2s), surround=streaming"));
        assertTrue(text, text.contains("Rear Cabin REOPEN -> framed 8.7s, old close 8.5s"));
        assertTrue("Newest first", text.indexOf("Front Cabin OPEN -> framed") < text.indexOf("Rear Cabin CLOSE -> closed"));
    }

    /**
     * 2.11.5（项目所有者 2026-10-15 批准，第 D0、D1、D3 项）：关座舱时环视那一条单独数（不算步数），按环视是不是第一台、主界面在不在前分开；
     * 丢了之后那一次关单算一行；存下的「我们的输出接不住」里开始 0 的照今天的规矩写成 HAL 只回了错误；环视那一台是第几台写在那一步后面。
     */
    @Test
    public void stepStatisticsSplitTheSurroundSideByLineageAndMainScreen() {
        java.util.List<com.kooo.evcam.camera.StepStats.Entry> entries = java.util.Arrays.asList(
                com.kooo.evcam.camera.StepStats.parse("v1 t=1000 k=front c=2 m=OPEN r=NO_FRAMES ms=15000"
                        + " cnt=STARVING st=0 res=0 fail=2 lost=1 sl=5 slr=CAME_BACK"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=2000 k=front c=2 m=CLOSE r=CLOSED ms=5798 ck=LOSS err=DEVICE_ERROR:4"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=3000 k=front c=2 m=COUPLE r=STALLED ms=8121 fg=0 sl=5"
                        + " slr=CAME_BACK cc=back,left cw=DARK_RELEASE lr=-35 a1=0 our=RESCUE ourms=8100 ign=ACC"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=4000 k=front c=2 m=COUPLE r=STEADY ms=100 fg=0 sl=1"
                        + " slr=TAKEN cc=back,left cw=DARK_RELEASE lr=29900 a1=1"));
        String text = DiagnosticsCollector.stepStatsText(entries);
        assertTrue(text, text.startsWith("Last 2 steps (max 200, cross-process): "));
        assertTrue(text, text.contains("  Surround CLOSE(after-loss): 1: close 1, median 5.8s, max 5.8s, >1s 1\n"));
        assertTrue(text, text.contains("  Surround OPEN · Surround later than 1st: 1: framed 0, no-frames 1, error 0\n"));
        assertTrue(text, text.contains("    Total: 2: stalled 1, max gap 8.1s\n"));
        assertTrue(text, text.contains("    Surround later than 1st · Main screen bg: 1: stalled 1, max gap 8.1s\n"));
        assertTrue(text, text.contains("    Surround 1st since reinit · Main screen bg: 1: stalled 0\n"));
        assertTrue(text, text.contains("Surround OPEN -> no frames in 15s (HAL errors only (fail=2, lost=1): starts=0 results=0 fail=2 lost=1)"));
        assertTrue(text, text.contains(", Surround #5 (reset: reappeared in CameraService)"));
        assertTrue(text, text.contains("Latest 10 Surround-during-cabin-close checks (newest first):\n"));
        assertTrue(text, text.contains("close Front Cabin, Rear Cabin (DARK_RELEASE): Surround stalled 8.1s (measured until +8.1s: we rescued it)"
                + "; last frame -35 ms vs close end; no frame after +1s; Surround #5 (reset: reappeared in CameraService); main bg; ign ACC"));
        assertTrue("Newest first", text.indexOf("Surround steady (max gap 0.1s)") < text.indexOf("Surround stalled 8.1s ("));
        assertFalse("COUPLE entries excluded from Latest 30 steps", text.substring(text.indexOf("Latest 30 steps"),
                text.indexOf("Latest 10 Surround-during-cabin-close")).contains("DARK_RELEASE"));
    }

    /**
     * 2.11.6（项目所有者 2026-10-15 定：关座舱前先关环视）：环视开回来的那几次单独一组 —— 出画面 / 没画面 / 出错、出画面用时、环视断了多久、
     * 中间座舱关得慢的几次；那一步自己那一行带着这一趟。座舱的关记「环视关着」，进「关座舱时先短暂关环视」那一组。没有的时候也有一句。
     */
    @Test
    public void stepStatisticsCountTheSurroundFirstReopens() {
        java.util.List<com.kooo.evcam.camera.StepStats.Entry> none = java.util.Collections.singletonList(
                com.kooo.evcam.camera.StepStats.parse("v1 t=1000 k=left c=1 m=CLOSE r=CLOSED ms=220 sur=STREAMING"));
        String empty = DiagnosticsCollector.stepStatsText(none);
        assertTrue(empty, empty.contains("  Surround reopens after surround-first cabin close: none yet\n"));
        java.util.List<com.kooo.evcam.camera.StepStats.Entry> entries = java.util.Arrays.asList(
                com.kooo.evcam.camera.StepStats.parse("v1 t=1000 k=front c=2 m=CLOSE r=CLOSED ms=150"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=1100 k=left c=1 m=CLOSE r=CLOSED ms=140 sur=CLOSED"),
                com.kooo.evcam.camera.StepStats.parse("v1 t=1200 k=front c=2 m=OPEN r=FRAMED ms=230 sfs=290 sfc=140"),
                com.kooo.evcam.camera.StepStats.parse(
                        "v1 t=2000 k=front c=2 m=OPEN r=NO_FRAMES ms=15000 sfs=6500 sfc=6200"));
        String text = DiagnosticsCollector.stepStatsText(entries);
        assertTrue(text, text.contains("  Surround reopens after surround-first cabin close: 2: framed 1, no-frames 1, error 0"
                + "; frame median 0.2s, max 0.2s; surround gap median 0.5s, max 0.5s"
                + "; slow cabin closes (>1s) 1 (reopen no-frames 1)\n"));
        assertTrue(text, text.contains("Surround OPEN -> framed 0.2s (surround-first reopen: opened +0.3s,"
                + " cabin close 0.1s, surround gap 0.5s)"));
        assertTrue(text, text.contains("  Surround closed: 1: close 1"));
    }

    @Test
    public void everyStepBucketHasItsOwnText() {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String bucket : new String[]{"sentry:0", "sentry:1", "sentry:2", "sentry:?", "main:yes", "main:no",
                "main:?", "close:none", "close:<3", "close:3-6", "close:6-30", "close:>30", "release:yes",
                "release:no", "lineage:first", "lineage:later", "lineage:?"}) {
            String text = DiagnosticsCollector.bucketText(bucket);
            assertFalse(bucket + " not formatted", text.equals(bucket));
            assertTrue(bucket + " duplicates another bucket", seen.add(text));
        }
    }
}
