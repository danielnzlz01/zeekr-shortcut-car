package com.kooo.evcam.zeekr;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = android.app.Application.class)
public class DiagEnglishTranslatorTest {

    @Test
    public void translatesRepresentativeReportSectionsToEnglish() {
        String sample = String.join("\n",
                "## 2.3.2 Channel Scheduler",
                "快照：1 秒前（进程里那一个调度每一轮最后记一份）",
                "登记表：PREVIEW+RECORDING（录 环视）；亮屏；前台服务在",
                "能用相机：能 —— 主界面在前",
                "手上：没有",
                "在等：没在等",
                "别人引起的变化：没有过",
                "车机睡醒：这个进程里没见过",
                "相机服务的通知：挂着，6 分 50 秒前挂上（挂上以后听满 3 秒才开、改输出、救）",
                "问相机服务：还没问过（被拿着的一路有人要时每 30 秒问一次，只问，不开）",
                "  环视（相机 2）：在出画面",
                "    该开：是（为 录像）；实际：开着 6 分 47 秒",
                "    救援梯子：没在救",
                "## 2.6 BlackBox",
                "12-20 16:23:01.641  后视镜灯：blindSpot L0 R0, doorWarning L1 R0",
                "12-20 16:23:01.655  盲区画面（HUD）：显示「左」（开门预警亮）",
                "12-20 16:24:41.281  熄屏时在录像：录像停不停由相机管家在通道算黑时定（黑满 30 秒、或者车机要睡），照现在的车和设置是「接着录环视」（熄屏持续录制开、启动自动录制开）",
                "12-20 16:25:11.284  通道：熄屏，哨兵 开、熄屏持续录制开 → 环视留下（录像）, screenOff +30003ms",
                "12-20 16:25:58.706  相机服务: 1 被占用（不是我们：它从相机列表消失了）",
                "12-20 16:26:27.943  主界面重建：接回留着的预览画布 环视（同一块画布，通道不动）",
                "12-20 16:10:50.862  自动遮阳帘：日落后行车打开遮阳帘 (2026-12-20)",
                "## 5. Storage",
                "U 盘（2F7D-69E5） · 剩余 120.5 GB / 共 230.9 GB",
                "## 6. Current Configuration",
                "Effective profile: 配置 zeekr_7x（极氪7X（环视合成流））",
                "  画质档 balanced",
                "    录制  分辨率=auto 帧率=20 码率=medium 编码=auto 分段=5分钟 排列=四宫格",
                "  cabin1（未启用）"
        );

        String out = DiagEnglishTranslator.translate(sample);
        assertFalse("Expected zero CJK chars in translated sample, got:\n" + out,
                DiagEnglishTranslator.containsCjk(out));
        assertTrue(out.contains("SideView (HUD): show Left (door warning)"));
        assertTrue(out.contains("Channel: screen dark, sentry=ON, keepDarkRec=ON -> keeping surround (recording)"));
        assertTrue(out.contains("Zeekr 7X (Surround Composite)"));
        assertTrue(out.contains("USB (2F7D-69E5)"));
        assertTrue(out.contains("Auto-Sunshade: opening shade after sunset while driving"));
    }

    @Test
    public void translatesJsonSettingsStringsInPlace() throws Exception {
        JSONObject root = new JSONObject();
        JSONObject stores = new JSONObject();
        JSONObject profile = new JSONObject();
        profile.put("value", "环视 + 后座舱");
        stores.put("zeekr_7x_multi.name", profile);
        root.put("stores", stores);

        DiagEnglishTranslator.translateJsonStringsInPlace(root);
        assertEquals("Surround + Rear Cabin",
                root.getJSONObject("stores").getJSONObject("zeekr_7x_multi.name").getString("value"));
    }

