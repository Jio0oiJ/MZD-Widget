package com.example.mzdwidget;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;

/**
 * v1.9.57：全局蓝牙节电闸门（唯一的 WiFi 判断入口）。
 *
 * 用户开启「WiFi 下禁用蓝牙」后，只要当前默认网络走 WiFi，就视为人在室内、
 * 不在车旁：停止 BLE 扫描服务与 GATT 连接/重连服务，断开 WiFi 后按用户保存的
 * 方案自动恢复。BLE 模块内原有的独立 WiFi 停扫逻辑已全部移除，本类是唯一真相源。
 *
 * 只管 BLE/GATT 两套自动控车服务的启停，不参与任何控车判定，也不碰手环遥控
 * （手环指令走小米互联网络通道，不调用蓝牙 API）。
 */
public final class BtWifiGuard {
    private static final String TAG = "MZDBleDiag";
    private static ConnectivityManager.NetworkCallback netCb;

    private BtWifiGuard() { }

    /** 只要默认网络带 WiFi 传输就算「连着 WiFi」，不要求已验证上网 */
    public static boolean isWifiConnected(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            // 默认网络是 WiFi：最常见情形
            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(active);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
            }
            // WiFi 已连上但系统仍把蜂窝当默认网络（如 WiFi 无外网）时也算「连着 WiFi」
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network n : all) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 节电闸门是否放行：开关关闭，或当前没有连 WiFi，才允许调用蓝牙 */
    public static boolean bluetoothAllowed(Context c) {
        return !Prefs.btWifiSaveEnabled(c) || !isWifiConnected(c);
    }

    /**
     * 进程存活期间监听 WiFi 传输变化；网络回调（含 WiFi 连上/断开）统一走 apply()。
     * 在 MzdApp.onCreate 注册一次；进程被杀后随进程销毁，下次进程启动会重新注册并对齐。
     */
    public static void init(Context c) {
        Context app = c.getApplicationContext();
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            if (netCb != null) {
                try { cm.unregisterNetworkCallback(netCb); } catch (Exception ignored) { }
            }
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { apply(app); }
                @Override public void onLost(Network network) { apply(app); }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) { apply(app); }
                @Override public void onUnavailable() { apply(app); }
            };
            // 只监听 WiFi 传输：连上/断开都回调（即使默认网络仍是蜂窝），比默认网络回调更贴合场景
            cm.registerNetworkCallback(
                    new android.net.NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                            .build(),
                    netCb);
        } catch (Exception e) {
            Log.w(TAG, "【WiFi 节电】网络监听注册失败：" + e.getMessage());
        }
        apply(app);
    }

    /**
     * 按「用户方案 + 节电闸门 + 设备/权限」对齐实际运行的服务，幂等。
     * 用 ActivityManager 查本进程服务是否在跑：避免重复 start 重置 BLE 在场状态 /
     * GATT 稳定计时；服务被系统回收后再次 apply 也能补启。
     */
    public static void apply(Context c) {
        Context app = c.getApplicationContext();
        int mode = Prefs.autoMode(app);
        String mac = Prefs.btMac(app);
        boolean deviceReady = mac != null && !mac.isEmpty() && hasBtPermission(app);
        boolean allowed = bluetoothAllowed(app); // 未开启节电选项时恒为 true
        boolean wantBle = allowed && mode == 1 && deviceReady;
        boolean wantGatt = allowed && mode == 2 && deviceReady;

        try {
            if (wantBle) {
                if (isServiceRunning(app, GattConnectService.class)) stopGatt(app);
                if (!isServiceRunning(app, BleScanService.class)) {
                    startBle(app);
                    CtrlLog.i(TAG, "【WiFi 节电】闸门放行，启动 BLE 扫描方案");
                }
            } else if (wantGatt) {
                if (isServiceRunning(app, BleScanService.class)) stopBle(app);
                if (!isServiceRunning(app, GattConnectService.class)) {
                    startGatt(app);
                    CtrlLog.i(TAG, "【WiFi 节电】闸门放行，启动 GATT 连接方案");
                }
            } else {
                boolean changed = false;
                if (isServiceRunning(app, BleScanService.class)) { stopBle(app); changed = true; }
                if (isServiceRunning(app, GattConnectService.class)) { stopGatt(app); changed = true; }
                if (changed) {
                    CtrlLog.i(TAG, allowed
                            ? "【WiFi 节电】自动控车未启用或未选设备，已停止全部蓝牙服务"
                            : "【WiFi 节电】已连接 WiFi：BLE 扫描与 GATT 连接/重连全部暂停，断开 WiFi 后自动恢复");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "【WiFi 节电】状态对齐失败：" + e.getMessage());
        }
    }

    public static void startBle(Context c) {
        Intent i = new Intent(c, BleScanService.class);
        i.setAction(BleScanService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                try { c.startForegroundService(i); }
                catch (Exception e) {
                    // Android 12+ 后台回调里起前台服务可能被拒，回退普通启动一次
                    Log.w(TAG, "【WiFi 节电】BLE 前台启动被拒，回退普通启动：" + e.getMessage());
                    c.startService(i);
                }
            } else c.startService(i);
        } catch (Exception e) { Log.w(TAG, "【WiFi 节电】启动 BLE 失败：" + e.getMessage()); }
    }

    public static void stopBle(Context c) {
        try {
            Intent i = new Intent(c, BleScanService.class);
            i.setAction(BleScanService.ACTION_STOP);
            c.startService(i);
        } catch (Exception ignored) { }
    }

    public static void startGatt(Context c) {
        Intent i = new Intent(c, GattConnectService.class);
        i.setAction(GattConnectService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                try { c.startForegroundService(i); }
                catch (Exception e) {
                    Log.w(TAG, "【WiFi 节电】GATT 前台启动被拒，回退普通启动：" + e.getMessage());
                    c.startService(i);
                }
            } else c.startService(i);
        } catch (Exception e) { Log.w(TAG, "【WiFi 节电】启动 GATT 失败：" + e.getMessage()); }
    }

    public static void stopGatt(Context c) {
        try {
            Intent i = new Intent(c, GattConnectService.class);
            i.setAction(GattConnectService.ACTION_STOP);
            c.startService(i);
        } catch (Exception ignored) { }
    }

    /** Android 5+ 只返回调用者自己应用的服务，正好用于判断本 App 的两套服务是否在跑 */
    private static boolean isServiceRunning(Context c, Class<?> cls) {
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            for (ActivityManager.RunningServiceInfo info : am.getRunningServices(Integer.MAX_VALUE)) {
                if (info.service != null && cls.getName().equals(info.service.getClassName())) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** 与 BleScanService.hasPermission 同口径：API31+ SCAN 与 CONNECT 必须同时授予 */
    private static boolean hasBtPermission(Context c) {
        if (Build.VERSION.SDK_INT >= 31) {
            return PackageManager.PERMISSION_GRANTED == c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                    && PackageManager.PERMISSION_GRANTED == c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        return Build.VERSION.SDK_INT < 23
                || PackageManager.PERMISSION_GRANTED == c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION);
    }
}
