package com.kooo.evcam.zeekr;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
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
    public void leavesPureAsciiUnchanged() {
        String ascii = "app 4.25.5.52-alpha+dev.8dffeb2 recording=true cameraUsable=true";
        assertEquals(ascii, DiagEnglishTranslator.translate(ascii));
    }
}
