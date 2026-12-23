package com.example.mzdwidget;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍保活（可选，用户需手动到系统设置授权）。
 *
 * 只做两件事，绝不做任何可能被误认为「外挂/自动点击」的行为：
 *  1. 作为系统长期绑定的无障碍服务存在，提升本 App 进程优先级，降低被系统回收的概率；
 *  2. 每 10 分钟检查一次：按用户方案 + 全局 WiFi 节电闸门对齐服务（v1.9.57）——
 *     BLE 方案对应 BleScanService，GATT 方案对应 GattConnectService；连 WiFi 时不补启。
 *
 * 不读取窗口内容（canRetrieveWindowContent=false）、不接收事件回调、不模拟点击、
 * 不参与任何控车判定。两套服务本身都是前台服务 + START_STICKY，这里是额外兜底。
 */
public class MzdAccessibilityService extends AccessibilityService {
    private static final String TAG = "MZDBleDiag";
    private static final long RECHECK_MS = 10 * 60 * 1000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable recheck = new Runnable() {
        @Override public void run() {
            try {
                Prefs.touchA11yAlive(getApplicationContext()); // v1.9.78：心跳，供外部守护判断服务是否真的在线
                // v1.9.57：按用户保存的方案 + 全局 WiFi 节电闸门对齐服务；
                // 连 WiFi 时不补启，WiFi 断开后的恢复由网络回调或这里兜底完成。
                BtWifiGuard.apply(getApplicationContext());
            } catch (Exception ignored) {
                // 个别机型后台拉起受限，忽略；前台服务本身就是主保活路径
            }
            main.postDelayed(this, RECHECK_MS);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "无障碍保活已连接（仅保活，不读屏幕/不点击）");
        // v1.9.60：记下「用户确曾授权过」，Root 找回只对此类设备生效；同时补排守护闹钟
        Prefs.setA11yEverOn(getApplicationContext(), true);
        Prefs.touchA11yAlive(getApplicationContext()); // v1.9.78
        A11yWatchdogReceiver.schedule(getApplicationContext());
        main.removeCallbacks(recheck);
        main.postDelayed(recheck, RECHECK_MS);
        // v1.9.78：系统重新绑定无障碍（进程曾被杀的典型恢复路径）时立即对齐前台服务，
        // 不再等首个 10 分钟 recheck
        try { BtWifiGuard.apply(getApplicationContext()); } catch (Exception ignored) { }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { /* 不处理任何事件 */ }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        main.removeCallbacks(recheck);
        super.onDestroy();
    }

    /** 检测本服务的无障碍授权是否处于开启状态 */
    public static boolean isEnabled(Context c) {
        try {
            if (Settings.Secure.getInt(c.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 0) return false;
            String list = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null || list.isEmpty()) return false;
            String self = c.getPackageName() + "/" + MzdAccessibilityService.class.getName();
            TextUtils.SimpleStringSplitter sp = new TextUtils.SimpleStringSplitter(':');
            sp.setString(list);
            while (sp.hasNext()) {
                if (self.equalsIgnoreCase(sp.next())) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }
}
