package com.example.mzdwidget;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * BLE 扫描自动控车（前台服务，无需配对/连接）。
 *
 * v1.5：选定设备后只扫这一台。
 *   - 用非空 ScanFilter（MAC + 设备名）交给蓝牙控制器做硬件过滤，
 *     回调只剩目标设备，既避开系统对「无过滤器扫描」的息屏挂起，
 *     也不再被密集环境的广播风暴淹没。
 *   - SCAN_MODE_LOW_LATENCY + MATCH_MODE_AGGRESSIVE + MAX_ADVERTISEMENT，
 *     目标的每一次广播都立即上报，配合 2 秒看门狗基本不会漏扫。
 *   - onScanFailed / 静默限流 / 长时间零回调 / 蓝牙重开都能自愈重启，
 *     且重启间隔远大于「30 秒 5 次」配额窗口。
 *
 * 业务逻辑（趋势判定 v1.9.20 起）：
 *   - 去抖趋势判定取代单帧阈值：有信号时每 0.3 秒采一个 RSSI，3 点滑动均值去抖，
 *     再对最近 5 个均值做线性斜率拟合，看信号整体在变强还是变弱（不看单帧）。
 *     接近 = 去抖均值达标且趋势不下降 → 解锁；离开 = 去抖均值低于阈值且趋势明确走低 → 上锁。
 *     断崖式消失（停服、熄屏、蓝牙关闭、设备掉线）没有采样过程，判异常、不锁车。
 *   - v1.9.57 起 WiFi 省电由全局 BtWifiGuard 统一闸门：连 WiFi 直接停掉本服务，
 *     断开 WiFi 再由闸门恢复，本服务内不再有独立 WiFi 判断。
 *   - 10 秒窗口由本服务内部维护：解锁与上锁共用，任意两条 BLE 自动指令之间
 *     至少间隔 10 秒；桌面按钮与一键启动不受此窗口限制。
 *   - 「解锁闩锁」：本次靠近成功解锁后，直到下次离开发出锁车命令之前，
 *     不再下发解锁指令（逻辑在 CarActions/Prefs 中，本服务不改动）。
 *
 * v1.9.24：扫描期间持 PARTIAL_WAKE_LOCK（watchdog 每秒续期、带 1.5s 超时兜底），
 *   对抗熄屏后 Doze 把 BLE 扫描占空比压到极低——否则 0.3s 采样攒不满 3 点，
 *   趋势判定到不了输出，表现为「熄屏靠近/离开都不动作」。停扫/停服/蓝牙关即放锁。
 *   配合 root 下把本包加入 deviceidle 白名单效果最佳（见 README）。
 *
 * 前台通知实时反映目标设备状态：在附近/已离开、RSSI、最近可见时间、
 * 扫描状态、最近一次动作与当前车况；每次广播都回调，故通知更新有节流。
 */
public class BleScanService extends Service {

    public static final String ACTION_START = "com.example.mzdwidget.BLE_SCAN_START";
    public static final String ACTION_STOP = "com.example.mzdwidget.BLE_SCAN_STOP";

    private static final String CHANNEL_ID = "mzd_ble_scan";
    private static final String TAG = "MZDBleDiag";
    private static final int NOTIF_ID = 8801;
    /** v1.9.20：无回调时看门狗每秒检查一次；有信号回调时采样节流到 0.3 秒（见 SAMPLE_MS） */
    private static final long WATCHDOG_MS = 1000L;
    /** 本服务内部窗口：解锁与上锁共用，任意两条 BLE 自动指令之间至少间隔 10 秒 */
    private static final long DEDUP_MS = 10000L;
    /** 通知刷新最小间隔：定向连续扫描每秒可能回调数十次，不能每次都 notify */
    private static final long NOTIF_MIN_MS = 3000L;
    /** 周期性重建扫描：对抗系统把长时间扫描降级为 opportunistic */
    private static final long RESTART_SCAN_MS = 5 * 60 * 1000L;
    /** 连续零回调时的自愈重启（设备真的离开时也会触发，无害且远低于频次配额） */
    private static final long NO_RESULT_RESTART_MS = 60 * 1000L;
    /** 扫描失败后的退避重启，>=10 秒可避开「30 秒内 5 次」注册限制 */
    private static final long FAIL_RETRY_MS = 10000L;
    /** v1.9.68：离开上锁失败（弱网/车况未知）后的重试间隔，与 10 秒指令窗口共用 */
    private static final long LOCK_RETRY_MS = 10000L;
    /** 在场状态持久化文件：进程被 MIUI 杀掉重建后，不把「恢复扫描」当成重新靠近 */
    private static final String PRESENCE_PREFS = "mzd_ble_presence";

    /**
     * v1.9.20：去抖趋势判定。不看单帧 RSSI，改为「自适应采样 + 滑动均值 + 均值斜率」：
     *   - 采样节流 SAMPLE_MS：无信号回调时看门狗 1 秒一检；一旦有目标回调，0.3 秒取一个样本。
     *   - 去抖：AVG_POINTS=3 个样本（约 0.9 秒）滚动求均值作为当前值。v1.9.84 由 10 点改 3 点：
     *     10 点窗口太长，均值变动过小，信号变化被平滑掉；3 点均值响应快、仍能滤掉单帧毛刺。
     *   - 趋势：MEAN_POINTS 个连续均值做线性斜率拟合，看信号整体在变强还是变弱。
     *     接近 = 去抖均值>=【解锁阈值】 且 斜率不下降（上升或持平）→ 解锁；
     *     离开 = 去抖均值<【上锁阈值】 且 斜率明确为负（走低）→ 上锁；
     *     v1.9.22 起解锁/上锁双阈值分离（默认 -70 / -78），中间为滞回区，防临界抖动反复触发。
     *     断崖式消失（停服、熄屏、蓝牙关闭、设备掉线）没有采样过程，一律判异常、绝不锁车。
     */
    private static final long SAMPLE_MS = 300L;          // 有回调时的采样节流：0.3 秒
    private static final int AVG_POINTS = 3;             // 滑动均值窗口：3 点 ≈ 0.9 秒（v1.9.84 由 10 点改 3 点）
    private static final int MEAN_POINTS = 5;            // 均值序列长度：用于斜率拟合
    private static final float SLOPE_EPS = 0.5f;         // 解锁侧斜率死区(dB/均值点)：斜率>=-0.5 视作不下降
    /** v1.9.21：上锁侧斜率门槛放宽到 -0.2——信号缓慢走低也能确认离开，堵住"稳定弱信号漏锁"。
     *  解锁侧仍用 SLOPE_EPS=0.5（趋势必须不下降），两侧不对称是有意的：锁车宁可早一点。 */
    private static final float LOCK_SLOPE_EPS = 0.2f;
    private static final int TREND_NONE = 0;
    private static final int TREND_STRONG = 1;
    private static final int TREND_WEAK = 2;

    /** v1.9.87/88：达标判定（第二种 BLE 判定方式），跨阈值后采样 N 个信号求均值，N 可调（默认 10） */
    private static final int GATE_DIR_NONE = 0;
    private static final int GATE_DIR_UP = 1;   // 低于解锁阈值 → 达到/高于解锁阈值，采 10 点确认靠近
    private static final int GATE_DIR_DOWN = 2; // 高于/等于上锁阈值 → 低于上锁阈值，采 10 点确认离开

