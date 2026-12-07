package com.example.mzdwidget;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机/应用更新后，按用户保存的方案 + 全局 WiFi 节电闸门恢复自动控车服务。 */
public class BleBootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.LOCKED_BOOT_COMPLETED".equals(a)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;

        Context app = context.getApplicationContext();

        // v1.9.60：开机/更新后对齐无障碍 Root 找回守护（独立接收器也会收到开机广播，这里幂等补排）
        A11yWatchdogReceiver.schedule(app);

        // v1.9.57：开机/应用更新统一交给全局闸门判断——只读用户保存的 autoMode，
        // 同时复核 WiFi 节电、设备与权限；连着 WiFi 时两套蓝牙服务都不启动。
        BtWifiGuard.apply(app);

        // v1.9.25：手环遥控开关独立，开机按自身开关恢复
        if (Prefs.wearEnabled(app)) {
            try {
                Intent w = new Intent(app, WearRelayService.class);
                w.setAction(WearRelayService.ACTION_START);
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(w);
                else app.startService(w);
            } catch (Exception ignored) { }
        }
    }
}
