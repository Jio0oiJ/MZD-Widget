package com.example.mzdwidget;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.location.LocationManager;
import android.content.pm.PackageManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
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

    /**
     * v1.9.82：读取当前所连 WiFi 的 SSID（去掉系统引号）；读不到返回 null。
     * 注意：Android 8.1+ 读 SSID 需要定位权限且系统定位开启，否则系统返回 &lt;unknown ssid&gt;，
     * 这里统一归为 null（未知 SSID 一律不命中白名单，按节电处理，安全默认）。
     */
    public static String currentWifiSsid(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            WifiInfo info = null;
            if (Build.VERSION.SDK_INT >= 29) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(active);
                    if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            && nc.getTransportInfo() instanceof WifiInfo) {
                        info = (WifiInfo) nc.getTransportInfo();
                    }
                }
                // 默认网络是蜂窝但 WiFi 仍连着（WiFi 无外网）时，从全部网络里找 WiFi
                if (info == null) {
                    Network[] all = cm.getAllNetworks();
                    if (all != null) {
                        for (Network n : all) {
                            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                            if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                    && nc.getTransportInfo() instanceof WifiInfo) {
                                info = (WifiInfo) nc.getTransportInfo();
                                break;
                            }
                        }
                    }
                }
            } else {
                WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) info = wm.getConnectionInfo();
            }
            String ssid = info == null ? null : normalizeSsid(info.getSSID());
            // v1.9.83：部分 ROM 上 getTransportInfo 不给 WifiInfo 或返回脱敏值，
            // 再用 WifiManager.getConnectionInfo() 兜底读一次（同样受定位权限/定位开关约束）。
            if (ssid == null) {
                WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    WifiInfo wi = wm.getConnectionInfo();
                    if (wi != null) ssid = normalizeSsid(wi.getSSID());
                }
            }
            return ssid;
        } catch (Exception e) {
            return null;
        }
    }

    /** v1.9.83：是否已获「精确位置」权限（Android 8.1+ 系统读 SSID 必须，只有大致位置仍返回 unknown） */
    public static boolean hasLocationPermission(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            return PackageManager.PERMISSION_GRANTED
                    == c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION);
        } catch (Exception e) {
            return false;
        }
    }

    /** v1.9.83：系统定位开关是否开启（读 SSID 必须先开系统定位，与 App 内权限是两回事） */
    public static boolean isLocationServiceEnabled(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
                return lm != null && lm.isLocationEnabled();
            }
            int mode = Settings.Secure.getInt(c.getContentResolver(),
                    Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF);
            return mode != Settings.Secure.LOCATION_MODE_OFF;
        } catch (Exception e) {
            return false;
        }
    }

    /** v1.9.83：读不到 SSID 的具体原因（用于界面提示，不把原因一律写成「未知」） */
    public static String ssidUnavailableReason(Context c) {
        if (!hasLocationPermission(c)) return "未授予精确定位权限";
        if (!isLocationServiceEnabled(c)) return "系统定位未开启";
        return "系统隐藏了 WiFi 名称（可能只授予了大致位置）";
    }

    private static String normalizeSsid(String ssid) {
        if (ssid == null) return null;
        String s = ssid.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty() || "<unknown ssid>".equalsIgnoreCase(s) || "unknown".equalsIgnoreCase(s)) return null;
        return s;
    }

    /** 当前所连 WiFi 是否在白名单内（读不到 SSID 时恒为 false，按节电处理） */
    public static boolean isWifiWhitelisted(Context c) {
        String ssid = currentWifiSsid(c);
        return ssid != null && Prefs.isWifiWhitelisted(c, ssid);
    }

    /** 节电闸门是否放行：开关关闭，或当前没有连 WiFi，或所连 WiFi 在白名单内，才允许调用蓝牙 */
    public static boolean bluetoothAllowed(Context c) {
        if (!Prefs.btWifiSaveEnabled(c)) return true;
        if (!isWifiConnected(c)) return true;
        return isWifiWhitelisted(c); // v1.9.82：白名单内的 WiFi 忽略节电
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
     * 按「用户方案 + 设备/权限」对齐实际运行的服务，幂等。
     * 用 ActivityManager 查本进程服务是否在跑：避免重复 start 重置 BLE 在场状态 /
     * GATT 稳定计时；服务被系统回收后再次 apply 也能补启。
     *
     * v1.9.80：WiFi 节电闸门不再决定服务启停——连 WiFi 时服务照样常驻（前台服务 + 通知保留，
     * 内部进入暂停态不做任何蓝牙操作），断开 WiFi 由服务自己的看门狗 1 秒内自动恢复。
     * 原因：停服后进程被回收、后台 startForegroundService 又被 Android 12+ 拦截，
     * 断开 WiFi 时无法重启服务，表现为通知消失且不再监控，只能重开主界面。
     */
    public static void apply(Context c) {
        Context app = c.getApplicationContext();
        int mode = Prefs.autoMode(app);
        String mac = Prefs.btMac(app);
        boolean deviceReady = mac != null && !mac.isEmpty() && BtPerms.granted(app) && Prefs.isLoggedIn(app);
        boolean allowed = bluetoothAllowed(app); // 仅用于日志说明，不再拦截服务启动
        boolean wantBle = mode == 1 && deviceReady;
        boolean wantGatt = mode == 2 && deviceReady;

        try {
            if (wantBle) {
                if (isServiceRunning(app, GattConnectService.class)) stopGatt(app);
                if (!isServiceRunning(app, BleScanService.class)) {
                    startBle(app);
                    CtrlLog.i(TAG, allowed
                            ? "【WiFi 节电】启动 BLE 扫描方案"
                            : "【WiFi 节电】已连 WiFi：BLE 服务以暂停态常驻（不扫描），断开后自动恢复");
                }
            } else if (wantGatt) {
                if (isServiceRunning(app, BleScanService.class)) stopBle(app);
                if (!isServiceRunning(app, GattConnectService.class)) {
                    startGatt(app);
                    CtrlLog.i(TAG, allowed
                            ? "【WiFi 节电】启动 GATT 连接方案"
                            : "【WiFi 节电】已连 WiFi：GATT 服务以暂停态常驻（不连接），断开后自动恢复");
                }
            } else {
                boolean changed = false;
                if (isServiceRunning(app, BleScanService.class)) { stopBle(app); changed = true; }
                if (isServiceRunning(app, GattConnectService.class)) { stopGatt(app); changed = true; }
                if (changed) {
                    CtrlLog.i(TAG, "【WiFi 节电】自动控车未启用或未选设备，已停止全部蓝牙服务");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "【WiFi 节电】状态对齐失败：" + e.getMessage());
        }
    }

    public static void startBle(Context c) {
        Intent i = new Intent(c, BleScanService.class);
        i.setAction(BleScanService.ACTION_START);
        startFgOrLog(c, i, "BLE");
    }

    public static void stopBle(Context c) {
        Intent i = new Intent(c, BleScanService.class);
        i.setAction(BleScanService.ACTION_STOP);
        stopOrLog(c, i, "BLE");
    }

    public static void startGatt(Context c) {
        Intent i = new Intent(c, GattConnectService.class);
        i.setAction(GattConnectService.ACTION_START);
        startFgOrLog(c, i, "GATT");
    }

    /**
     * v1.9.69：Android 12+ 后台网络回调里 startForegroundService 可能被系统拒绝，
     * 回退普通启动也可能再被拒；两次都失败时写 CtrlLog 便于排查，并依赖
     * MainActivity.onResume 里的 BtWifiGuard.apply() 兜底恢复。
     */
    private static void startFgOrLog(Context c, Intent i, String label) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                try { c.startForegroundService(i); }
                catch (Exception e) {
                    Log.w(TAG, "【WiFi 节电】" + label + " 前台启动被拒，回退普通启动：" + e.getMessage());
                    try { c.startService(i); }
                    catch (Exception e2) {
                        String msg = "【WiFi 节电】" + label + " 启动失败（后台限制）：" + e2.getMessage();
                        Log.w(TAG, msg);
                        CtrlLog.w(TAG, msg);
                    }
                }
            } else c.startService(i);
        } catch (Exception e) {
            String msg = "【WiFi 节电】" + label + " 启动失败：" + e.getMessage();
            Log.w(TAG, msg);
            CtrlLog.w(TAG, msg);
        }
    }

    public static void stopGatt(Context c) {
        Intent i = new Intent(c, GattConnectService.class);
        i.setAction(GattConnectService.ACTION_STOP);
        stopOrLog(c, i, "GATT");
    }

    /**
     * v1.9.75：Android 8+ 后台限制下 startService 可能抛异常被静默吞掉，ACTION_STOP 送不到，
     * 服务会继续扫描/重连。失败时退回 stopService 直接销毁：两个服务的 onDestroy 都会置 stopped、
     * 清理回调/连接，GATT 清连接前已置 stopped，不会触发断开回调误上锁。
     */
    private static void stopOrLog(Context c, Intent i, String label) {
        try {
            c.startService(i);
        } catch (Exception e) {
            Log.w(TAG, "【WiFi 节电】" + label + " 发送停止失败，改直接 stopService：" + e.getMessage());
            try { c.stopService(i); }
            catch (Exception e2) {
                String msg = "【WiFi 节电】" + label + " 停止失败：" + e2.getMessage();
                Log.w(TAG, msg);
                CtrlLog.w(TAG, msg);
            }
        }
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

}