    @Test
    public void translatesResidualHistoricalLinesToZeroCjk() {
        String residual = String.join("\n",
                "12-20 14:10:32.550  通道：车机睡醒了（睡了 7534 秒）：它醒来会把相机重新初始化一遍，醒来满 8 秒再开相机",
                "12-20 14:48:16.188  「这一趟要录」还在（亮屏，SCREEN_OFF 停的）：接着录",
                "12-20 14:48:16.688  前台服务 CameraForegroundService onCreate",
                "12-20 14:48:16.847  通道：相机服务的通知 0.4 秒前才挂上，之前别人动没动过相机听不到，听满 3 秒再开环视",
                "12-20 15:18:10.000  回到前台的提示：主界面是应用带到前面的，5 秒没人碰屏幕就退回后台",
                "12-20 15:18:11.000  后视镜贴边收起：放开相机登记，画面留在会话里（不重建）",
                "12-20 15:18:12.000  车辆信号（限量后补记，时刻不是变化的时刻）：gear D → P (+1 skipped)",
                "12-20 15:18:13.000  盲区画面（HUD）「右」边框：黄（盲区指示灯亮，往这一侧打着转向灯），闪",
                "12-20 15:18:14.000  新的一趟（reboot）：撤掉「这一趟要录」",
                "12-20 15:18:15.000  自动遮阳帘：检测到车内手动调节遮阳帘（9 -> 6），本行程暂停自动开合",
                "12-20 15:18:16.000  通道：熄屏，环视放开（哨兵关）, screenOff +30000ms",
                "12-20 15:18:17.000  关相机小结：环视 这一次开 30 分 6 秒：重配 0 次（加输出 0、摘死 0、救援 0），没为摘输出重建过",
                "12-20 15:18:18.000  后视镜放回来：画面还在会话里，直接接着显示",
                "12-20 15:18:19.000  通道：开 环视 时的情形：哨兵 0（关）；点火 5.8 秒前变过、主驾门 4.1 秒前变过、屏幕电源事件 9.4 秒前变过；主界面在后台"
        );
        String out = DiagEnglishTranslator.translate(residual);
        assertFalse("Expected zero CJK chars, got:\n" + out, DiagEnglishTranslator.containsCjk(out));
        assertFalse("Expected no duplicate 'ago ago', got:\n" + out, out.contains("ago ago"));
        assertTrue(out.contains("FGS CameraForegroundService onCreate"));
        assertTrue(out.contains("Foreground return prompt:"));
        assertTrue(out.contains("Vehicle signal (rate-limited backfill"));
        assertTrue(out.contains("Camera close summary:"));
    }

    @Test
    public void translatesLiveBundleResidualLinesToZeroCjk() {
        String liveResidual = String.join("\n",
                "    会话：配好 1 分 1 秒前；要的 预览（46 秒前）、录像（7 分 44 秒前）；留着 HUD 盲区画面（50 秒前）；死：没有；交给管线留着，等离开会话再放：HUD 盲区画面",
                "    来历：上一次重置以来开过 7 台（上次重置：head-unit boot，12-20 15:18:10）；最近开的那一台是第 7 台；最后一次关完：没有记录",
                "12-20 15:11:51.333  盲区画面（HUD）「右」边框：黄（盲区指示灯亮，往这一侧打着转向灯），闪",
                "12-20 17:19:59.097  环视：车机重新初始化后第 5 次打开（上次重置：head-unit boot，12-20 15:18:10，2 小时 1 分前）",
                "12-19 01:26:28.545  录像：CameraKeeper decided dark-stop（停着车，哨兵模式没开，环视放开）：stopping recording now；亮屏后恢复录像",
                "12-19 01:26:28.962  停止录像：后座舱 文件 20261219_012528_cabinrear.mp4 收好；这一次录像：环视 加入 3 次，退出 3 次",
                "12-19 01:26:29.031  录像：相机 2（环视）的录像输出随相机关：录制器放掉（停 0.1 秒）",
                "12-19 01:26:29.175  关相机小结：环视 这一次开 30 分 6 秒：重配 0 次（加输出 0、摘死 0、救援 0），没为摘输出重建过",
                "12-19 01:26:31.197  停滞监控：熄屏 30 秒，相机都关，没有要盯的，停下",
                "12-19 09:32:36.461  通道：我们上一次关它 486 分 8 秒前，关 0.1 秒；车机拿过它 162 分 57 秒，40 分 10 秒前放开；环视在出画面"
        );
        String out = DiagEnglishTranslator.translate(liveResidual);
        assertFalse("Expected zero CJK chars in live bundle lines, got:\n" + out,
                DiagEnglishTranslator.containsCjk(out));
        assertFalse("Expected no '上x重置' corruption, got:\n" + out, out.contains("上x重置"));
        assertTrue(out.contains("last reset"));
        assertTrue(out.contains("handed to pipeline, release on session exit"));
        assertTrue(out.contains("head-unit held it"));
    }

    @Test
    public void leavesPureAsciiUnchanged() {
        String ascii = "app 4.25.5.52-alpha+dev.8dffeb2 recording=true cameraUsable=true";
        assertEquals(ascii, DiagEnglishTranslator.translate(ascii));
    }
}