    private final Handler main = new Handler(Looper.getMainLooper());
    /** 最近一条 BLE 自动指令（解锁或上锁，不区分）的发出时间 */
    private final AtomicLong lastBleAction = new AtomicLong(0);
    /** v1.9.21：STOP/销毁后置位，阻止在途动作线程继续发指令、并抑制销毁后的通知刷新 */
    private volatile boolean stopped = false;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private NotificationManager nm;
    private volatile boolean scanning = false;
    private volatile boolean present = false;   // 当前是否在附近（扫到过目标）
    private volatile long lastSeen = 0L;
    private volatile long lastResultAt = 0L;    // 最近一次扫描回调（用于自愈判定）
    private volatile long scanStartedAt = 0L;
    private volatile long restartAt = 0L;       // 失败退避：早于此时间不重启
    private volatile long lastNotifAt = 0L;
    private volatile String activeFilterKey = "";

    /** 屏幕状态：仅用于通知栏显示（v1.9.20 起离开判定由去抖趋势驱动，不再按屏幕状态冻结） */
    private volatile boolean screenOn = true;
    /** v1.9.68：离开上锁失败后待重试标记与下次重试时刻（设备已远离、不会有扫描回调，靠看门狗重试） */
    private volatile boolean lockRetryPending = false;
    private volatile long lockRetryAt = 0L;
    /** 蓝牙关→开等同于一次「重新发现」，同样需要宽限期，否则旧 lastSeen 会立刻误判离开 */
    private volatile boolean lastBtOn = true;
    /**
     * v1.9.80：WiFi 节电暂停态。连 WiFi 时不再销毁服务（停服后后台拿不到前台服务启动豁免，
     * 断开 WiFi 时通知回不来、扫描不恢复，只能等用户打开主界面），改为前台服务常驻 + 暂停扫描：
     * 不扫描、不判趋势、不补发上锁；看门狗每秒复核闸门，断开 WiFi 自动恢复扫描。
     */
    private volatile boolean wifiPaused = false;
    private SharedPreferences presencePrefs;

    /**
     * v1.9.85：熄屏首信号亮屏保活。熄屏时系统会压低 BLE 扫描占空比，导致采样稀疏、去抖趋势
     * 攒不满；从「无信号」到扫到第一个目标信号时点亮屏幕并保持 N 秒（1~30 可调），
     * 期间系统恢复全速扫描持续采样。保持期满后屏幕可熄灭，下次再出现「无信号→首信号」会再次唤醒。
     */
    private volatile long lastTargetHitAt = 0L;   // 最近一次目标设备有效回调（elapsedRealtime）
    /** 距上次目标回调达到该时长视为「无信号」，下一次回调即触发亮屏（v1.9.86 起可调，默认 3 秒） */
    private PowerManager.WakeLock screenWakeLock;
    private volatile long screenWakeUntil = 0L;

    // v1.9.80：WiFi 判断仍唯一收归全局 BtWifiGuard，本服务只执行其结论（暂停/恢复），不自行监听网络。

    /**
     * v1.9.24：部分唤醒锁——熄屏时阻止 CPU suspend 把 BLE 扫描压到极低占空比。
     * 只在「正在扫描且未停止/蓝牙开」时持有，带超时兜底：watchdog 每秒续期，
     * 任何路径漏释放最多耗电 WAKELOCK_HOLD_MS，不会永久唤醒。
     */
    private PowerManager.WakeLock scanWakeLock;
    private static final long WAKELOCK_HOLD_MS = 1500L; // > watchdog 1s 周期，留半秒抖动余量
    private volatile boolean wakeLockHeld = false;

    /** v1.9.20：0.3 秒采样窗口 + 去抖均值序列，全部在 trendLock 内访问。 */
    private final Object trendLock = new Object();
    private final ArrayDeque<RssiSample> rssiSamples = new ArrayDeque<>(); // 原始样本(最多 AVG_POINTS)
    private final ArrayDeque<Float> meanHistory = new ArrayDeque<>();       // 去抖均值序列(最多 MEAN_POINTS)
    private long lastSampleAt = 0L;
    /** 断崖式消失只记一次日志，避免车长期不在旁边时每 60 秒刷屏 */
    private volatile boolean cliffNoted = false;
    /** 通知栏展示当前去抖后的均值与趋势斜率，便于排查 */
    private volatile float lastSmoothRssi = Float.NaN;
    private volatile float lastSlope = Float.NaN;

    /** v1.9.87：达标判定窗口状态，全部在 trendLock 内访问 */
    private final ArrayDeque<Integer> gateSamples = new ArrayDeque<>();
    private int gateWindowDir = GATE_DIR_NONE;
    private boolean lastBelowUnlock = false; // 上一采样是否低于解锁阈值
    private boolean lastAboveLock = false;   // 上一采样是否高于/等于上锁阈值
    private volatile int gateWindowProgress = 0;
    private int lastJudgeMode = -1;

    private static final class RssiSample {
        final long at;
        final int rssi;
        RssiSample(long at, int rssi) { this.at = at; this.rssi = rssi; }
    }

    // ===== 通知栏状态（全部在主线程更新） =====
    private volatile int lastRssi = 0;
    private volatile boolean hasRssi = false;
    private volatile String scanNote = "准备扫描";
    private volatile String filterNote = "";
    private volatile String lastActionText = "尚未触发";
    private volatile long lastActionAt = 0L;

