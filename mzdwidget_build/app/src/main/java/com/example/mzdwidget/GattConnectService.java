package com.example.mzdwidget;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * GATT 连接判定自动控车（前台服务，主动连接指定 BLE 设备）。
 *
 * v1.9.53 起与 BLE 方案是「逻辑对称、状态完全隔离」的两套体系：
 *  - 本服务只调 CarActions.onGattPresent/onGattAbsent 这一套 GATT 专属安全阀门，
 *    闩锁用 Prefs.gattUnlockLatched，与 BLE 的 bleUnlockLatched 物理隔离，互不污染；
 *  - 方案层（用户勾选哪套）由 Prefs.autoMode 唯一决定、开机只读它；本服务本身
 *    不关心 BLE 扫描是否开启，两套的启停由 MainActivity/BleBootReceiver 依方案决定。
 *
 * 判定逻辑：
 *   - 连上目标设备（STATE_CONNECTED）并稳定保持 N 秒（默认 3）→ 判「靠近」→
 *     CarActions.onGattPresent（实时查车况、行驶中跳过、GATT 独立闩锁）。
 *   - 断开（STATE_DISCONNECTED）并稳定保持 M 秒（默认 5）→ 判「离开」→
 *     CarActions.onGattAbsent（v1.9.63 起达标即锁，仅要求发动机明确未启动，不看门态）。
 *   - 任意两次判定动作之间强制最小间隔（默认 60 秒），防抖动/反复下发指令。
 *   - 冷启动/重连时的首次断开不触发上锁（须先连上过一次）；断开到重新连上的
 *     中间态只更新状态，不误判。
 *
 * 安全：靠近动作经 GATT 专属阀门实时查车况 + 行驶中跳过（解锁方向从严）；
 * 离开动作 v1.9.63 起达标即锁，仅查发动机状态（运行中/未知不锁），不再要求门未锁，
 * 查询失败保守跳过待重试。判定在后台线程执行，回调回主线程更新状态与通知。
 * 本服务只做「连接稳定时长 + 间隔闸门」，不做任何裸指令。
 */
public class GattConnectService extends Service {

    public static final String ACTION_START = "com.example.mzdwidget.GATT_START";
    public static final String ACTION_STOP = "com.example.mzdwidget.GATT_STOP";

    private static final String TAG = "MZDGatt";
    private static final String CHANNEL_ID = "mzd_gatt_connect";
    private static final int NOTIF_ID = 8803;
    private static final long TICK_MS = 1000L;
    // v1.9.56：重连间隔改为可配置（Prefs.gattReconnectSec，默认10秒，3~60可调）

    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean stopped = false;
    /**
     * v1.9.80：WiFi 节电暂停态。连 WiFi 不再停服销毁（停服后后台 startForegroundService 会被系统拦，
     * 断开 WiFi 拉不起来，通知也不回来），改为前台服务常驻 + 暂停连接/重连/判定，
     * tick 每秒复核闸门，断开 WiFi 自动恢复（状态重置口径等同旧版停服后重启）。
     */
    private volatile boolean paused = false;
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private NotificationManager nm;

    /** 当前物理连接状态：true=已连上目标设备 */
    private volatile boolean connected = false;
    /** 是否曾经连上过（冷启动首次断开不触发上锁） */
    private volatile boolean everConnected = false;
    /** 当前状态开始的时间戳（elapsedRealtime），用于「稳定 N 秒」判定 */
    private volatile long stateSinceAt = 0L;
    /** 靠近/离开是否已就当前状态触发过判定，防同一状态反复触发 */
    private volatile boolean presentFired = false;
    private volatile boolean absentFired = false;
    /** 最近一次判定动作时间，强制间隔闸门 */
    private volatile long lastActionAt = 0L;
    /** 上次发起连接的时间，用于断开后定时重连 */
    private volatile long lastConnectAt = 0L;

