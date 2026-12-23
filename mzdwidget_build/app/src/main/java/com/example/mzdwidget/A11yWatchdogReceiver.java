package com.example.mzdwidget;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/**
 * v1.9.60：无障碍权限独立守护。
 *
 * 无障碍服务一旦被系统/用户关闭，服务自身不再运行，其内部 recheck 也无法自救。
 * 故用独立的静态注册接收器 + AlarmManager 从外部定时唤醒：
 *  - 每 CHECK_MS 检查一次授权，丢失且用户先前手动授权过 → 交给 A11yRootKeeper 用 Root 写回；
 *  - 每次检查后重新排下一次闹钟，形成自续链；
 *  - 用 setAndAllowWhileIdle（Doze 下系统可能放宽到约 15 分钟，无需精确闹钟权限）。
 *
 * 注意：用户主动「强行停止」App 后，任何 AlarmManager/静态广播都不会触发，
 * 需用户再次打开 App 或重启设备，属 Android 系统级限制，Root 也无法绕过。
 */
public class A11yWatchdogReceiver extends BroadcastReceiver {

    public static final String ACTION_TICK = "com.example.mzdwidget.A11Y_WATCHDOG";
    private static final String TAG = "MZDA11y";
    private static final long CHECK_MS = 10 * 60 * 1000L;
    private static final int REQ = 4403;

    @Override
    public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        String action = intent == null ? null : intent.getAction();
        boolean tick = ACTION_TICK.equals(action);
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.LOCKED_BOOT_COMPLETED".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        if (!tick && !boot) return;

        // 开关关闭或从未手动授权过无障碍：不排闹钟、不做任何事（下次在 App 打开时重新对齐）
        // v1.9.75：补 a11yEverOn 判断，未授权过的设备不再每 10 分钟空醒一次
        if (!Prefs.a11yRootKeep(app) || !Prefs.a11yEverOn(app)) {
            CtrlLog.i(TAG, "【Root找回守护】开关关闭或未曾授权，停止排程");
            return;
        }
        schedule(app);

        // v1.9.78：闹钟把进程唤醒后先对齐 BLE/GATT 前台服务（服务被杀后的自愈路径之一），
        // 再在后台线程做无障碍权限检查/找回。放在主线程先执行，避免被 su 的 30 秒阻塞推迟。
        try { BtWifiGuard.apply(app); } catch (Exception ignored) { }

        // su 最长 30 秒，必须在后台线程；goAsync 让广播完成前不被系统回收
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                A11yRootKeeper.restore(app);
            } finally {
                pr.finish();
            }
        }, "mzd-a11y-watchdog").start();
    }

    /** 排下一次唤醒；已排的同 requestCode 闹钟会被覆盖，不会叠加 */
    public static void schedule(Context c) {
        if (!Prefs.a11yRootKeep(c) || !Prefs.a11yEverOn(c)) return;
        try {
            Intent i = new Intent(c, A11yWatchdogReceiver.class);
            i.setAction(ACTION_TICK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(c, REQ, i, flags);
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long triggerAt = SystemClock.elapsedRealtime() + CHECK_MS;
            // v1.9.78：有精确闹钟权限时用 setExactAndAllowWhileIdle——唤醒更准，且
            // 属于「精确闹钟」豁免，广播里重启前台服务不会被 Android 12+ 后台限制拦截
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Exception e) {
            CtrlLog.w(TAG, "【Root找回守护】排程失败：" + e.getMessage());
        }
    }

    /** 关闭开关时取消已排闹钟 */
    public static void cancel(Context c) {
        try {
            Intent i = new Intent(c, A11yWatchdogReceiver.class);
            i.setAction(ACTION_TICK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(c, REQ, i, flags);
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(pi);
        } catch (Exception ignored) { }
    }
}