    // ===== 诊断计数（内存实时值，通知栏显示；关键节点落盘到 Prefs） =====
    // 用 AtomicLong：扫描回调/onScanFailed/看门狗/动作结果分属不同线程，
    // volatile long++ 非原子会丢失计数（v1.9.4 修复）。
    private final AtomicLong diagCb = new AtomicLong();     // 扫描回调总次数
    private final AtomicLong diagHit = new AtomicLong();    // 命中目标设备次数（触发动作判定的有效回调）
    private final AtomicLong diagWeak = new AtomicLong();   // 命中目标但 RSSI 未达阈值（信号太弱，不算靠近）
    private final AtomicLong diagUnlock = new AtomicLong(); // 已发出的解锁动作次数
    private final AtomicLong diagLock = new AtomicLong();   // 已发出的上锁动作次数
    private final AtomicLong diagFail = new AtomicLong();   // 动作失败次数
    private volatile String diagLastEvent = "服务启动";
    private volatile long diagLastPersist = 0L; // 上次落盘时间，避免高频写盘

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null) return;
            long now = SystemClock.elapsedRealtime();
            lastResultAt = now;
            diagCb.incrementAndGet();
            BluetoothDevice dev = result.getDevice();
            if (dev == null || !isTarget(result)) return;
            diagHit.incrementAndGet();
            int rssi = result.getRssi();
            // 127 是 Android 的无效 RSSI 哨兵值：既不参与判定，也不能当真实信号显示
            // （否则通知栏会把「没信号」显示成「信号强」）。
            boolean valid = rssi != 127;
            if (valid) { lastRssi = rssi; hasRssi = true; }
            int threshold = Prefs.btRssiThreshold(getApplicationContext());
            boolean strongEnough = valid && rssi >= threshold;
            if (strongEnough) lastSeen = now;   // 仅用于通知栏「多久前可见」
            else diagWeak.incrementAndGet();

            // v1.9.20：单帧 RSSI 不再直接触发动作，必须经 0.3 秒采样→3 点均值→均值斜率去抖。
            // v1.9.80：WiFi 暂停由全局闸门暂停实现（停扫、回调被 wifiPaused 拦截）；断崖式消失不产生弱信号趋势，故不会上锁。
            if (valid && !stopped && !wifiPaused) {
                // v1.9.85：熄屏下从「无信号」到扫到第一个目标信号 → 亮屏并保持 N 秒，恢复全速扫描
                long prevHit = lastTargetHitAt;
                lastTargetHitAt = now;
                if (!isInteractiveNow()
                        && (prevHit == 0L || now - prevHit >= Prefs.bleWakeScreenGapSec(getApplicationContext()) * 1000L)) {
                    wakeScreenForScan(now, prevHit == 0L ? -1L : now - prevHit);
                }
                int judgeMode = Prefs.bleJudgeMode(getApplicationContext());
                int trend = onRssiSample(now, rssi);
                if (trend == TREND_STRONG && !present && tryClaimActionWindow(now)) {
                    lockRetryPending = false; // v1.9.68：设备又回来了，取消待重试的上锁
                    lockRetryAt = 0L;
                    setPresent(true);
                    diagUnlock.incrementAndGet();
                    diagLastEvent = judgeMode == 1
                            ? "达标判定：" + Prefs.bleGateCount(getApplicationContext())
                              + " 点均值(" + Math.round(lastSmoothRssi) + ">" + threshold + ")→解锁"
                            : "去抖均值达标(" + Math.round(lastSmoothRssi) + "≥" + threshold + ")→解锁";
                    Log.i(TAG, judgeMode == 1
                            ? "达标判定确认靠近：" + Prefs.bleGateCount(getApplicationContext())
                              + " 点均值=" + Math.round(lastSmoothRssi) + " dBm > 解锁阈值 "
                              + threshold + " dBm，触发解锁；回调累计=" + diagCb.get()
                            : "去抖趋势确认靠近：均值=" + Math.round(lastSmoothRssi) + " dBm ≥ 阈值 " + threshold
                              + " dBm，斜率=" + String.format("%.2f", lastSlope) + " dB/点，触发解锁；回调累计="
                              + diagCb.get() + "，弱信号次数=" + diagWeak.get());
                    persistDiag(); // 解锁指令发出是关键时刻，立即落盘
                    new Thread(() -> {
                        // v1.9.21：STOP 后不再发指令（在途线程可能恰在 refreshAndWait 网络等待中）
                        // v1.9.80：WiFi 节电暂停同样不再发指令/改状态（与旧版停服口径一致；指令层另有闸门复核）
                        if (stopped || wifiPaused) return;
                        CarActions.onBlePresent(getApplicationContext(),
                            (ok, msg) -> {
                                // v1.9.58：车况网络等待期间可能已停服/切方案，回调不得再改状态
                                if (stopped || wifiPaused) return;
                                // ok=false = 动作失败或车况不可用待重试：复位 present，让后续扫描重试。
                                // onBlePresent 的确定性跳过（已解锁/发动机启动）仍返回 ok=true，不误复位。
                                if (!ok) { setPresent(false); clearTrend(); }
                                onActionResult(ok, msg);
                            });
                    }, "mzd-ble-present").start();
                } else if (trend == TREND_WEAK && present && tryClaimActionWindow(now)) {
                    setPresent(false);
                    clearTrend();
                    lockRetryPending = false;
                    lockRetryAt = 0L;
                    diagLock.incrementAndGet();
                    int lockThreshold = Prefs.btLockRssiThreshold(getApplicationContext());
                    diagLastEvent = judgeMode == 1
                            ? "达标判定：" + Prefs.bleGateCount(getApplicationContext())
                              + " 点均值(" + Math.round(lastSmoothRssi) + "<上锁" + lockThreshold + ")→上锁"
                            : "去抖均值走低(" + Math.round(lastSmoothRssi) + "<上锁" + lockThreshold + ")→上锁";
                    Log.i(TAG, judgeMode == 1
                            ? "达标判定确认离开：" + Prefs.bleGateCount(getApplicationContext())
                              + " 点均值=" + Math.round(lastSmoothRssi) + " dBm < 上锁阈值 "
                              + lockThreshold + " dBm，触发上锁；回调累计=" + diagCb.get()
                            : "去抖趋势确认离开：均值=" + Math.round(lastSmoothRssi) + " dBm < 上锁阈值 " + lockThreshold
                              + " dBm（解锁阈值 " + threshold + "），斜率=" + String.format("%.2f", lastSlope)
                              + " dB/点，触发上锁；回调累计=" + diagCb.get());
                    persistDiag();
                    new Thread(() -> {
                        if (stopped || wifiPaused) return; // v1.9.21：STOP 后不再发锁车指令
                        CarActions.onBleAbsent(getApplicationContext(),
                            (ok, msg) -> {
                                if (stopped || wifiPaused) return;
                                // v1.9.68：上锁失败（弱网/车况未知/未确认熄火）时设备已远离、
                                // 不再有扫描回调，原实现此后再无重试。这里登记待重试，由看门狗
                                // 按 LOCK_RETRY_MS 再次走同一 onBleAbsent（仍受发动机闸与 10 秒窗口约束）。
                                if (ok) {
                                    lockRetryPending = false;
                                    lockRetryAt = 0L;
                                } else {
                                    lockRetryPending = true;
                                    lockRetryAt = SystemClock.elapsedRealtime() + LOCK_RETRY_MS;
                                }
                                onActionResult(ok, msg);
                            });
                    }, "mzd-ble-absent").start();
                }
            }
            // 定向连续扫描下每个广播包都会回调，先按节流判断再投递，避免主线程堆积消息
            if (now - lastNotifAt >= NOTIF_MIN_MS) postNotify(false);
        }

        @Override
        public void onScanFailed(int errorCode) {
            // startScan() 返回成功但注册失败是异步的；必须把 scanning 置 false，
            // 否则看门狗永远认为「扫描中」，服务会静默失效。
            scanning = false;
            scanNote = "扫描失败 code=" + errorCode + "，等待重试";
            restartAt = SystemClock.elapsedRealtime() + FAIL_RETRY_MS;
            diagFail.incrementAndGet();
            diagLastEvent = "扫描失败 code=" + errorCode;
            Log.w(TAG, diagLastEvent + "，10 秒后重试");
            persistDiag();
            CarActions.logMsg("BLE 扫描失败（code=" + errorCode + "），将自动重试");
            postNotify(true);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        adapter = BluetoothAdapter.getDefaultAdapter();
        presencePrefs = getSharedPreferences(PRESENCE_PREFS, MODE_PRIVATE);
        // 进程重建时恢复「上次是否靠近」，lastSeen 未知则按当前时间算，
        // 避免刚恢复就被判为离开，或亮屏后扫到目标误当成重新靠近。
        present = presencePrefs.getBoolean("present", false);
        lastSeen = present ? SystemClock.elapsedRealtime() : 0L;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            screenOn = pm == null || pm.isInteractive();
            // v1.9.24：初始化保活锁。非引用计数 + 超时：watchdog 每秒 acquire 续期，
            // 进程被冻结(连 watchdog 都不跑)时 1.5 秒后自动释放，绝不永久唤醒。
            if (pm != null) {
                scanWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":scan");
                scanWakeLock.setReferenceCounted(false);
                // v1.9.85：熄屏首信号亮屏锁（ACQUIRE_CAUSES_WAKEUP 点亮屏幕，SCREEN_BRIGHT 保持常亮到超时）
                screenWakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, TAG + ":screen");
                screenWakeLock.setReferenceCounted(false);
            }
        } catch (Exception e) { screenOn = true; scanWakeLock = null; }
        IntentFilter sf = new IntentFilter();
        sf.addAction(Intent.ACTION_SCREEN_ON);
        sf.addAction(Intent.ACTION_SCREEN_OFF);
        try { registerReceiver(screenReceiver, sf); } catch (Exception ignored) { }
    }

    /** v1.9.85：当前屏幕是否点亮（直接问系统，不依赖广播缓存） */
    private boolean isInteractiveNow() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Exception e) {
            return screenOn;
        }
    }

    /**
     * v1.9.85：熄屏首信号亮屏保活。点亮屏幕并保持 Prefs.bleWakeScreenSec 秒（1~30，默认 10）。
     * 非引用计数锁：保持期内再次触发只是续期，不会叠加。开关关闭时不动作。
     */
    private void wakeScreenForScan(long now, long gapMs) {
        if (!Prefs.bleWakeScreenEnabled(this)) return;
        if (screenWakeLock == null) return;
        int sec = Prefs.bleWakeScreenSec(this);
        try {
            screenWakeLock.acquire(sec * 1000L);
            screenWakeUntil = now + sec * 1000L;
            diagLastEvent = "熄屏首信号→亮屏并保持 " + sec + " 秒";
            CtrlLog.i(TAG, "【亮屏保活】熄屏从无信号到扫到首个信号"
                    + (gapMs >= 0 ? "（距上次 " + gapMs + "ms）" : "") + "，亮屏并保持 " + sec + " 秒以恢复全速扫描");
        } catch (Exception e) {
            Log.w(TAG, "【亮屏保活】亮屏失败：" + e.getMessage());
        }
    }

    /** v1.9.85：释放亮屏锁（停服/暂停/销毁时） */
    private void releaseScreenWake() {
        if (screenWakeLock != null) {
            try {
                if (screenWakeLock.isHeld()) screenWakeLock.release();
            } catch (Exception ignored) { }
        }
        screenWakeUntil = 0L;
    }

    /** 清空趋势样本：切设备、蓝牙开、亮屏、服务停止时都要重新建立过程。 */
    private void clearTrend() {
        synchronized (trendLock) {
            rssiSamples.clear();
            meanHistory.clear();
            lastSampleAt = 0L;
            lastSmoothRssi = Float.NaN;
            lastSlope = Float.NaN;
            clearGateLocked();
        }
    }

    /** 清空达标判定窗口（trendLock 内调用） */
    private void clearGateLocked() {
        gateSamples.clear();
        gateWindowDir = GATE_DIR_NONE;
        lastBelowUnlock = false;
        lastAboveLock = false;
        gateWindowProgress = 0;
    }

    /**
     * v1.9.87：两种 BLE 判定方式统一入口，返回 TREND_STRONG / TREND_WEAK / TREND_NONE。
     * 0=趋势判定（v1.9.20 起的 3 点均值 + 5 点斜率去抖）；
     * 1=达标判定（跨阈值后连续采 N 个信号，N 点均值越过阈值才确认，N 可调默认 10）。
     * 判定方式切换时清空旧窗口，避免两套状态互相污染。
     */
    private int onRssiSample(long now, int rssi) {
        int judgeMode = Prefs.bleJudgeMode(getApplicationContext());
        synchronized (trendLock) {
            if (lastSampleAt != 0L && now - lastSampleAt < SAMPLE_MS) return TREND_NONE;
            lastSampleAt = now;
            cliffNoted = false; // 又有采样过程了，之前的断崖异常标记作废
            if (judgeMode != lastJudgeMode) {
                lastJudgeMode = judgeMode;
                clearGateLocked();
                rssiSamples.clear();
                meanHistory.clear();
                lastSmoothRssi = Float.NaN;
                lastSlope = Float.NaN;
            }
            if (judgeMode == 1) return onGateSample(rssi);
            rssiSamples.addLast(new RssiSample(now, rssi));
            while (rssiSamples.size() > AVG_POINTS) rssiSamples.removeFirst();

            // 未攒满 3 点窗口：样本不足，不下任何结论
            if (rssiSamples.size() < AVG_POINTS) return TREND_NONE;

            double sum = 0;
            for (RssiSample s : rssiSamples) sum += s.rssi;
            float mean = (float) (sum / rssiSamples.size());
            meanHistory.addLast(mean);
            while (meanHistory.size() > MEAN_POINTS) meanHistory.removeFirst();
            lastSmoothRssi = mean;

            // 至少 3 个均值点才能看出方向（每点间隔约 0.3 秒）
            if (meanHistory.size() < 3) { lastSlope = Float.NaN; return TREND_NONE; }
            float slope = trendSlope(meanHistory);
            lastSlope = slope;

            // v1.9.22：双阈值滞回——解锁用 unlockThreshold，上锁用更低(默认低 8dB)的 lockThreshold。
            // 两个阈值之间的滞回区既不解也不锁，防临界点抖动来回触发。
            int unlockThreshold = Prefs.btRssiThreshold(getApplicationContext());
            int lockThreshold = Prefs.btLockRssiThreshold(getApplicationContext());
            // 接近：去抖均值达到解锁阈值，且趋势不下降（上升或持平）。
            if (mean >= unlockThreshold && slope >= -SLOPE_EPS) return TREND_STRONG;
            // 离开：去抖均值跌破【上锁阈值】，且趋势走低。门槛放宽到 -0.2（LOCK_SLOPE_EPS），
            // 让缓慢减弱也能确认离开；断崖式消失（无采样过程）仍走不到这里，不会误锁。
            if (mean < lockThreshold && slope <= -LOCK_SLOPE_EPS) return TREND_WEAK;
            return TREND_NONE;
        }
    }

    /**
     * v1.9.87：达标判定（需持有 trendLock）。每 0.3 秒一个原始采样：
     *   靠近：先看到一次低于【解锁阈值】，随后信号达到/高于解锁阈值（跨越）→ 开始采 10 个信号，
     *         10 点滚动均值 > 解锁阈值即确认靠近；期间任一采样跌回低于解锁阈值则窗口作废，须重新跨越。
     *   离开：先看到一次高于/等于【上锁阈值】，随后信号低于上锁阈值（跨越）→ 开始采 10 个信号，
     *         10 点滚动均值 < 上锁阈值即确认离开；期间任一采样回到高于/等于上锁阈值则窗口作废。
     * 静默断崖式消失没有采样过程，同样不会触发上锁。
     */
    private int onGateSample(int rssi) {
        int unlockT = Prefs.btRssiThreshold(getApplicationContext());
        int lockT = Prefs.btLockRssiThreshold(getApplicationContext());
        boolean belowUnlock = rssi < unlockT;
        boolean aboveLock = rssi >= lockT;

        if (gateWindowDir == GATE_DIR_NONE) {
            // 必须先记录到反侧，再出现跨越，才开始 10 点窗口
            if (!belowUnlock && lastBelowUnlock) {
                gateWindowDir = GATE_DIR_UP;
                gateSamples.clear();
            } else if (!aboveLock && lastAboveLock) {
                gateWindowDir = GATE_DIR_DOWN;
                gateSamples.clear();
            }
        }
        lastBelowUnlock = belowUnlock;
        lastAboveLock = aboveLock;

        if (gateWindowDir == GATE_DIR_NONE) {
            lastSmoothRssi = Float.NaN;
            lastSlope = Float.NaN;
            gateWindowProgress = 0;
            return TREND_NONE;
        }
        // 窗口内跌回反侧：作废，回到「等待跨越」状态
        if ((gateWindowDir == GATE_DIR_UP && belowUnlock)
                || (gateWindowDir == GATE_DIR_DOWN && aboveLock)) {
            clearGateLocked();
            lastSmoothRssi = Float.NaN;
            lastSlope = Float.NaN;
            return TREND_NONE;
        }
        int need = Prefs.bleGateCount(getApplicationContext());
        gateSamples.addLast(rssi);
        while (gateSamples.size() > need) gateSamples.removeFirst();
        gateWindowProgress = gateSamples.size();
        double sum = 0;
        for (int v : gateSamples) sum += v;
        float mean = (float) (sum / gateSamples.size());
        lastSmoothRssi = mean;
        lastSlope = Float.NaN;

        if (gateSamples.size() < need) return TREND_NONE;
        int result = TREND_NONE;
        if (gateWindowDir == GATE_DIR_UP && mean > unlockT) result = TREND_STRONG;
        else if (gateWindowDir == GATE_DIR_DOWN && mean < lockT) result = TREND_WEAK;
        if (result != TREND_NONE) clearGateLocked();
        return result;
    }

    /** 最小二乘线性拟合斜率：对均值序列 y=mean[i]、x=i，返回 dB/采样点。<0=信号走弱。 */
    private static float trendSlope(ArrayDeque<Float> ys) {
        int n = ys.size();
        if (n < 2) return 0f;
        double sx = 0, sy = 0, sxy = 0, sxx = 0;
        int i = 0;
        for (float y : ys) {
            sx += i;
            sy += y;
            sxy += i * y;
            sxx += (double) i * i;
            i++;
        }
        double denom = n * sxx - sx * sx;
        if (denom <= 0) return 0f;
        return (float) ((n * sxy - sx * sy) / denom);
    }

    /** 亮/熄屏广播：熄屏后通话、传感器等会让系统把 BLE 扫描降到极低占空比 */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent == null ? null : intent.getAction();
            long now = SystemClock.elapsedRealtime();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                screenOn = false;
            } else if (Intent.ACTION_SCREEN_ON.equals(a)) {
                screenOn = true;
                // 亮屏时把扫描自愈计时重置，给重新发现留足窗口
                lastResultAt = now;
                // v1.9.19：熄屏期间采样不连续，亮屏后重新累积趋势，避免跨态误判。
                clearTrend();
            }
            postNotify(true);
        }
    };

    /** 写盘只在状态翻转时发生，不在每次广播回调时写 */
    private void setPresent(boolean value) {
        present = value;
        if (presencePrefs != null) {
            try { presencePrefs.edit().putBoolean("present", value).apply(); }
            catch (Exception ignored) { }
        }
    }

    /**
     * 原子抢占 10 秒指令窗口：解锁（扫描回调线程）与上锁（看门狗主线程）并发时，
     * 用 CAS 保证只有一个能占窗，杜绝 check-then-set 竞态导致两条指令间隔不足 10 秒。
     * 抢到返回 true 并把窗口起点推进到 now；窗口未过返回 false。
     */
    private boolean tryClaimActionWindow(long now) {
        while (true) {
            long cur = lastBleAction.get();
            if (now - cur < DEDUP_MS) return false;
            if (lastBleAction.compareAndSet(cur, now)) return true;
            // 被其它线程抢先更新，重试一次判断
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            setPresent(false);
            stopSelfByPolicy();
            return START_NOT_STICKY;
        }
        stopped = false; // 服务被复用重新启动时撤销停止标志
        startAsForeground();

        if (!Prefs.btEnabled(this) || !hasPermission() || !Prefs.isLoggedIn(this)) {
            CarActions.logMsg("BLE 自动控车未开启、未登录或缺少蓝牙权限");
            stopSelfByPolicy();
            return START_NOT_STICKY;
        }
        if (!isBtOn()) {
            CarActions.logMsg("请先打开手机蓝牙，BLE 自动控车才能工作");
            scanNote = "蓝牙未开启";
        }
        // 设备被重新选择后服务可能被复用：MAC/名称变了才重置在场状态。
        // 进程被杀重建、蓝牙关→开、服务重启都不能重置 present，
        // 否则亮屏后第一次扫到目标会被误判成「重新靠近」而重复解锁。
        // v1.9.80：连 WiFi 且节电生效时不再自停销毁（停服后后台 startForegroundService 被系统拦，
        // 断开 WiFi 也拉不起来），改为暂停扫描、保留前台服务与通知，由看门狗在断开后自动恢复。
        if (!BtWifiGuard.bluetoothAllowed(this)) {
            enterWifiPause();
            watchdogSet();
            return START_STICKY;
        }
        exitWifiPause(); // 若刚从暂停态恢复，清标志并重置趋势起点
        String key = filterKey();
        if (scanning && !key.equals(activeFilterKey)) {
            restartScan(true);
        } else {
            startScanInternal(false);
        }
        watchdogSet();
        return START_STICKY; // 被系统回收后自动重建，并重新读取开关/权限
    }

    /** 看门狗入口：无论 scanning 为何都要持续跑，才能处理蓝牙关闭/失败恢复 */
    private void watchdogSet() {
        main.removeCallbacks(watchdogLoop);
        main.postDelayed(watchdogLoop, WATCHDOG_MS);
    }

    /**
     * v1.9.80：连 WiFi 进入节电暂停。与旧版「停服」语义等价的部分照搬：停扫、放唤醒锁、清趋势、
     * 清离开上锁待重试、清在场标记（旧 ACTION_STOP 同样 setPresent(false)）；区别是前台服务与
     * 通知不撤、看门狗不停，每秒复核闸门，断开 WiFi 自动恢复扫描。
     */
    private void enterWifiPause() {
        if (wifiPaused) return;
        wifiPaused = true;
        stopScanInternal();
        clearTrend();
        lockRetryPending = false;
        lockRetryAt = 0L;
        releaseWakeLock();
        releaseScreenWake();
        setPresent(false);
        scanNote = "WiFi 节电暂停中，断开 WiFi 自动恢复";
        Log.i(TAG, "【WiFi 节电】已连 WiFi，BLE 暂停扫描（前台服务与通知保留）");
        postNotify(true);
    }

    /** v1.9.80：断开 WiFi 退出暂停；状态等同旧版停服后重启，由看门狗/onStartCommand 恢复扫描 */
    private void exitWifiPause() {
        if (!wifiPaused) return;
        wifiPaused = false;
        clearTrend();
        long now = SystemClock.elapsedRealtime();
        lastResultAt = now;
        lastBtOn = isBtOn();
        scanNote = "已断开 WiFi，恢复 BLE 扫描";
        Log.i(TAG, "【WiFi 节电】已断开 WiFi，恢复 BLE 扫描");
        postNotify(true);
    }

    /**
     * v1.9.75：统一自停收尾——置停止标志、停扫、清趋势与上锁重试、清回调、落盘诊断、撤通知。
     * STOP 命令与方案/登录自检路径全部走这里，避免漏清某项状态（原实现只有 STOP 完整）。
     */
    private void stopSelfByPolicy() {
        stopped = true;
        wifiPaused = false;
        stopScanInternal();
        clearTrend();
        lockRetryPending = false;
        lockRetryAt = 0L;
        releaseWakeLock();
        releaseScreenWake();
        main.removeCallbacks(watchdogLoop);
        main.removeCallbacksAndMessages(null);
        if (diagCb.get() > 0) persistDiag();
        try { stopForeground(true); } catch (Exception ignored) { }
        stopSelf();
    }

    private final Runnable watchdogLoop = new Runnable() {
        @Override
        public void run() {
            // v1.9.5：整个循环体包 try/finally，保证末尾的 postDelayed 必定执行。
            // 任何未捕获异常（权限被撤销、ROM 定制 API 抛异常等）都不能杀死唯一驱动循环，
            // 否则判离开/上锁、扫描自愈、诊断落盘、通知刷新全部静默停摆且不自愈。
            try {
                watchdogTick();
            } catch (Throwable t) {
                Log.w(TAG, "看门狗本轮异常（已跳过，循环继续）：" + t);
            } finally {
                // v1.9.57：闸门/STOP 导致自停后不再自调度，杜绝停服后继续扫的机会
                if (!stopped) main.postDelayed(this, WATCHDOG_MS);
            }
        }
    };

    /** 看门狗单轮逻辑（从原 run() 抽出，便于 try/finally 包裹自调度） */
    private void watchdogTick() {
        long now = SystemClock.elapsedRealtime();
        boolean btOn = isBtOn();
        if (btOn != lastBtOn) {
            lastBtOn = btOn;
            if (btOn) {
                lastResultAt = now;
                // v1.9.19：蓝牙关→开期间没有连续采样，重新建立趋势。
                clearTrend();
            }
        }

        // v1.9.58：全局 WiFi 节电闸门 + 登录状态复核（网络回调丢失时的兜底）。
        // v1.9.68：补上方案复核（autoMode 已切到 GATT/关闭时自停；原实现只查 WiFi/登录，
        // 一旦 ACTION_STOP 丢失，BLE 服务会一直扫下去）。
        // v1.9.80：真正退出（登出/方案关闭）才停服；WiFi 节电改为暂停常驻——旧实现在这里停服，
        // 停服后进程随时被回收、后台也拿不到前台服务启动豁免，断开 WiFi 时无人能拉起服务，
        // 表现为通知消失且不再恢复，必须重开主界面才触发 apply()。
        if (!Prefs.isLoggedIn(this) || !Prefs.btEnabled(this)) {
            stopSelfByPolicy();
            return;
        }
        if (!BtWifiGuard.bluetoothAllowed(this)) {
            if (!wifiPaused) enterWifiPause();
            releaseWakeLock(); // 暂停期间不持锁，不扫描不耗电
            return;            // 通知由 postNotify/退出暂停时刷新，本拍不再判趋势/不补发上锁
        }
        if (wifiPaused) exitWifiPause();

        if (!btOn) {
            if (scanning) {
                stopScanInternal();
                scanNote = "蓝牙已关闭，等待开启";
            }
        } else if (!scanning) {
            if (now >= restartAt && hasPermission()) {
                stopScanInternal();   // 清掉可能残留的旧注册
                // v1.9.12：自愈重启（扫描失败/蓝牙关→开）绝不重置 present。
                // 只有设备被重新选择（onStartCommand 的 filterKey 变化）才需要 resetState=true。
                startScanInternal(false);
            }
        } else {
            if (now - scanStartedAt >= RESTART_SCAN_MS
                    || now - lastResultAt >= NO_RESULT_RESTART_MS) {
                if (present && now - lastResultAt >= NO_RESULT_RESTART_MS && !cliffNoted) {
                    cliffNoted = true;
                    CtrlLog.i(TAG, "【异常】信号断崖式消失（无回调），判异常不锁车，仅重启扫描复核");
                }
                restartScan(false);
            }
        }
        // v1.9.68：离开上锁失败后的重试。设备已远离、不再有扫描回调，靠看门狗定时补发；
        // 仍走同一个 onBleAbsent（实时查车况、发动机运行/未知不锁、10 秒窗口约束），
        // 直到成功或设备回来（TREND_STRONG 触发靠近时清掉标记）。
        if (!present && lockRetryPending && !stopped && btOn && scanning
                && now >= lockRetryAt && tryClaimActionWindow(now)) {
            lockRetryAt = now + LOCK_RETRY_MS;
            CtrlLog.i(TAG, "【上锁重试】上次上锁未成功，重新判定离开上锁");
            new Thread(() -> {
                if (stopped) return;
                CarActions.onBleAbsent(getApplicationContext(), (ok, msg) -> {
                    if (stopped) return;
                    if (ok) {
                        lockRetryPending = false;
                        lockRetryAt = 0L;
                    } else {
                        lockRetryAt = SystemClock.elapsedRealtime() + LOCK_RETRY_MS;
                    }
                    onActionResult(ok, msg);
                });
            }, "mzd-ble-absent-retry").start();
        }
        // v1.9.24：只有真正在扫描时才续保活锁。上面节电闸门/蓝牙关/非扫描分支
        // 要么已 return、要么 stopScanInternal 已放锁，这里 acquire 不会在这些状态下误持。
        // 熄屏时靠这每秒续期维持 BLE 占空比，让采样攒得满、趋势判得出靠近/离开。
        if (!stopped && scanning && btOn) acquireWakeLock();
        else releaseWakeLock();

        // v1.9.20：离开判定改由扫描回调的「3 点均值 + 斜率」去抖趋势驱动。
        // 断崖式消失（停扫/熄屏/掉线）没有采样过程，一律视为异常，绝不因静默自动上锁。
        if (diagCb.get() > 0) persistDiag();
        postNotify(false);
    }

    private void startAsForeground() {
        Notification n = buildNotification(SystemClock.elapsedRealtime());
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // 某些定制 ROM 对前台服务类型校验严格，退回普通前台通知
            try { startForeground(NOTIF_ID, n); } catch (Exception ignored) { }
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        if (nm == null) nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "BLE 自动控车", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("只扫描已选设备，通知栏显示实时连接状态");
        nm.createNotificationChannel(ch);
    }

    /** 定向过滤：优先 MAC，设备名兜底（应对随机 MAC / 广播带名称的设备） */
    private List<ScanFilter> buildFilters() {
        List<ScanFilter> fs = new ArrayList<>();
        String mac = Prefs.btMac(getApplicationContext());
        String name = Prefs.btName(getApplicationContext());
        boolean byMac = mac != null && BluetoothAdapter.checkBluetoothAddress(mac);
        boolean byName = name != null && !name.isEmpty() && !"未知设备".equals(name);
        if (byMac) {
            try { fs.add(new ScanFilter.Builder().setDeviceAddress(mac).build()); }
            catch (Exception ignored) { }
        }
        if (byName) {
            try { fs.add(new ScanFilter.Builder().setDeviceName(name).build()); }
            catch (Exception ignored) { }
        }
        // 极端情况下（没选设备或名称无效）用一个「无约束但非空」的 filter：
        // 非空 filter 可避免系统把扫描判定为「无过滤器扫描」而息屏挂起。
        if (fs.isEmpty()) fs.add(new ScanFilter.Builder().build());
        return fs;
    }

    private String filterKey() {
        return Prefs.btMac(getApplicationContext()) + "|" + Prefs.btName(getApplicationContext());
    }

    private String describeFilters() {
        String mac = Prefs.btMac(getApplicationContext());
        String name = Prefs.btName(getApplicationContext());
        boolean byMac = mac != null && BluetoothAdapter.checkBluetoothAddress(mac);
        boolean byName = name != null && !name.isEmpty() && !"未知设备".equals(name);
        if (byMac && byName) return "MAC + 名称";
        if (byMac) return "MAC";
        if (byName) return "名称";
        return "未选设备（宽扫）";
    }

    private void startScanInternal(boolean resetState) {
        if (scanning) return;
        // v1.9.57：WiFi 闸门已在 onStartCommand/watchdog 复核，本函数只管扫描本身
        if (!hasPermission()) return;
        clearTrend();
        if (adapter == null) adapter = BluetoothAdapter.getDefaultAdapter();
        if (!isBtOn()) return;
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return;
            List<ScanFilter> filters = buildFilters();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
                    .build();
            scanner.startScan(filters, settings, scanCb);
            scanning = true;
            acquireWakeLock(); // v1.9.24：扫描一起就持锁，熄屏也能稳定采样
            long now = SystemClock.elapsedRealtime();
            scanStartedAt = now;
            lastResultAt = now;
            activeFilterKey = filterKey();
            filterNote = describeFilters();
            scanNote = "定向连续扫描中";
            if (resetState) {
                setPresent(false); // 同步写 PRESENCE_PREFS，避免进程重建后读回旧 true 误判在场
                lastSeen = 0L;
                hasRssi = false;
                // v1.9.75：换设备后不继承旧设备的「离开上锁待重试」，否则看门狗会拿新设备补发旧设备的锁
                lockRetryPending = false;
                lockRetryAt = 0L;
            }
            postNotify(true);
        } catch (Exception e) {
            scanning = false;
            scanNote = "启动扫描失败：" + e.getClass().getSimpleName();
            restartAt = SystemClock.elapsedRealtime() + FAIL_RETRY_MS;
            postNotify(true);
        }
    }

    private void restartScan(boolean resetState) {
        stopScanInternal();
        startScanInternal(resetState);
    }

    private void stopScanInternal() {
        if (scanner != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
        }
        scanning = false;
        releaseWakeLock(); // v1.9.24：停扫即放锁，不留唤醒
    }

    /**
     * v1.9.24：扫描保活锁。持锁期间 CPU 不 suspend，BLE 回调实时到达，
     * 熄屏时采样仍能 0.3 秒一攒，趋势判定照常输出靠近/离开动作。
     * 非引用计数锁 + 超时：每秒 acquire 续期；watchdog 停摆则 1.5 秒自动释放，不会永久耗电。
     */
    private void acquireWakeLock() {
        if (scanWakeLock == null) return;
        try {
            // 非引用计数锁：已持有时再次 acquire(timeout) 只更新到期时间=续期，不会叠加。
            scanWakeLock.acquire(WAKELOCK_HOLD_MS);
            wakeLockHeld = true;
        } catch (Exception e) {
            Log.w(TAG, "获取扫描唤醒锁失败：" + e.getMessage());
        }
    }

    private void releaseWakeLock() {
        if (scanWakeLock == null || !wakeLockHeld) return;
        try {
            if (scanWakeLock.isHeld()) scanWakeLock.release();
        } catch (Exception ignored) { }
        wakeLockHeld = false;
    }

    /**
     * 硬件过滤后仍做一次软件确认，避免同名设备误触发。
     * 名称优先取广播包内的 Local Name（与 setDeviceName 过滤器同一来源）：
     * dev.getName() 读的是系统缓存，可能为 null 或与广播名不一致，
     * 会导致「名称过滤器已命中，却被软件二次确认丢掉」的漏扫。
     */
    private boolean isTarget(ScanResult result) {
        BluetoothDevice dev = result.getDevice();
        if (dev == null) return false;
        String targetMac = Prefs.btMac(getApplicationContext());
        String mac = dev.getAddress();
        if (targetMac != null && !targetMac.isEmpty() && mac != null
                && mac.equalsIgnoreCase(targetMac)) return true;

        String targetName = Prefs.btName(getApplicationContext());
        if (targetName == null || targetName.isEmpty() || "未知设备".equals(targetName)) return false;
        String name = null;
        try {
            if (result.getScanRecord() != null) name = result.getScanRecord().getDeviceName();
        } catch (Exception ignored) { }
        if (name == null || name.isEmpty()) {
            try { name = dev.getName(); } catch (SecurityException e) { return false; }
        }
        return name != null && name.equalsIgnoreCase(targetName);
    }

    private boolean hasPermission() {
        // v1.9.58：统一由 BtPerms 判定（API31+ SCAN 与 CONNECT 必须同时授予）
        return BtPerms.granted(this);
    }

    /**
     * v1.9.5：读取蓝牙开关状态的唯一入口。API 31+ 的 isEnabled() 受 BLUETOOTH_CONNECT 保护，
     * 部分授权/运行中权限被撤销时会抛 SecurityException——绝不能让它从看门狗 run() 逃逸，
     * 否则 :末尾的 postDelayed 不执行，整个驱动循环永久停摆且不自愈。
     */
    private boolean isBtOn() {
        try {
            return adapter != null && adapter.isEnabled();
        } catch (SecurityException se) {
            Log.w(TAG, "读取蓝牙状态被拒绝（缺少 BLUETOOTH_CONNECT）：" + se.getMessage());
            return false;
        }
    }

    /* ==================== 动态通知栏 ==================== */

    private void onActionResult(boolean ok, String msg) {
        lastActionText = (ok ? "" : "[失败] ") + (msg == null ? "" : msg);
        lastActionAt = SystemClock.elapsedRealtime();
        if (!ok) {
            diagFail.incrementAndGet();
            diagLastEvent = "动作失败：" + (msg == null ? "未知原因" : msg);
            Log.w(TAG, diagLastEvent);
            persistDiag();
        } else {
            Log.i(TAG, "动作结果：" + (msg == null ? "" : msg));
        }
        postNotify(true);
    }

    /** 关键节点落盘诊断快照；高频扫描回调不逐次写盘，至少间隔 5 秒 */
    private void persistDiag() {
        long now = SystemClock.elapsedRealtime();
        if (now - diagLastPersist < 5000L) return;
        diagLastPersist = now;
        Prefs.noteBleDiag(getApplicationContext(), diagCb.get(), diagHit.get(), diagUnlock.get(),
                diagLock.get(), diagFail.get(), diagLastEvent);
    }

    private void postNotify(boolean force) {
        main.post(() -> {
            // v1.9.21：STOP 后排队的通知 runnable 不再刷新，避免常驻通知复活。
            if (stopped) return;
            updateNotification(force);
        });
    }

    private void updateNotification(boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastNotifAt < NOTIF_MIN_MS) return;
        lastNotifAt = now;
        if (nm == null) nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try { nm.notify(NOTIF_ID, buildNotification(now)); } catch (Exception ignored) { }
    }

    private Notification buildNotification(long now) {
        Context c = getApplicationContext();
        // v1.9.80：WiFi 节电暂停时通知保留，只换成暂停文案，不再整条消失
        if (wifiPaused) {
            String label = deviceLabel();
            String pTitle = "BLE · " + label + " · WiFi 节电暂停";
            String pContent = "已连 WiFi，扫描已暂停；断开 WiFi 自动恢复";
            String pBig = "设备：" + label
                    + "\n状态：WiFi 节电暂停中（不扫描、不判定、不补发指令）"
                    + "\n扫描：" + scanNote
                    + "\n说明：前台服务保持常驻以监听网络变化，断开 WiFi 后 1 秒内自动恢复扫描";
            return buildSimpleNotification(pTitle, pContent, pBig);
        }
        String mac = Prefs.btMac(c);
        String label = deviceLabel();
        String state = present ? "在附近" : "已离开";
        String title = "BLE · " + label + " · " + state;
        // v1.9.23：折叠行原用「单帧 RSSI >= 解锁阈值」判达标，与真实判定（去抖均值 +
        // 双阈值 + 斜率）口径不一致，临界抖动时会显示相反结论。改用去抖均值，无均值时只报单帧不带结论。
        String rssi;
        if (!Float.isNaN(lastSmoothRssi)) {
            int unlockT = Prefs.btRssiThreshold(c);
            rssi = (Prefs.bleJudgeMode(c) == 1 ? Prefs.bleGateCount(c) + "点均值 " : "均值 ")
                    + Math.round(lastSmoothRssi) + " dBm / 解锁 " + unlockT
                    + (lastSmoothRssi >= unlockT ? " · 达标" : " · 未达标");
        } else if (hasRssi) {
            rssi = lastRssi + " dBm · " + signalWord(lastRssi) + "（均值采集中）";
        } else {
            rssi = "暂无信号数据";
        }
        String seen = lastSeen > 0 ? ago(now - lastSeen) + "前可见" : "尚未发现";
        String content = rssi + " · " + seen + (screenOn ? "" : " · 熄屏");

        int threshold = Prefs.btRssiThreshold(c); // 展开行仍显示解锁阈值
        StringBuilder big = new StringBuilder();
        big.append("设备：").append(label);
        if (mac != null && !mac.isEmpty()) big.append("  (").append(mac).append(")");
        big.append("\n状态：").append(state).append("  ").append(rssi).append("  ").append(seen);
        big.append("\n扫描：").append(scanNote);
        if (filterNote != null && !filterNote.isEmpty()) big.append("  [").append(filterNote).append("]");
        big.append("\n判定：").append(guardText(now));
        big.append("\n最近动作：").append(lastActionText);
        if (lastActionAt > 0) big.append("  (").append(ago(now - lastActionAt)).append("前)");
        big.append("\n车况：").append(carStatusText());
        String smooth = Float.isNaN(lastSmoothRssi) ? "采集中"
                : (Math.round(lastSmoothRssi) + " dBm" + (Float.isNaN(lastSlope) ? ""
                : " · 趋势 " + String.format("%+.2f", lastSlope)));
        int lockThreshold = Prefs.btLockRssiThreshold(c);
        boolean gateMode = Prefs.bleJudgeMode(c) == 1;
        if (gateMode) {
            int gateCount = Prefs.bleGateCount(c);
            big.append("\n达标判定：").append(gateCount).append(" 点均值 ").append(smooth)
                    .append("（窗口 ").append(gateWindowProgress).append("/").append(gateCount).append("）")
                    .append(" / 解锁>").append(threshold).append(" / 上锁<").append(lockThreshold).append(" dBm");
            big.append("\n规则：低于解锁阈值→达到解锁阈值，").append(gateCount).append(" 点均值>解锁阈值才解锁；")
                    .append("高于上锁阈值→低于上锁阈值，").append(gateCount).append(" 点均值<上锁阈值才上锁 ")
                    .append("(滞回 ").append(threshold - lockThreshold).append(" dB) · 10 秒窗口 · 解锁闩锁 ")
                    .append(Prefs.bleUnlockLatched(c) ? "已置位" : "未置位");
        } else {
            big.append("\n去抖：").append(AVG_POINTS).append(" 点均值 ").append(smooth)
                    .append(" / 解锁≥").append(threshold).append(" / 上锁<").append(lockThreshold).append(" dBm");
            big.append("\n规则：均值≥解锁阈值且不走低才解锁 · 均值<上锁阈值且走低才上锁 ")
                    .append("(滞回 ").append(threshold - lockThreshold).append(" dB) · 10 秒窗口 · 解锁闩锁 ")
                    .append(Prefs.bleUnlockLatched(c) ? "已置位" : "未置位");
        }
        big.append("\n诊断：回调 ").append(diagCb.get()).append(" · 命中 ").append(diagHit.get())
                .append(" · 弱信号 ").append(diagWeak.get())
                .append(" · 解锁 ").append(diagUnlock.get()).append(" · 上锁 ").append(diagLock.get())
                .append(" · 失败 ").append(diagFail.get());
        big.append("\n最近事件：").append(diagLastEvent);
        return buildSimpleNotification(title, content, big.toString());
    }

    /** 通知构建公共部分（普通态与 v1.9.80 WiFi 暂停态共用） */
    private Notification buildSimpleNotification(String title, String content, String big) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_ble)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(new Notification.BigTextStyle()
                        .setBigContentTitle(title)
                        .bigText(big))
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_LOW);
        return b.build();
    }

    /** 通知栏里直接说明当前判定状态，方便排查误锁误解锁 */
    private String guardText(long now) {
        if (Prefs.bleJudgeMode(this) == 1) {
            int gateCount = Prefs.bleGateCount(this);
            String phase = gateWindowProgress > 0
                    ? gateCount + " 点窗口 " + gateWindowProgress + "/" + gateCount
                    : "等待跨阈值";
            return "达标判定 · 0.3 秒采样 / " + phase + (screenOn ? "" : " · 熄屏中");
        }
        if (lastSeen <= 0) return "尚未发现目标 · 去抖趋势判定未开始";
        // v1.9.23：只客观描述斜率方向，不写「可上锁」这类结论——真实动作还要同时看
        // 去抖均值落在解锁/上锁阈值的哪一侧，单看斜率会在 -0.5~0 之间给出与判定相反的结论。
        String trend = Float.isNaN(lastSlope) ? "样本累积中"
                : (lastSlope > SLOPE_EPS ? "信号走强"
                    : (lastSlope < -LOCK_SLOPE_EPS ? "信号走弱" : "信号持平"));
        return "去抖趋势 · 0.3 秒采样 / " + AVG_POINTS + " 点均值 / " + trend
                + (screenOn ? "" : " · 熄屏中");
    }

    private String deviceLabel() {
        String name = Prefs.btName(getApplicationContext());
        String mac = Prefs.btMac(getApplicationContext());
        if (name != null && !name.isEmpty() && !"未知设备".equals(name)) return name;
        return (mac == null || mac.isEmpty()) ? "未选择设备" : mac;
    }

    private static String signalWord(int rssi) {
        if (rssi >= -60) return "信号强";
        if (rssi >= -75) return "信号中";
        return "信号弱";
    }

    private static String ago(long ms) {
        if (ms < 1000L) return "刚刚";
        if (ms < 60000L) return (ms / 1000L) + " 秒";
        return (ms / 60000L) + " 分钟";
    }

    /** 读桌面组件缓存的车况（由 5 分钟周期刷新 / 快刷写入） */
    private String carStatusText() {
        // v1.9.6：先判错误标记——查询失败后桌面已正确显示「获取失败」，但本方法若只读 JSON
        // 会把失败前遗留的旧车况当实时状态显示在常驻通知里，误导用户。与桌面口径保持一致。
        String err = Prefs.statusPrefs(this).getString("widget_status_err", "");
        if (err != null && !err.isEmpty()) return "车况获取失败";
        String s = Prefs.statusPrefs(this).getString("widget_status_json", "");
        if (s == null || s.isEmpty()) return "未知";
        try {
            JSONObject o = new JSONObject(s);
            String engine = !o.has("started") ? "—" : (o.optBoolean("started") ? "已启动" : "未启动");
            String door = !o.has("unlocked") ? "—" : (o.optBoolean("unlocked") ? "车门未锁" : "车门已锁");
            return engine + "  " + door;
        } catch (Exception e) {
            return "未知";
        }
    }

    @Override
    public void onDestroy() {
        stopped = true; // v1.9.21：销毁后抑制在途动作与通知刷新
        wifiPaused = false;
        stopScanInternal();
        releaseWakeLock(); // v1.9.24： definitively 释放保活锁
        releaseScreenWake(); // v1.9.85
        clearTrend();
        main.removeCallbacks(watchdogLoop);
        main.removeCallbacksAndMessages(null);
        lockRetryPending = false;
        lockRetryAt = 0L;
        try { stopForeground(true); } catch (Exception ignored) { }
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
