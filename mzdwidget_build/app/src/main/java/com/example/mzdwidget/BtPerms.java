package com.example.mzdwidget;

import android.Manifest;
import android.os.Build;
import android.content.Context;
import android.content.pm.PackageManager;

/** 蓝牙自动控车权限的唯一口径（UI 与两套服务共用，杜绝各处判断漂移）。 */
public final class BtPerms {
    private BtPerms() { }

    public static boolean granted(Context c) {
        if (Build.VERSION.SDK_INT >= 31) {
            // SCAN 与 CONNECT 必须同时授予，缺一项都会让扫描/连接抛 SecurityException
            return PackageManager.PERMISSION_GRANTED == c.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    && PackageManager.PERMISSION_GRANTED == c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return PackageManager.PERMISSION_GRANTED == c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return true;
    }
}
