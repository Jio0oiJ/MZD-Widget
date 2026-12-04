package com.example.mzdwidget;

import android.app.Application;
import android.content.Context;

/** 全局 Context：供 CtrlLog 在前台服务/接收器/主线程之外写日志。 */
public final class MzdApp extends Application {
    private static Context app;

    @Override public void onCreate() {
        super.onCreate();
        app = getApplicationContext();
        // v1.9.57：全局 WiFi 节电闸门，唯一的网络状态监听入口；进程启动即按当前网络对齐 BLE/GATT 服务
        BtWifiGuard.init(app);
    }

    public static Context get() { return app; }
}