    private volatile String note = "初始化";
    /** v1.9.70：上一次已推送的通知标题/正文，内容未变时跳过 notify（tick 每秒执行一次，原实现每秒刷通知） */
    private String lastNotifTitle = "";
    private String lastNotifText = "";

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            main.post(() -> {
                if (stopped || paused) return;
                // v1.9.80：丢弃旧连接的迟到回调（暂停关闭/重连后旧 gatt 才回调），避免污染新连接状态
                if (g == null || g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!connected) {
                        connected = true;
                        everConnected = true;
                        stateSinceAt = android.os.SystemClock.elapsedRealtime();
                        presentFired = false;
                        absentFired = false;
                        note = "已连接目标设备，稳定计时中";
                        Log.i(TAG, "【GATT】已连接目标设备，开始稳定计时");
                        try { g.discoverServices(); } catch (Exception ignored) { }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (connected) {
                        connected = false;
                        stateSinceAt = android.os.SystemClock.elapsedRealtime();
                        // v1.9.75：重连间隔从断开时刻起算。原实现 lastConnectAt 只在发起连接时写，
                        // 连接维持较久后断开时 now-lastConnectAt 早已超过间隔 → tick 下一拍立刻重连，
                        // 用户设置的「重连间隔」失效。
                        lastConnectAt = stateSinceAt;
                        presentFired = false;
                        absentFired = false;
                        note = "与目标设备断开，稳定计时中";
                        Log.i(TAG, "【GATT】与目标设备断开，开始稳定计时");
                    }
                    try { g.close(); } catch (Exception ignored) { }
                    if (gatt == g) gatt = null;
                    // autoConnect=false，断开后由 tick 定时重连
                }
                refreshNotification();
            });
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (stopped) return;
            // 每次 tick 复核方案与权限：用户在 App 内切到 BLE/关闭方案后，
            // 即便 ACTION_STOP 因进程/广播延迟未送达，也能自停，杜绝僵尸服务。
            if (shouldStop()) {
                stopByPolicy("tick 复核：方案已非 GATT 或权限缺失");
                return;
            }
            // v1.9.80：WiFi 节电闸门改为暂停常驻——连 WiFi 不断开 GATT 后不再停服，
            // 关连接（先置 paused 拦截断开回调，绝不误判离开上锁）、不重连、不判定；
            // 前台服务与通知保留，闸门放行后下一拍自动恢复连接。
            boolean gateAllowed = BtWifiGuard.bluetoothAllowed(getApplicationContext());
            if (!gateAllowed) {
                if (!paused) enterWifiPause();
                main.postDelayed(this, TICK_MS);
                return;
            }
            if (paused) exitWifiPause();
            try {
                long now = android.os.SystemClock.elapsedRealtime();
                String mac = Prefs.btMac(getApplicationContext());

                // 未选择设备：停服
                if (mac == null || mac.isEmpty()) {
                    note = "未选择目标设备，请在 BLE 设置里扫描选择";
                    refreshNotification();
                } else {
                    // 断开后定时重连（连着时不重复发起）。连接发起后长时间无回调时
                    // gatt 可能非空却一直没连上——先清理旧对象再重连，避免永久卡死。
                    // v1.9.56：间隔读用户滑块（3~60秒），拖动即时生效，无需重启服务。
                    long reconnectMs = Prefs.gattReconnectSec(getApplicationContext()) * 1000L;
                    if (!connected && now - lastConnectAt >= reconnectMs) {
                        if (gatt != null) {
                            try { gatt.close(); } catch (Exception ignored) { }
                            gatt = null;
                        }
                        connectDevice(mac);
                    }

                    long stableMs = now - stateSinceAt;
                    int connectSec = Prefs.gattConnectSec(getApplicationContext());
                    int disconnectSec = Prefs.gattDisconnectSec(getApplicationContext());
                    int intervalMs = Prefs.gattIntervalSec(getApplicationContext()) * 1000;

                    boolean intervalOk = (lastActionAt == 0L) || (now - lastActionAt >= intervalMs);

                    if (connected && !presentFired && stableMs >= connectSec * 1000L) {
                        if (intervalOk) {
                            presentFired = true;
                            lastActionAt = now;
                            note = "稳定连接已达 " + connectSec + " 秒，判定靠近";
                            Log.i(TAG, "【GATT】稳定连接 " + stableMs + "ms ≥ " + connectSec + "s，判靠近");
                            triggerPresent();
                        } else {
                            note = "靠近条件满足但处于 " + Prefs.gattIntervalSec(getApplicationContext()) + " 秒操作间隔内，等待";
                        }
                    } else if (!connected && everConnected && !absentFired && stableMs >= disconnectSec * 1000L) {
                        if (intervalOk) {
                            absentFired = true;
                            lastActionAt = now;
                            note = "稳定断开已达 " + disconnectSec + " 秒，判定离开";
                            Log.i(TAG, "【GATT】稳定断开 " + stableMs + "ms ≥ " + disconnectSec + "s，判离开");
                            triggerAbsent();
                        } else {
                            note = "离开条件满足但处于 " + Prefs.gattIntervalSec(getApplicationContext()) + " 秒操作间隔内，等待";
                        }
                    }
                }
                refreshNotification();
            } catch (Exception e) {
                Log.w(TAG, "【GATT】tick 异常：" + e.getMessage());
            }
            main.postDelayed(this, TICK_MS);
        }
    };

    private void connectDevice(String mac) {
        lastConnectAt = android.os.SystemClock.elapsedRealtime();
        try {
            if (adapter == null) adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) { note = "无蓝牙适配器"; return; }
            BluetoothDevice dev = adapter.getRemoteDevice(mac);
            if (Build.VERSION.SDK_INT >= 26) {
                gatt = dev.connectGatt(getApplicationContext(), false, gattCb,
                        BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = dev.connectGatt(getApplicationContext(), false, gattCb);
            }
            note = "正在连接目标设备…";
            Log.i(TAG, "【GATT】发起连接 " + mac);
        } catch (SecurityException se) {
            note = "缺少蓝牙连接权限";
            Log.w(TAG, "【GATT】连接被拒（权限）：" + se.getMessage());
        } catch (Exception e) {
            note = "连接发起失败：" + e.getMessage();
            Log.w(TAG, "【GATT】连接发起失败：" + e.getMessage());
        }
    }

    /** 权限自检：与 UI / BLE 方案共用同一口径，避免部分授权状态下僵尸连接 */
    private boolean hasPermission() {
        return BtPerms.granted(this);
    }

    /** 方案/权限/登录变化：停服，杜绝僵尸服务继续连接或下发指令（v1.9.80：WiFi 节电改暂停，不再停服） */
    private boolean shouldStop() {
        return Prefs.autoMode(this) != 2 || !hasPermission() || !Prefs.isLoggedIn(this);
    }

    /**
     * v1.9.80：进入 WiFi 节电暂停。先置 paused 再关 gatt，断开回调被 paused 拦截；
     * 状态清成「未连接/未触发」，通知保留并显示暂停文案。
     */
    private void enterWifiPause() {
        paused = true;
        note = "WiFi 节电暂停中：已连 WiFi，断开后自动恢复";
        if (gatt != null) {
            try { gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
        connected = false;
        everConnected = false;
        presentFired = true;
        absentFired = true;
        Log.i(TAG, "【GATT】已连 WiFi，暂停连接/重连（前台服务与通知保留）");
        refreshNotification();
    }

    /** v1.9.80：断开 WiFi 退出暂停；重置口径与旧版停服后 onStartCommand 重启完全一致 */
    private void exitWifiPause() {
        paused = false;
        long now = android.os.SystemClock.elapsedRealtime();
        stateSinceAt = now;
        lastConnectAt = 0L;
        lastActionAt = 0L;
        connected = false;
        everConnected = false;
        presentFired = false;
        absentFired = false;
        note = "已断开 WiFi，恢复连接目标设备";
        Log.i(TAG, "【GATT】已断开 WiFi，恢复连接/判定");
        refreshNotification();
    }

    private void stopByPolicy(String reason) {
        Log.i(TAG, "【GATT】" + reason + "，自停");
        stopped = true;
        paused = false;
        main.removeCallbacksAndMessages(null);
        if (gatt != null) {
            try { gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
        stopForeground(true);
        stopSelf();
    }

    /** 靠近判定：GATT 独立安全阀门，后台线程执行（实时查车况是网络请求，禁止主线程） */
    private void triggerPresent() {
        new Thread(() -> {
            if (stopped || paused) return; // 线程调度期间用户可能已切方案/停服/进入 WiFi 暂停
            CarActions.onGattPresent(getApplicationContext(), (ok, msg) -> {
                main.post(() -> {
                    if (stopped || paused) return; // 网络等待期间可能已停服/WiFi 暂停，回调不得再改状态或下发
                    CtrlLog.i(TAG, "【GATT靠近】" + (ok ? "判定完成" : "跳过待重试") + "：" + msg);
                    note = "靠近判定：" + msg;
                    // ok=false = 车况查询失败/状态未知待重试：复位，让下次稳定判定能再触发
                    // （与 BleScanService 的复位 present 语义一致，否则 presentFired 卡死永不重试）
                    if (!ok) {
                        // 只复位 fired 允许下次判定；lastActionAt 保持触发时写入的值，
                        // 使失败重试也遵守用户设定的强制间隔，避免每秒空转。
                        presentFired = false;
                    }
                    refreshNotification();
                });
            });
        }, "mzd-gatt-present").start();
    }

    /** 离开判定：GATT 独立安全阀门，后台线程执行 */
    private void triggerAbsent() {
        new Thread(() -> {
            if (stopped || paused) return;
            CarActions.onGattAbsent(getApplicationContext(), (ok, msg) -> {
                main.post(() -> {
                    if (stopped || paused) return;
                    CtrlLog.i(TAG, "【GATT离开】" + (ok ? "判定完成" : "跳过待重试") + "：" + msg);
                    note = "离开判定：" + msg;
                    if (!ok) {
                        absentFired = false; // 同上：保留强制间隔，仅允许下次重新判定
                    }
                    refreshNotification();
                });
            });
        }, "mzd-gatt-absent").start();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createChannel();
        adapter = BluetoothAdapter.getDefaultAdapter();
        stopped = false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            Log.i(TAG, "【GATT】收到停止指令");
            // v1.9.57：先置停止标志并断开 GATT，避免关连接产生的 DISCONNECTED 回调
            // 被误判成「离开」下发上锁指令（切方案/关闭走这里）。
            stopped = true;
            paused = false;
            main.removeCallbacksAndMessages(null);
            if (gatt != null) {
                try { gatt.close(); } catch (Exception ignored) { }
                gatt = null;
            }
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        // 前台服务：5 秒内必须调用
        String nt = notifTitle();
        String nx = notifText();
        lastNotifTitle = nt;
        lastNotifText = nx;
        try { startForeground(NOTIF_ID, buildNotification(nt, nx)); }
        catch (Exception e) { Log.w(TAG, "【GATT】前台启动失败：" + e.getMessage()); }

        // 唯一真相源自检：用户已切到 BLE / 关闭方案 / 撤销蓝牙权限时立即自停。
        // START_STICKY 重建时 intent 为 null 也会走这里，防止切方案后成僵尸服务继续发指令。
        if (shouldStop()) {
            stopByPolicy("当前方案非 GATT 或蓝牙权限缺失");
            return START_NOT_STICKY;
        }

        // 新实例 onCreate 已初始化；此处重置状态仅用于服务被复用重新 START 的情况
        stopped = false;
        paused = false;
        stateSinceAt = android.os.SystemClock.elapsedRealtime();
        everConnected = false;
        presentFired = false;
        absentFired = false;
        lastActionAt = 0L;
        lastConnectAt = 0L;
        main.removeCallbacksAndMessages(null);
        if (!BtWifiGuard.bluetoothAllowed(this)) enterWifiPause();
        main.post(tick);
        Log.i(TAG, "【GATT】服务启动");
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopped = true;
        paused = false;
        main.removeCallbacksAndMessages(null);
        if (gatt != null) {
            try { gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
        connected = false;
        try { stopForeground(true); } catch (Exception ignored) { }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    "GATT 连接判定", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("GATT 主动连接设备自动控车状态");
            nm.createNotificationChannel(ch);
        }
    }

    private void refreshNotification() {
        try {
            String title = notifTitle();
            String text = notifText();
            if (title.equals(lastNotifTitle) && text.equals(lastNotifText)) return;
            lastNotifTitle = title;
            lastNotifText = text;
            nm.notify(NOTIF_ID, buildNotification(title, text));
        } catch (Exception ignored) { }
    }

    private String notifTitle() {
        if (paused) return "GATT 连接判定 · WiFi 节电暂停";
        return "GATT 连接判定 · " + (connected ? "设备已连接" : "设备已断开");
    }

    private String notifText() {
        return note + "\n" + Prefs.btName(getApplicationContext());
    }

    private Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
