/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fork-isolated export-time translator that converts upstream Chinese diagnostics text,
 * Channel Scheduler snapshots, BlackBox lifecycle entries, and profile labels into clean
 * English without modifying upstream camera/service source files (keeping daily upstream
 * syncs conflict-free).
 */
public final class DiagEnglishTranslator {

    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]");

    /**
     * Phrase pairs applied longest-first so compound clauses always match before shorter words.
     */
    private static final String[][] PHRASES = {
            // --- Channel Scheduler (## 2.3.2) ---
            {"进程里那一个调度每一轮最后记一份", "last recorded round of the process channel scheduler"},
            {"用的时候挂上：人在车上，或者停车着还有人要相机、还有相机没关完", "attached while active: occupant in car, or parked with pending camera consumers/close"},
            {"挂上以后听满 3 秒才开、改输出、救", "waits 3s after attach before open/reconfigure/recover"},
            {"被拿着的一路有人要时每 30 秒问一次，只问，不开", "polls every 30s when a contended camera is wanted (query only)"},
            {"前台服务是主界面在前时起的（或那时刷新过）", "FGS started/refreshed while MainActivity was foreground"},
            {"上一次重置以来开过", "opens since last reset:"},
            {"最近开的那一台是第", "latest open was #"},
            {"最后一次关完", "last close completed"},
            {"车机重新初始化后第", "open # since head-unit re-init:"},
            {"相机服务的通知：摘掉（停车着，相机都关了、没人要）", "CameraService listener: detached (parked, all cameras closed, no consumers)"},
            {"相机服务的通知：挂着", "CameraService listener: attached"},
            {"相机服务的通知", "CameraService listener"},
            {"相机服务最后一句", "CameraService last report"},
            {"相机服务：访问优先级变了；我们此刻", "CameraService: access priority changed; current"},
            {"相机服务: 1 被占用（不是我们：它从相机列表消失了）", "CameraService: cam 1 unavailable (external: vanished from camera list)"},
            {"相机服务: 2 空闲（可我们开着它：相机服务乱报，算别人引起的变化）", "CameraService: cam 2 reported available while held by us (spurious; counted as external change)"},
            {"相机服务乱报，算别人引起的变化", "CameraService spurious report, counted as external change"},
            {"相机服务说它不在，不抢，等它空出来", "CameraService says unavailable, not preempting, waiting"},
            {"之前相机服务的缓存里没有它", "previously missing from CameraService cache"},
            {"相机服务的缓存里没有这一路", "camera missing from CameraService cache"},
            {"问相机服务：还没问过", "CameraService poll: none yet"},
            {"每 30 秒问一次相机服务", "polling CameraService every 30s"},
            {"这个进程里没见过", "not observed in this process"},
            {"别人引起的变化：没有过", "external changes: none"},
            {"别人引起的变化", "external change"},
            {"别人引起的", "external"},
            {"我们引起的", "caused by us"},
            {"我们开着", "held by us"},
            {"我们没有关过它的记录", "no prior close recorded by us"},
            {"我们上一次关它", "last closed by us"},
            {"车机睡醒（照它醒来会重新初始化相机算）", "head-unit wake (counts as camera re-init)"},
            {"车机睡醒了", "head unit woke up"},
            {"它醒来会把相机重新初始化一遍", "re-initializes cameras on wake"},
            {"能用相机：能 —— 主界面在前", "camera usable: yes (MainActivity foreground)"},
            {"能用相机：能 ——", "camera usable: yes —"},
            {"能用相机：", "camera usable: "},
            {"最近一次开不起来", "last open failure"},
            {"最近一次丢了", "last lost"},
            {"救援梯子：没在救", "recovery ladder: idle"},
            {"救援梯子", "recovery ladder"},
            {"这一台的一轮", "current camera round"},
            {"这一路手上的", "active on this channel"},
            {"在等：没在等", "waiting: none"},
            {"手上：没有", "in-flight: none"},
            {"没在等", "none"},
            {"没在救", "idle"},
            {"没有记录", "none recorded"},
            {"车机睡醒", "head-unit wake"},
            {"问相机服务", "CameraService poll"},
            {"快照：", "snapshot: "},

            // --- BlackBox Lifecycle / Screen / Dark Recording ---
            {"熄屏时在录像：录像停不停由相机管家在通道算黑时定（黑满 30 秒、或者车机要睡），照现在的车和设置是「接着录环视」（熄屏持续录制开、启动自动录制开）",
                    "Recording at screen-off: CameraKeeper decides at dark threshold (+30s or sleep); current policy: keep recording surround (screenOffKeepRec=ON, autoRec=ON)"},
            {"通道：熄屏，哨兵 开、熄屏持续录制开 → 环视留下（录像）",
                    "Channel: screen dark, sentry=ON, keepDarkRec=ON -> keeping surround (recording)"},
            {"录像：通道对环视的熄屏决定是", "Recording: dark-screen verdict for surround is"},
            {"从下一段起按「熄屏后的帧率」", "starting next segment at screen-off FPS"},
            {"（视频流配置更低的照低的）录", "(or stream config if lower)"},
            {"马上切一段，按视频流配置的帧率录", "cutting segment now, restoring full stream FPS"},
            {"熄屏：后视镜放开相机", "Screen off: Super Mirror released camera"},
            {"熄屏：盲区画面停止监听、移走窗口", "Screen off: SideView stopped listening and removed window"},
            {"停车：关掉开着的界面", "Parked: closing open UI activities"},
            {"主界面重建：接回留着的预览画布", "MainActivity recreated: reattached retained preview canvas"},
            {"主界面销毁：预览画布交给管线，管线留给应用", "MainActivity destroyed: handed preview canvas to pipeline"},
            {"主界面留下的预览画布没人接回：", "MainActivity retained preview canvas unclaimed: "},
            {"后视镜留下的画布没人接回：", "Mirror retained canvas unclaimed: "},
            {"那一块已经离开会话，放掉", "left session, released"},
            {"主界面是应用带到前面的", "MainActivity brought to foreground by app"},
            {"秒没人碰屏幕就退回后台", "s idle timeout -> returning to background"},
            {"还在数时界面被盖住或离开了", "activity covered or left during countdown"},
            {"主界面退回后台", "MainActivity moved to background"},
            {"主界面不在前", "MainActivity not foreground"},
            {"主界面在前", "MainActivity foreground"},
            {"主界面在后台", "MainActivity background"},
            {"等主界面回到前台", "waiting for MainActivity foreground"},
            {"前台服务是后台起的", "FGS started from background"},
            {"前台服务停掉", "FGS stopped"},
            {"前台服务在", "FGS active"},
            {"刷新前台服务", "refreshing FGS"},
            {"相机管家定了熄屏停", "CameraKeeper decided dark-stop"},
            {"停着车，哨兵模式没开", "parked with Sentry OFF"},
            {"现在停录", "stopping recording now"},
            {"录像停止原因", "recording stop reason"},
            {"录像文件封好了", "recording file finalized"},
            {"编码器放掉", "encoder released"},
            {"录像输出留在会话里", "recording output kept in session"},
            {"等下一次本来要动通道或关相机时一起摘", "deferred removal until next session/close"},
            {"屏幕黑满", "screen dark for"},
            {"没有要盯的", "nothing to monitor"},
            {"亮屏或再有要盯的时接着看", "will resume on screen-on or next demand"},

            // --- SideView / Blind Spot / Mirror / HUD ---
            {"盲区画面（HUD）：接回留着的画布（同一块画布，通道不动）", "SideView (HUD): reattached retained canvas (same canvas, channel unchanged)"},
            {"盲区画面（HUD）：移走窗口（原厂画面在：挡位", "SideView (HUD): removed window (stock UI active: gear"},
            {"盲区画面（HUD）：移走窗口（显示结束，不在 D 挡（挡位", "SideView (HUD): removed window (done, not in D (gear"},
            {"盲区画面（HUD）：移走窗口（离开 D 挡 30 秒）", "SideView (HUD): removed window (left D gear 30s ago)"},
            {"盲区画面（HUD）：移走窗口（", "SideView (HUD): removed window ("},
            {"盲区画面（HUD）：显示「左」（开门预警亮）（窗口没备着，现在挂）", "SideView (HUD): show Left (door warning; mounting window)"},
            {"盲区画面（HUD）：显示「右」（开门预警亮）（窗口没备着，现在挂）", "SideView (HUD): show Right (door warning; mounting window)"},
            {"盲区画面（HUD）：显示「左」（盲区指示灯亮）（窗口没备着，现在挂）", "SideView (HUD): show Left (blind-spot lamp; mounting window)"},
            {"盲区画面（HUD）：显示「右」（盲区指示灯亮）（窗口没备着，现在挂）", "SideView (HUD): show Right (blind-spot lamp; mounting window)"},
            {"盲区画面（HUD）：显示「左」（开门预警亮）", "SideView (HUD): show Left (door warning)"},
            {"盲区画面（HUD）：显示「右」（开门预警亮）", "SideView (HUD): show Right (door warning)"},
            {"盲区画面（HUD）：显示「左」（盲区指示灯亮）", "SideView (HUD): show Left (blind-spot lamp)"},
            {"盲区画面（HUD）：显示「右」（盲区指示灯亮）", "SideView (HUD): show Right (blind-spot lamp)"},
            {"盲区画面（HUD）：收起「左」，窗口备着", "SideView (HUD): hid Left (window kept ready)"},
            {"盲区画面（HUD）：收起「右」，窗口备着", "SideView (HUD): hid Right (window kept ready)"},
            {"盲区画面（HUD）：淡出中又显示「左」", "SideView (HUD): re-shown Left during fade-out"},
            {"盲区画面（HUD）：淡出中又显示「右」", "SideView (HUD): re-shown Right during fade-out"},
            {"盲区画面（HUD）：D 挡，窗口备着", "SideView (HUD): D gear, window pre-mounted"},
            {"盲区画面（HUD）「左」边框：红（开门预警亮），闪", "SideView (HUD) Left border: red flashing (door warning)"},
            {"盲区画面（HUD）「右」边框：红（开门预警亮），闪", "SideView (HUD) Right border: red flashing (door warning)"},
            {"盲区画面（HUD）「左」边框：黄（盲区指示灯亮）", "SideView (HUD) Left border: yellow (blind-spot)"},
            {"盲区画面（HUD）「右」边框：黄（盲区指示灯亮）", "SideView (HUD) Right border: yellow (blind-spot)"},
            {"盲区画面（HUD）「左」边框：去掉", "SideView (HUD) Left border: cleared"},
            {"盲区画面（HUD）「右」边框：去掉", "SideView (HUD) Right border: cleared"},
            {"盲区画面（HUD）出画面：显示后", "SideView (HUD) first frame after"},
            {"盲区画面（HUD）声明了输出、登记了", "SideView (HUD) declared output & registered"},
            {"开环视、把画布加进会话都由通道调度做", "channel scheduler handles surround open & session attach"},
            {"盲区画面：找到 HUD 那块屏", "SideView: found HUD display"},
            {"盲区画面：停止监听", "SideView: stopped listening"},
            {"盲区画面（", "SideView ("},
            {"盲区画面", "SideView"},
            {"往盲区指示灯亮的一侧打转向灯", "turn signal toward active blind-spot side"},
            {"往这一侧打着转向灯", "turn signal active on this side"},
            {"显示后视（窗口没备着，现在挂）", "show rear view (mounting window)"},
            {"收起后视", "hid rear view"},
            {"后视镜灯连接：接上了", "Mirror lamps connected"},
            {"后视镜灯停了", "mirror lamps paused"},
            {"后视镜灯：", "Mirror lamps: "},
            {"后视镜窗口移走", "Mirror window removed"},
            {"后视镜贴边收起，放开相机登记", "Mirror docked to edge, released camera claim"},
            {"后视镜放回来，画面还在会话里，直接接着显示", "Mirror undocked, surface still in session, resuming directly"},
            {"环视画布交给管线留着", "surround canvas retained by pipeline"},
            {"那一路不动", "channel unchanged"},
            {"没人接回的等它离开会话再放", "unclaimed surfaces released when leaving session"},
            {"HUD 投屏（试验性）：蓝牙已连接，自动请求投屏授权", "HUD Mirror (exp): BT connected, auto-requesting projection consent"},
            {"HUD 投屏（试验性）：请求屏幕录制授权", "HUD Mirror (exp): requesting screen capture consent"},
            {"HUD 投屏（试验性）：已开启", "HUD Mirror (exp): started"},
            {"HUD 投屏（试验性）：已停止", "HUD Mirror (exp): stopped"},
            {"HUD 投屏（试验性）：蓝牙自动启动跳过", "HUD Mirror (exp): BT auto-start skipped"},
            {"HUD AR导航窗口已挂载到屏", "HUD AR-Nav window mounted on display"},

            // --- Camera Operations / Contention / Recording ---
            {"共享预览流最多能挂 4 块画布（预览、超级镜子、盲区画面的中控屏和 HUD 共用）",
                    "shared preview stream supports up to 4 canvases (preview, Super Mirror, center & HUD SideView)"},
            {"环视最长断帧不到", "surround max frame gap <"},
            {"后座舱最长断帧不到", "rear cabin max frame gap <"},
            {"这段时间里", "during this window "},
            {"被拿走之后", "after being preempted:"},
            {"从相机列表消失；我们此刻", "vanished from camera list; current"},
            {"回到相机列表，消失了", "returned to camera list, absent for"},
            {"争用：", "Contention: "},
            {"通道：开", "Channel: open"},
            {"通道：关", "Channel: close"},
            {"通道：改输出", "Channel: reconfigure"},
            {"时的情形：哨兵", "context: sentry"},
            {"点火起来以后没变过、主驾门起来以后没变过、屏幕电源事件起来以后没变过",
                    "ignition/driver-door/screen-power unchanged since startup"},
            {"秒前变过、主驾门", "s ago, driver-door"},
            {"秒前变过、屏幕电源事件", "s ago, screen-power"},
            {"秒前说空闲（别人引起的）", "s ago reported available (external)"},
            {"按次序开相机：", "Sequential camera open: "},
            {"按次序关", "Sequential close"},
            {"录像：相机 ", "Recording: camera "},
            {"录制器建好了", "recorder created"},
            {"加入录像：文件按此刻起名；出画面到开录", "joined recording: filename anchored now; frame-to-record"},
            {"写进第一笔（文件", "wrote first chunk (file"},
            {"，开录后", ", after start"},
            {"录制器已启动", "Recorder started"},
            {"录制服务销毁", "RecordingService destroyed"},
            {"开录落定：", "Recording settled: "},
            {"路在录", "stream(s) recording"},
            {"开录（", "Start recording ("},
            {"；不等环视，每一路带着录像输出出了画面就加入", "; each stream joins as soon as first frame arrives"},
            {"录像写到", "Recording to"},
            {"；此刻挂着的盘：", "; mounted volumes: "},
            {"；第一次；在录：还没有", "; first start; recording: none yet"},
            {"拍照：存下", "Photo: saved"},
            {"路，用时", "cam(s), took"},
            {"拍照通道就绪", "photo channel ready"},
            {"拍照通道已挂入会话", "photo channel attached to session"},
            {"请求帧率区间", "requested FPS range"},
            {"可变区间，自动曝光仍可能下滑到下限", "variable range, AE may drop to lower bound"},
            {"相机送来", "camera delivered"},
            {"实际渲染", "actually rendered"},
            {"合成流预览尺寸", "composite preview size"},
            {"识别到 5 条 4px 分隔带，画面边长 1280px", "detected 5 x 4px separator bands, tile size 1280px"},
            {"已知实测尺寸", "verified measured size"},
            {"按配置摆位: 已应用", "layout applied:"},
            {"这一格没有任何变换，视图", "no transform on this cell, view"},
            {"环视画布缓冲区尺寸已恢复为", "surround canvas buffer size restored to"},
            {"不满足录制条件：未检测到 U 盘，插入后自动开始录制", "Recording skipped: USB drive not detected; will auto-start when inserted"},

            // --- Automations / Vehicle Signals / Storage / UI ---
            {"自动遮阳帘：已预约停车日出关闭（", "Auto-Sunshade: scheduled parked sunrise close ("},
            {"，车机醒着时离线执行）", ", runs offline if head unit awake)"},
            {"自动遮阳帘：日出/日落时刻到达，立即检查", "Auto-Sunshade: sunrise/sunset alarm fired, evaluating"},
            {"自动遮阳帘：日落后行车打开遮阳帘", "Auto-Sunshade: opening shade after sunset while driving"},
            {"自动遮阳帘：日出后关闭遮阳帘", "Auto-Sunshade: closing shade after sunrise"},
            {"自动遮阳帘：停车日出跳过", "Auto-Sunshade: parked sunrise skipped"},
            {"位于有顶棚信任区域", "inside covered Trusted Area"},
            {"仍在有顶棚信任区域", "still inside covered Trusted Area"},
            {"日间开车仍会自动关闭", "will still auto-close when driving in daylight"},
            {"驶出后再自动关闭", "will auto-close after leaving zone"},
            {"检测到车内手动调节遮阳帘，本行程暂停自动开合", "manual sunshade adjustment detected; pausing auto-sunshade for this trip"},
            {"自动遮阳帘：已打开", "Auto-Sunshade: opened"},
            {"自动遮阳帘：已关闭", "Auto-Sunshade: closed"},
            {"自动遮阳帘：", "Auto-Sunshade: "},
            {"远程车控 ", "Car control "},
            {"离车快照：", "Park snapshot: "},
            {"行程充电同步：BT回传", "Trip/charge sync: BT reply"},
            {"行程充电同步：", "Trip/charge sync: "},
            {"哨兵提醒：哨兵读数", "SentryAlerts: sentry reading"},
            {"开始看哨兵", "Sentry watcher started"},
            {"只在熄屏持续录制正在录时发", "only sends photo while dark recording is active"},
            {"附带画面", "with photo"},
            {"全驾驶者离线太阳时", "all-driver offline solar timer"},
            {"哨兵日出兜底", "Sentry sunrise fallback"},
            {"车辆信号开始收集（核心：只读离散信号）", "Telemetry started (core: discrete signals only)"},
            {"车辆信号：停车，只读判人回来的那几项，浮点传感器、定位、后视镜灯停了",
                    "Telemetry: parked, keeping wake-detection signals only; floats/GPS/mirror-lamps paused"},
            {"车辆信号起点", "Telemetry initial snapshot"},
            {"车辆信号连接", "Car link"},
            {"车辆信号：", "Vehicle signal: "},
            {"行驶信息来源", "Drive telemetry source"},
            {"行驶信息", "Drive telemetry"},
            {"显示屏起点", "Displays initial snapshot"},
            {"显示屏：", "Display: "},
            {"；现有屏", "; active displays"},
            {"；可交互=是", "; interactive=yes"},
            {"；可交互=否", "; interactive=no"},
            {"（新增）", " (added)"},
            {"登记表：", "Registry: "},
            {"心跳 ", "Heartbeat "},
            {"后台服务 ", "Service "},
            {"主界面 ", "MainActivity "},
            {"存储检查:", "Storage check:"},
            {"开始执行存储清理检测...", "Starting storage cleanup check..."},
            {"存储清理检测完成", "Storage cleanup check finished"},
            {"删掉最旧的录像", "deleted oldest recordings"},
            {"照片当前占用:", "Photos currently using:"},
            {"照片未超过限制，无需清理", "Photos under limit, no cleanup needed"},
            {"检测到 1 个外置存储卷", "Detected 1 external storage volume"},
            {"U盘检测缓存已清除", "USB detection cache cleared"},
            {"悬浮按钮大小已更新", "Floating button size updated"},
            {"悬浮按钮外观已更新:", "Floating button style updated:"},
            {"录制悬浮窗创建成功", "Recording floating overlay created"},
            {"界面语言:", "UI language:"},

            // --- Config & Profile Section (## 6) & Storage (## 5) ---
            {"极氪7X（环视合成流）", "Zeekr 7X (Surround Composite)"},
            {"环视 + 后座舱", "Surround + Rear Cabin"},
            {"环视合成流", "Surround Composite"},
            {"画质档 ", "quality="},
            {"分段=5分钟", "segment=5min"},
            {"分段=1分钟", "segment=1min"},
            {"排列=四宫格", "layout=2x2-grid"},
            {"分辨率=", "res="},
            {"帧率=", "fps="},
            {"码率=", "bitrate="},
            {"编码=", "codec="},
            {"分段=", "segment="},
            {"排列=", "layout="},
            {"四宫格", "2x2-grid"},
            {"（未启用）", " (disabled)"},
            {"未启用", "disabled"},
            {"质量 ", "quality="},
            {"摆放  ", "layout  "},
            {"预览  ", "preview  "},
            {"录制  ", "record  "},
            {"拍照  ", "photo  "},
            {"配置 ", "Profile "},
            {"U 盘（", "USB ("},
            {"剩余 ", "free "},
            {"/ 共 ", "/ total "},

            // --- Residual Historical BlackBox / CameraService / Scheduler / UI Phrases ---
            {"输入带左右镜像（系统对前置相机的默认翻转），翻回正常视角再编码", "input is horizontally mirrored (system front-cam default), flipping back before encoding"},
            {"摆位交给配置", "layout delegated to profile"},
            {"铺满整格", "fill cell"},
            {"（配置指定）", " (from profile)"},
            {"录音编码器输出格式", "Audio encoder output format"},
            {"录像的样子：", "Recording state: "},
            {"按快门", "shutter"},
            {"交给管线留着，等离开会话再放：", "handed to pipeline, release on session exit: "},
            {"上一次重置：", "last reset: "},
            {"车机开机", "head-unit boot"},
            {"车机要睡：相机都不要了，", "head unit entering sleep: releasing all cameras, "},
            {"「这一趟要录」还在", "trip-wants-recording flag still set"},
            {"撤掉「这一趟要录」", "cleared trip-wants-recording flag"},
            {"记下「这一趟要录」", "recorded trip-wants-recording flag"},
            {"进程被结束了，屏幕亮着时也接着录", "if process is killed, resume recording while screen is on"},
            {"查过盘就开录，不等环视", "start recording as soon as USB check passes, without waiting for surround"},
            {"卡顿监测：", "Stall monitor: "},
            {"接着看", "continuing"},
            {"接着录", "resuming recording"},
            {"挂上（人在车上）", "attached (occupant in car)"},
            {"挂上（停车着，有人要相机）", "attached (parked, camera consumer active)"},
            {"挂上（", "attached ("},
            {"配置变化：", "Config changed: "},
            {"存储（", "Storage ("},
            {"前台服务的提示", "Foreground service prompt"},
            {"回到前台的提示：", "Foreground return prompt: "},
            {"前台服务 ", "FGS "},
            {"前台服务", "FGS"},
            {"相机服务：", "CameraService: "},
            {"相机服务 ", "CameraService "},
            {"相机服务", "CameraService"},
            {"（初始状态：回放里没有它，", " (initial: absent from replay, "},
            {"还没开，相机服务说它不在 → 不抢，等它空出来", "not yet open; CameraService reports unavailable -> not preempting, waiting"},
            {"只问，不开", "query only, not opening"},
            {"才挂上，之前别人动没动过相机听不到，听满", " just attached; prior external changes missed, listening for"},
            {"还是不在", "still unavailable"},
            {"（回来了：", " (returned: "},
            {"放开了（相机服务报的；", "released (reported by CameraService; "},
            {"等通道安静", "waiting for channel quiet"},
            {"单独开", "opening solo"},
            {"报了别人引起的变化", "reported external change"},
            {"安静满", "quiet for"},
            {"睡了 ", "slept "},
            {"醒来满 ", "awake for "},
            {"U 盘能用了：", "USB ready: "},
            {"等了 ", "waited "},
            {"（盘不能用时头 2 分钟每 2 秒查一次）", " (polled every 2s for first 2m while USB unavailable)"},
            {"计划 ", "planned "},
            {"写到 ", "writing to "},
            {"；第一笔", "; first write"},
            {"；第一次", "; first time"},
            {"第一轮读数：", "first reading: "},
            {"第一次", "first time"},
            {"在录：", "recording: "},
            {"在录", " recording"},
            {"后视镜贴边收起：", "Mirror docked to edge: "},
            {"后视镜放回来：", "Mirror undocked: "},
            {"画面还在会话里，直接接着显示", "surface still in session, resuming directly"},
            {"放开相机登记，画面留在会话里（不重建）", "released camera claim, surface kept in session (no rebuild)"},
            {"顺带摘 ", "also detached "},
            {"留下的画布没人接回：", " retained canvas unclaimed: "},
            {"的会话里已经没有它，放掉", " session no longer has it, releasing"},
            {"（对账时读到，实际可能早到", " (read during reconcile, may have happened up to"},
            {"倒车 HUD 画面：", "Reverse HUD view: "},
            {"显示后视", "show rear view"},
            {"检测到车内手动调节遮阳帘（", "manual sunshade adjustment detected ("},
            {"），本行程暂停自动开合", "), pausing auto-sunshade for this trip"},
            {"车辆信号（限量后补记，时刻不是变化的时刻）：", "Vehicle signal (rate-limited backfill, timestamp approximate): "},
            {"「右」边框：黄（盲区指示灯亮，往这一侧打着转向灯），闪", " Right border: yellow flashing (blind-spot + turn signal)"},
            {"「左」边框：黄（盲区指示灯亮，往这一侧打着转向灯），闪", " Left border: yellow flashing (blind-spot + turn signal)"},
            {"边框：黄（盲区指示灯亮，往这一侧打着转向灯），闪", " border: yellow flashing (blind-spot + turn signal)"},
            {"边框：黄（盲区指示灯亮），闪", " border: yellow flashing (blind-spot)"},
            {"（窗口没备着，现在挂）", " (mounting window)"},
            {"新的一趟（", "New trip ("},
            {"哨兵提醒：", "SentryAlerts: "},
            {"已开启（", "enabled ("},
            {"接上了", "connected"},
            {"现在用不了相机", "camera unavailable right now"},
            {"先不开 ", "deferring open of "},
            {"等着（", "waiting ("},
            {"又有一路在录了", "another stream started recording"},
            {"一路都不在录持续了", "zero streams recording lasted"},
            {"一路都不在录", "zero streams recording"},
            {"有一路在录", "1+ stream recording"},
            {"这一段录", "this segment recorded"},
            {"屏幕还不知道黑没黑（进程刚起来 / 安卓刚亮）", "screen state unknown yet (process/Android just started)"},
            {"熄屏时在录像：录像停不停由相机管家在通道算黑时定（黑满 30 秒、或者车机要睡），照现在的车和设置是「黑满 30 秒停，亮屏后接着录」（熄屏持续录制开、启动自动录制开）",
                    "Recording at screen-off: CameraKeeper decides at dark threshold (+30s or sleep); current policy: stop at 30s dark and resume on screen-on (screenOffKeepRec=ON, autoRec=ON)"},
            {"通道：熄屏，环视放开（哨兵关）", "Channel: screen-off, surround released (sentry OFF)"},
            {"通道：要关 环视（熄屏），先收尾：录像封好文件再关，最多等", "Channel: closing surround (screen-off), finalizing recording first, max wait"},
            {"相机管家定了熄屏停（停着车，哨兵模式没开，环视放开）：现在停录；亮屏后接着录",
                    "CameraKeeper decided dark-stop (parked, sentry OFF, surround released): stopping recording now; will resume on screen-on"},
            {"退出录像（熄屏：环视放开，用", "exited recording (screen-off: surround released, took"},
            {"录制器停放（同一个录像输出），别的路照录：", "recorder stopped (shared output), other streams continue: "},
            {"的录像输出随相机关了：录制器放掉（停放", " recording output closed with camera: recorder released (stopped"},
            {"的录像输出随相机关：录制器放掉（停放", " recording output closed with camera: recorder released (stopped"},
            {"录制器停放（编码器放掉），录像输出留在会话里，等下一次本来要动通道或关相机时一起摘",
                    "recorder stopped (encoder released), recording output kept in session until next reconfigure/close"},
            {"熄屏放开了在录的几路（通道定的），录像随后停（相机管家）；各路：",
                    "screen-off released recording streams (channel decision), recording stopping next (CameraKeeper); streams: "},
            {"（通道定的）", " (channel decision)"},
            {"（相机管家）", " (CameraKeeper)"},
            {"，录像随后停", ", recording stopping next"},
            {"；各路：", "; streams: "},
            {"在录的几路", "recording streams"},
            {"没有别的路在录", "no other streams recording"},
            {"没有在录的录制器", "no active recorders"},
            {"没在录，车机要睡", "not recording, head unit entering sleep"},
            {"没在录", "not recording"},
            {"车机要睡", "head unit entering sleep"},
            {"前睡醒，等它把相机重新初始化完，醒来满", " ago woke up, waiting for camera re-init, awake for"},
            {"，等它把相机重新初始化完", ", waiting for camera re-init"},
            {"前睡醒", " ago woke up"},
            {"睡醒", " woke up"},
            {"再重开", " before reopen"},
            {"没人要 ", "no consumers for "},
            {"保持 30 秒（画面接着送进", "keeping 30 s (frames continue to"},
            {"保持取消（", "keep cancelled ("},
            {" 又要了）", " requested again)"},
            {"才开、改输出、救", " before open/reconfig/recover"},
            {"才开", " before open"},
            {"改输出", "reconfig output"},
            {"、救）", ", recover)"},
            {"，救）", ", recover)"},
            {" 内，驶出后再自动关闭", ", will auto-close after leaving zone"},
            {"已在目标位置（全开），跳过动作", "already at target position (fully open), skipping"},
            {"已在目标位置（全关），跳过动作", "already at target position (fully closed), skipping"},
            {"车机配置：已同步手机配置", "Car config: synced phone profile"},
            {"HUD 投屏（试验性）：未授予屏幕录制权限", "HUD Mirror (exp): screen capture permission denied"},
            {"这一段起按熄屏后的帧率录：", "switching to dark-screen recording FPS from this segment: "},
            {"这一段起恢复视频流配置的帧率：", "restoring configured stream FPS from this segment: "},
            {"这一段起恢复视频流配置的FPS：", "restoring configured stream FPS from this segment: "},
            {"注册回放：一声都没有（多半没连上相机服务），不据此记「不在」",
                    "registration replay: no callbacks (CameraService likely unreachable), not marking unavailable"},
            {"下载失败", "download failed"},
            {"停滞监控", "Stall monitor"},
            {"停止录像", "stop recording"},
            {"停录：", "Stop recording: "},
            {"停止", "stop"},
            {"照常关", "closing normally"},
            {"已关（", "closed ("},
            {"（熄屏：座舱放开）", " (screen-off: cabin released)"},
            {"关相机小结：", "Camera close summary: "},
            {"关相机：", "Close cameras: "},
            {"这一次开", "this session open"},
            {"这一次录像：", "this recording: "},
            {"带走留着的输出：", "released retained outputs: "},
            {"没为摘输出重建过", "no rebuild needed for output removal"},
            {"重配 ", "reconfig "},
            {"加输出 ", "added outputs "},
            {"摘死", "pruned dead"},
            {"救援 ", "recoveries "},
            {"相机都关，没有要盯的，停下，", "all cameras closed, nothing to monitor, paused, "},
            {"相机都关", "all cameras closed"},
            {"没有要盯的", "nothing to monitor"},
            {"停下", "paused"},
            {"之前先等它的录像输出（录制器在建，最多", "waiting for its recording output first (recorder starting, max"},
            {"之前等录像输出：", "waited for recording output: "},
            {"带着录像输出开", "opening with recording output"},
            {"的录像输出随相机关了：", " recording output closed with camera: "},
            {"的录像输出随相机关：", " recording output closed with camera: "},
            {"的录像输出随相机关了", " recording output closed with camera"},
            {"的录像输出摘掉了：", " recording output pruned: "},
            {"录制器放掉", "recorder released"},
            {"交给管线留着，等离开会话再放", "handed to pipeline, released on session exit"},
            {"等离开会话再放", "released on session exit"},
            {"交给管线留着", "handed to pipeline"},
            {"交给", "handed to "},
            {"停着车", "parked"},
            {"哨兵模式没开", "sentry mode off"},
            {"模式没开", "mode off"},
            {"亮屏后恢复录像", "will resume recording on screen-on"},
            {"亮屏后接着录", "will resume recording on screen-on"},
            {"后恢复录像", " -> will resume recording"},
            {"车机拿过它", "head-unit held it"},
            {"盲区指示灯亮", "blind-spot lamp on"},
            {"边框：黄", "border: yellow"},
            {"边框：", "border: "},
            {"边框", "border"},
            {"，闪", ", flashing"},
            {"闪", "flashing"},
            {"加入", "joined"},
            {"退出", "left"},
            {"上次重置", "last reset"},
            {"上一次重置", "last reset"},
            {"上一次", "last time"},
            {"小时", "h"},
            {"分前", "m ago"},
            {"打开", "open"},
            {"、关了 ", ", close "},
            {"，关了 ", ", close "},
            {"关了 ", "close "},
            {"，关 ", ", close "},
            {"关 ", "close "},
            {"秒前变过；", "s ago; "},
            {"收好", "finalized"},
            {"放开", " released"},
            {"停放", "stop"},
            {"停的", "stopped"},
            {"停 ", "stop "},
            {"车机 ", "head-unit "},
            {"文件 ", "file "},
            {"（留 ", " (kept "},
            {"（留", " (kept "},
            {"留 ", "kept "},
            {"死：", "dead: "},
            {"死 ", "dead "},
            {"死", "dead"},
            {"个（", " ("},
            {"点火 ", "ignition "},
            {"变过；", " ago; "},
            {"开着", "open"},
            {"输出 ", "outputs "},
            {"加 ", "add "},
            {"通道：", "Channel: "},
            {"通道", "channel"},
            {"画面", "view"},
            {"后视镜", "Mirror"},
            {"显示", "show "},
            {"收起", "hid "},
            {"左", "Left"},
            {"右", "Right"},
            {"设置 ", "Setting "},
            {"帧率：", "FPS: "},
            {"相机", "camera"},
            {"提醒", "alert"},
            {"的 ", " "},
            {"了", ""},
            {"要录像", "wants recording"},
            {"要录", "wants recording"},
            {"不在", "unavailable"},
            {"还在", "still active"},

            // --- Common Residual Terms (ordered longest-first) ---
            {"（录 环视、后座舱）", " (rec surround, rear-cabin)"},
            {"（录 环视）", " (rec surround)"},
            {"环视、后座舱", "surround, rear-cabin"},
            {"原厂小窗", "stock-pip"},
            {"原厂画面在", "stock-ui-active"},
            {"原厂", "stock-360"},
            {"泊车辅助", "park-assist"},
            {"，几何已知", ", geometry known"},
            {"几何已知", "geometry known"},
            {"秒、会话没动", "s, session unchanged"},
            {"会话没动", "session unchanged"},
            {"秒、出画面", "s, first-frame"},
            {"出画面", "first-frame"},
            {"配好 ", "configured "},
            {"摄像头 ", "Camera "},
            {"相机 ", "Camera "},
            {"环视", "surround"},
            {"后座舱", "rear-cabin"},
            {"倒车", "reverse"},
            {"挡位 ", "gear "},
            {"空闲（初始状态）", "available (initial)"},
            {"空闲", "available"},
            {"被占用", "in-use"},
            {"被拿走", "preempted"},
            {"主界面", "MainActivity"},
            {"超级镜子", "Super Mirror"},
            {"亮屏", "screen-on"},
            {"熄屏", "screen-off"},
            {"停车", "parked"},
            {"哨兵", "sentry"},
            {"录像", "record"},
            {"预览", "preview"},
            {"拍照", "photo"},
            {"会话：", "session: "},
            {"会话", "session"},
            {"画布", "canvas"},
            {"管线", "pipeline"},
            {"镜像", "mirrored"},
            {"视图 ", "view "},
            {"上限=", "limit="},
            {"上限 ", "cap "},
            {"余量=", "headroom="},
            {"限制:", "limit:"},
            {"大小 ", "size="},
            {"透明度 ", "alpha="},
            {"时长 ", "duration="},
            {"隐藏", "hidden"},
            {"个录像", "videos"},
            {"一个分段≈", "1-seg≈"},
            {"约 ", "~"},
            {"秒前起", "s ago"},
            {"秒前下达", "s ago"},
            {"秒前挂上", "s ago"},
            {"秒前", "s ago"},
            {"秒再开", "s before reopen "},
            {"秒", "s"},
            {"分 ", "m "},
            {"分钟", "min"},
            {"第 ", "#"},
            {"轮", " round"},
            {"台", " opens"},
            {"次", "x"},
            {"尚未测出", "not measured yet"},
            {"不限制", "unlimited"},
            {"目标 ", "target "},
            {"像素", "px"},
            {"缓冲区", "buffer"},
            {"预览尺寸", "preview size"},
            {"留着", "kept"},
            {"要的", "wanted"},
            {"死的", "dead"},
            {"该开：", "shouldOpen: "},
            {"实际：", "actual: "},
            {"开着 ", "open for "},
            {"在出画面", " streaming"},
            {"被拿着：", "contended: "},
            {"来历：", "history: "},
            {"没有", "none"},
            {"（同一块画布，通道不动）", " (same canvas, channel unchanged)"},
            {"同一块画布，通道不动", "same canvas, channel unchanged"},
            {"（为 ", " (for "},
            {"（关）", " (off)"},
            {"（开）", " (on)"},
            {"是", "yes"},
            {"否", "no"},
            {"要", "wanted"},
            {"，", ", "},
            {"：", ": "},
            {"；", "; "},
            {"（", " ("},
            {"）", ")"},
            {"「", "\""},
            {"」", "\""},
            {"、", ", "}
    };

    private static final java.util.Map<Character, String[][]> PHRASES_BY_FIRST_CHAR = buildIndex();

    private static java.util.Map<Character, String[][]> buildIndex() {
        Arrays.sort(PHRASES, (a, b) -> Integer.compare(b[0].length(), a[0].length()));
        java.util.Map<Character, java.util.List<String[]>> grouped = new java.util.HashMap<>();
        for (String[] pair : PHRASES) {
            if (pair == null || pair.length < 2 || pair[0] == null || pair[0].isEmpty()) {
                continue;
            }
            char first = pair[0].charAt(0);
            java.util.List<String[]> list = grouped.get(first);
            if (list == null) {
                list = new java.util.ArrayList<>();
                grouped.put(first, list);
            }
            list.add(pair);
        }
        java.util.Map<Character, String[][]> out = new java.util.HashMap<>(grouped.size() * 2);
        for (java.util.Map.Entry<Character, java.util.List<String[]>> e : grouped.entrySet()) {
            out.put(e.getKey(), e.getValue().toArray(new String[0][]));
        }
        return out;
    }

    private DiagEnglishTranslator() {
    }

    /** Returns true if the input contains any CJK Unified Ideograph. */
    public static boolean containsCjk(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') {
                return true;
            }
        }
        return false;
    }

    private static boolean needsTranslation(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if ((c >= '\u4e00' && c <= '\u9fff')
                    || (c >= '\u3000' && c <= '\u303f')
                    || (c >= '\uff00' && c <= '\uffef')) {
                return true;
            }
        }
        return false;
    }

    /**
     * Translates Chinese diagnostics/BlackBox text to English while preserving ASCII lines untouched.
     */
    public static String translate(String input) {
        if (input == null || input.isEmpty()) {
            return input == null ? "" : input;
        }
        if (!needsTranslation(input)) {
            return input;
        }
        StringBuilder out = new StringBuilder(input.length() + 256);
        int start = 0;
        int len = input.length();
        while (start < len) {
            int nl = input.indexOf('\n', start);
            int end = nl < 0 ? len : nl;
            String line = input.substring(start, end);
            if (needsTranslation(line)) {
                out.append(translateLine(line));
            } else {
                out.append(line);
            }
            if (nl >= 0) {
                out.append('\n');
                start = nl + 1;
            } else {
                break;
            }
        }
        return out.toString();
    }

    private static String translateLine(String line) {
        int len = line.length();
        StringBuilder sb = new StringBuilder(len + 32);
        int i = 0;
        while (i < len) {
            char c = line.charAt(i);
            String[][] candidates = PHRASES_BY_FIRST_CHAR.get(c);
            String matchedReplacement = null;
            int matchedLen = 0;
            if (candidates != null) {
                for (String[] pair : candidates) {
                    String key = pair[0];
                    int kLen = key.length();
                    if (i + kLen <= len && line.regionMatches(i, key, 0, kLen)) {
                        matchedReplacement = pair[1];
                        matchedLen = kLen;
                        break;
                    }
                }
            }
            if (matchedLen > 0) {
                sb.append(matchedReplacement);
                i += matchedLen;
            } else {
                sb.append(c);
                i++;
            }
        }
        // Clean up minor double-spacing introduced by adjacent fullwidth replacements.
        String s = sb.toString();
        s = s.replace("  (", " (").replace("( ", "(").replace(" )", ")").replace("  ", " ");
        return s;
    }

    /** Recursively translates any Chinese string values inside a JSONObject (e.g. profile names in settings). */
    public static void translateJsonStringsInPlace(JSONObject obj) {
        if (obj == null) return;
        Iterator<String> keys = obj.keys();
        if (keys == null) return;
        while (keys.hasNext()) {
            String key = keys.next();
            Object val = obj.opt(key);
            if (val instanceof String) {
                String str = (String) val;
                if (containsCjk(str)) {
                    try {
                        obj.put(key, translate(str));
                    } catch (Throwable ignored) {
                    }
                }
            } else if (val instanceof JSONObject) {
                translateJsonStringsInPlace((JSONObject) val);
            } else if (val instanceof JSONArray) {
                translateJsonArrayInPlace((JSONArray) val);
            }
        }
    }

    private static void translateJsonArrayInPlace(JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            Object val = arr.opt(i);
            if (val instanceof String) {
                String str = (String) val;
                if (containsCjk(str)) {
                    try {
                        arr.put(i, translate(str));
                    } catch (Throwable ignored) {
                    }
                }
            } else if (val instanceof JSONObject) {
                translateJsonStringsInPlace((JSONObject) val);
            } else if (val instanceof JSONArray) {
                translateJsonArrayInPlace((JSONArray) val);
            }
        }
    }

    /** Utility for tests: counts remaining CJK characters after translation. */
    public static int countCjkChars(String text) {
        if (text == null || text.isEmpty()) return 0;
        Matcher m = CJK_PATTERN.matcher(text);
        int count = 0;
        while (m.find()) count++;
        return count;
    }
}
