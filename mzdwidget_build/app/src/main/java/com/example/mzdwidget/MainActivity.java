package com.example.mzdwidget;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.net.Uri;
import android.graphics.Typeface;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** 三种方式获取凭证：Root 一键读取 / 账号密码 / 手动 Token + 车况。 */
public class MainActivity extends Activity {

    private static final String TAG = "MZDMain";
    private static final int REQ_BT_PERMISSION = 4401;
    private static final int REQ_WIFI_SSID_PERM = 4402; // v1.9.82：读当前 WiFi SSID 的定位权限
    private static final int REQ_PICK_UNLOCK_SOUND = 4410; // v1.9.50：选解锁音频文件
    private static final int REQ_PICK_LOCK_SOUND = 4411;   // v1.9.50：选上锁音频文件
    private static final long BLE_PICK_MS = 12000L; // 选设备时扫描时长
    /** v1.9.50：Spinner 最后一项为「自定义音频…」，点它触发文件选择器 */
    private static final String CUSTOM_SOUND = "自定义音频…";

    /** 常用预设色，点击即写入对应颜色输入框 */
    private static final int[] PRESET_COLORS = {
            0xFF8A1A2B, 0xFFC41230, 0xFF212121, 0xFFFFFFFF,
            0xFF1565C0, 0xFF1B8A5A, 0xFFE8871A, 0xFF607080
    };

    private EditText etPhone, etPass, etToken, etCarid;
    private TextView tvStatus, tvBtDevice, tvBleDiag, tvTitleBrand, tvPreviewBrand, tvPreviewStatus;
    private EditText etBrandText, etBrandColor, etStatusNormalColor, etStatusAlertColor;
    private Button btnLogin, btnSaveToken, btnRefresh, btnLogout, btnRootImport, btnPickBt, btnSaveAppearance, btnViewLog, btnAccessibility, btnWearDiag;

    /** v1.9.39：接收 WearRelayService 的互联诊断结果并显示在日志区 */
    private final BroadcastReceiver wearDiagReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null || !WearRelayService.ACTION_WEAR_DIAG.equals(intent.getAction())) return;
            String text = intent.getStringExtra(WearRelayService.EXTRA_WEAR_DIAG_TEXT);
            logMsg("【手环诊断】" + (text == null ? "无结果" : text));
        }
    };
    private CheckBox cbWearEnable, cbSoundEnable, cbBtWifiSave, cbBtLockTwice, cbA11yRoot;
    private Spinner spBtMode, spBleJudgeMode, spUnlockSound, spLockSound;
    private boolean btModeSpinnerInit = false; // 程序化 setSelection 时屏蔽 onItemSelected
    private TextView tvGattConnectSec, tvGattDisconnectSec, tvGattIntervalSec, tvGattReconnectSec;
    private TextView tvBtRssiValue, tvBtLockRssiValue;
    private TextView tvBtLockTwiceMs;
    private View sectionBtLockTwiceMs;
    private SeekBar sbBtRssi, sbBtLockRssi, sbBtLockTwiceMs;
    private TextView tvUnlockSound, tvLockSound;
    private boolean soundSpinnerInit = false; // 程序化 setSelection 时屏蔽 onItemSelected 回调
    private final Handler ui = new Handler(Looper.getMainLooper());

    private BluetoothLeScanner pickScanner;
    private final ScanCallback pickCb = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            BluetoothDevice d = result.getDevice();
            String mac = d.getAddress();
            if (mac == null) return;
            // 优先取广播包内的设备名：dev.getName() 读的是缓存，很多 BLE 设备为空，
            // 而后台定向扫描的名称过滤依赖广播里确实带这个名字。
            String name = "";
            try {
                if (result.getScanRecord() != null) name = result.getScanRecord().getDeviceName();
            } catch (Exception ignored) { }
            if (name == null || name.isEmpty()) {
                try { name = d.getName(); } catch (SecurityException ignored) { }
            }
            final String n = (name == null ? "" : name);
            PickedDevice old = picked.get(mac);
            String keepName = (old == null || old.name == null || old.name.isEmpty()) ? n : old.name;
            // 有效名称不被后续空包覆盖；RSSI 取最近一次。整体 put 新对象，
            // 借助 ConcurrentHashMap.put 的 happens-before 保证 binder 线程写、
            // 主线程读时可见（原先 get 再改对象字段的方式无可见性保证）。
            picked.put(mac, new PickedDevice(mac, keepName, result.getRssi()));
        }
        @Override public void onScanFailed(int errorCode) {
            ui.post(() -> logMsg("BLE 扫描失败（code=" + errorCode + "）"));
        }
    };
    /** 选设备弹窗条目：RSSI 为 dBm 负数，越大（越接近 0）信号越强 */
    private static class PickedDevice {
        final String mac;
        final String name;
        final int rssi;
        PickedDevice(String mac, String name, int rssi) {
            this.mac = mac;
            this.name = name;
            this.rssi = rssi;
        }
    }
    // v1.9.5：BLE 扫描回调在 binder 线程写、主线程读/clear，改用并发容器杜绝
    // ConcurrentModificationException / 可见性问题（原 LinkedHashMap 跨线程无同步）。
    private final ConcurrentHashMap<String, PickedDevice> picked = new ConcurrentHashMap<>();
    private ProgressDialog pickDialog;
    private AlertDialog pickResultDialog;
    private Runnable pickTimeoutRun; // v1.9.68：选设备 12 秒超时任务，取消扫描时可一并撤掉

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 已登录用户：每次进主界面刷新一次加密凭证文件（供静默解锁/上锁 APK 读取）
        if (Prefs.isLoggedIn(this)) {
            new Thread(() -> CredFile.export(getApplicationContext(),
                    Prefs.token(getApplicationContext()), Prefs.carid(getApplicationContext())),
                    "mzd-export-cred").start();
        }

        // 10 秒快刷由系统精确闹钟驱动；若「闹钟和提醒」被系统关闭则提示用户开启
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            android.app.AlarmManager am = (android.app.AlarmManager)
                    getSystemService(android.content.Context.ALARM_SERVICE);
            if (am != null && !am.canScheduleExactAlarms()) {
                logMsg("系统未允许「闹钟和提醒」，自动快刷可能被延迟，请在系统设置里开启");
            }
        }

        etPhone = findViewById(R.id.et_phone);
        etPass = findViewById(R.id.et_pass);
        etToken = findViewById(R.id.et_token);
        etCarid = findViewById(R.id.et_carid);
        tvStatus = findViewById(R.id.tv_status);
        TextView tvVersion = findViewById(R.id.tv_version);
        try {
            tvVersion.setText("v" + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName);
        } catch (Exception ignored) { }
        btnLogin = findViewById(R.id.btn_login);
        btnSaveToken = findViewById(R.id.btn_save_token);
        btnRefresh = findViewById(R.id.btn_refresh);
        btnLogout = findViewById(R.id.btn_logout);
        btnRootImport = findViewById(R.id.btn_root_import);
        cbWearEnable = findViewById(R.id.cb_wear_enable);
        btnPickBt = findViewById(R.id.btn_pick_bt);
        btnAccessibility = findViewById(R.id.btn_accessibility);
        btnWearDiag = findViewById(R.id.btn_wear_diag);
        cbA11yRoot = findViewById(R.id.cb_a11y_root);
        refreshAccessibilityButton();
        btnAccessibility.setOnClickListener(v -> {
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle("无障碍保活（可选）")
                    .setMessage("开启后跳转系统无障碍设置，找到「MZD 控车小组件」并打开。\n\n本 App 的无障碍服务仅用于保活：不读取屏幕内容、不模拟点击、不参与控车判定。不想授权可忽略，前台服务本身已在保活。")
                    .setPositiveButton("去设置", (d, w) -> {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                        } catch (Exception e) {
                            logMsg("无法打开无障碍设置：" + e.getMessage());
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        // v1.9.60：Root 找回开关 + 立即找回（su 走后台线程，避免卡 UI）
        cbA11yRoot.setChecked(Prefs.a11yRootKeep(this));
        cbA11yRoot.setOnCheckedChangeListener((v, checked) -> {
            Prefs.setA11yRootKeep(this, checked);
            if (checked) {
                A11yWatchdogReceiver.schedule(this);
                logMsg("Root 找回已开启：每 10 分钟检查无障碍权限，丢失时自动写回");
            } else {
                A11yWatchdogReceiver.cancel(this);
                logMsg("Root 找回已关闭：不再自动写回无障碍权限");
            }
        });
        findViewById(R.id.btn_a11y_restore).setOnClickListener(v -> {
            logMsg("【Root找回】开始检查…");
            new Thread(() -> {
                String r = A11yRootKeeper.restore(getApplicationContext());
                runOnUiThread(() -> {
                    logMsg("【Root找回】" + r);
                    refreshAccessibilityButton();
                });
            }, "mzd-a11y-manual").start();
        });
        // v1.9.78：HyperOS 系统侧保活设置入口
        findViewById(R.id.btn_ignore_battery).setOnClickListener(v -> requestIgnoreBatteryOpt());
        findViewById(R.id.btn_app_info).setOnClickListener(v -> openAppDetails());
        tvBtDevice = findViewById(R.id.tv_bt_device);
        tvBleDiag = findViewById(R.id.tv_ble_diag);
        refreshBleDiagText();
        tvBleDiag.setOnLongClickListener(v -> {
            Prefs.clearBleDiag(this);
            refreshBleDiagText();
            logMsg("BLE 诊断计数已清空");
            return true;
        });

        tvTitleBrand = findViewById(R.id.tv_title_brand);
        tvPreviewBrand = findViewById(R.id.tv_preview_brand);
        tvPreviewStatus = findViewById(R.id.tv_preview_status);
        etBrandText = findViewById(R.id.et_brand_text);
        etBrandColor = findViewById(R.id.et_brand_color);
        etStatusNormalColor = findViewById(R.id.et_status_normal_color);
        etStatusAlertColor = findViewById(R.id.et_status_alert_color);
        btnSaveAppearance = findViewById(R.id.btn_save_appearance);
        btnViewLog = findViewById(R.id.btn_view_log);

        setupAppearance();

        etPhone.setText(Prefs.phone(this));
        // token 用星号占位显示，不回显明文；真实 token 仅保存在本地 Prefs
        etToken.setText(Prefs.token(this).isEmpty() ? "" : "****************");
        etCarid.setText(Prefs.carid(this));
        refreshStatusText();
        // v1.9.18：低电压复核确认后，后台会拉起本界面并带电压参数；这里负责弹警示窗。
        handleLowVoltageIntent(getIntent());

        btnRootImport.setOnClickListener(v -> doRootImport());
        btnLogin.setOnClickListener(v -> doLogin());
        btnSaveToken.setOnClickListener(v -> doSaveToken());
        btnRefresh.setOnClickListener(v -> doRefresh());
        btnViewLog.setOnClickListener(v -> showCtrlLogDialog());
        // v1.9.39：手环互联诊断——把服务未起来/节点不可见/权限未授予统一回报到日志区
        btnWearDiag.setOnClickListener(v -> {
            Intent i = new Intent(this, WearRelayService.class);
            i.setAction(WearRelayService.ACTION_WEAR_DIAG);
            try {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                else startService(i);
                logMsg("已发起手环互联诊断，结果稍后显示在指令日志。");
            } catch (Exception e) {
                logMsg("发起诊断失败：" + e.getMessage());
            }
        });
        btnLogout.setOnClickListener(v -> {
            Prefs.clear(this);
            onCredentialChanged();
            stopWearRelayService(); // v1.9.58：退出登录同时停手环转发，避免无凭证后台空转
            etToken.setText(""); etCarid.setText(""); etPass.setText("");
            refreshStatusText();
            refreshWidget();
            logMsg("已清除凭证");
        });

        // BLE / GATT 合并为一个二级页，方案用下拉切换，阈值全部改为拖动
        setupBluetoothAuto();

        // v1.9.25：手环遥控开关。默认关，需用户主动开；开启即常驻监听手环指令。
        cbWearEnable.setChecked(Prefs.wearEnabled(this));
        cbWearEnable.setOnCheckedChangeListener((v, checked) -> {
            Prefs.setWearEnabled(this, checked);
            if (checked) {
                if (!Prefs.isLoggedIn(this)) logMsg("手环遥控已开启：请先在主界面登录车辆账号");
                startWearRelayService();
                logMsg("手环遥控已开启（需手环快应用同包名同签名）");
            } else {
                stopWearRelayService();
                logMsg("手环遥控已关闭");
            }
        });
        if (Prefs.wearEnabled(this)) startWearRelayService();

        setupSound();
        setupNavigation();
    }

    /* ==================== 蓝牙自动控车：BLE / GATT 合并设置 ==================== */

    private void setupBluetoothAuto() {
        spBtMode = findViewById(R.id.sp_bt_mode);
        ArrayAdapter<String> modeAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"关闭自动控车", "BLE 扫描方案", "GATT 连接方案"});
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spBtMode.setAdapter(modeAdapter);

        // v1.9.87：BLE 判定方式二选一（趋势判定 / 达标判定）
        spBleJudgeMode = findViewById(R.id.sp_ble_judge_mode);
        ArrayAdapter<String> judgeAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"趋势判定（3 点均值 + 斜率）", "达标判定（跨阈值 + 采样均值）"});
        judgeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spBleJudgeMode.setAdapter(judgeAdapter);
        spBleJudgeMode.setSelection(Prefs.bleJudgeMode(this), false);
        updateBleJudgeHint(Prefs.bleJudgeMode(this));
        spBleJudgeMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                Prefs.setBleJudgeMode(MainActivity.this, pos == 1 ? 1 : 0);
                updateBleJudgeHint(pos == 1 ? 1 : 0);
                logMsg("BLE 判定方式已切换为：" + (pos == 1 ? "达标判定（跨阈值后采 N 点求均值）" : "趋势判定（3 点均值 + 斜率）"));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        // v1.9.88：达标判定采样次数滑块（3~30 次，默认 10）
        TextView tvGateCount = findViewById(R.id.tv_ble_gate_count);
        SeekBar sbGateCount = findViewById(R.id.sb_ble_gate_count);
        sbGateCount.setMax(27);
        int gateCount = Prefs.bleGateCount(this);
        sbGateCount.setProgress(gateCount - 3);
        tvGateCount.setText(gateCount + " 次（" + String.format("%.1f", gateCount * 0.3) + " 秒）");
        sbGateCount.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser) tvGateCount.setText((progress + 3) + " 次（"
                        + String.format("%.1f", (progress + 3) * 0.3) + " 秒）");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int val = s.getProgress() + 3;
                Prefs.setBleGateCount(MainActivity.this, val);
                tvGateCount.setText(val + " 次（" + String.format("%.1f", val * 0.3) + " 秒）");
                updateBleJudgeHint(Prefs.bleJudgeMode(MainActivity.this));
                logMsg("BLE 达标判定采样次数已更新：" + val + " 次（约 " + String.format("%.1f", val * 0.3) + " 秒）");
            }
        });

        tvBtRssiValue = findViewById(R.id.tv_bt_rssi_value);
        tvBtLockRssiValue = findViewById(R.id.tv_bt_lock_rssi_value);
        sbBtRssi = findViewById(R.id.sb_bt_rssi);
        sbBtLockRssi = findViewById(R.id.sb_bt_lock_rssi);
        setupBtRssiSliders();

        tvGattConnectSec = findViewById(R.id.tv_gatt_connect_sec);
        tvGattDisconnectSec = findViewById(R.id.tv_gatt_disconnect_sec);
        tvGattIntervalSec = findViewById(R.id.tv_gatt_interval_sec);
        setupGattSlider(R.id.sb_gatt_connect, R.id.tv_gatt_connect_sec,
                Prefs.gattConnectSec(this), 1, 30, "秒", v -> {
                    Prefs.setGattConnectSec(this, v);
                    tvGattConnectSec.setText(v + " 秒");
                });
        setupGattSlider(R.id.sb_gatt_disconnect, R.id.tv_gatt_disconnect_sec,
                Prefs.gattDisconnectSec(this), 1, 60, "秒", v -> {
                    Prefs.setGattDisconnectSec(this, v);
                    tvGattDisconnectSec.setText(v + " 秒");
                });
        setupGattSlider(R.id.sb_gatt_interval, R.id.tv_gatt_interval_sec,
                Prefs.gattIntervalSec(this), 10, 300, "秒", v -> {
                    Prefs.setGattIntervalSec(this, v);
                    tvGattIntervalSec.setText(v + " 秒");
                });
        tvGattReconnectSec = findViewById(R.id.tv_gatt_reconnect_sec);
        setupGattSlider(R.id.sb_gatt_reconnect, R.id.tv_gatt_reconnect_sec,
                Prefs.gattReconnectSec(this), 3, 60, "秒", v -> {
                    Prefs.setGattReconnectSec(this, v);
                    tvGattReconnectSec.setText(v + " 秒");
                });

        refreshBtDeviceText();

        // v1.9.57：全局 WiFi 节电开关（对 BLE / GATT 两套方案同时生效），切换即对齐服务
        cbBtWifiSave = findViewById(R.id.cb_bt_wifi_save);
        cbBtWifiSave.setChecked(Prefs.btWifiSaveEnabled(this));
        refreshBtWifiState();
        cbBtWifiSave.setOnCheckedChangeListener((v, checked) -> {
            Prefs.setBtWifiSaveEnabled(this, checked);
            refreshBtWifiState();
            BtWifiGuard.apply(this);
            logMsg(checked
                    ? "WiFi 节电已开启：连 WiFi 暂停 BLE/GATT 全部蓝牙调用，断开后自动恢复"
                    : "WiFi 节电已关闭：蓝牙自动控车不再受 WiFi 影响");
        });

        // v1.9.82：WiFi 节电 SSID 白名单——白名单内的 WiFi 忽略节电
        findViewById(R.id.btn_wifi_whitelist_add).setOnClickListener(v -> onAddCurrentWifiClicked());
        findViewById(R.id.btn_wifi_whitelist_manual).setOnClickListener(v -> showManualWifiSsidDialog());
        findViewById(R.id.btn_wifi_whitelist_clear).setOnClickListener(v -> confirmClearWifiWhitelist());
        refreshWhitelistUi();

        // v1.9.59：自动上锁连按开关（BLE/GATT 共用，即时生效，无需重启服务）
        // v1.9.64：每下间隔可调 1000~4000ms，默认 2000ms
        // v1.9.81：自动上锁由两下改为三下（共三下，每下间隔按滑块）
        cbBtLockTwice = findViewById(R.id.cb_bt_lock_twice);
        cbBtLockTwice.setChecked(Prefs.btLockTwice(this));
        sectionBtLockTwiceMs = findViewById(R.id.section_bt_lock_twice_ms);
        tvBtLockTwiceMs = findViewById(R.id.tv_bt_lock_twice_ms);
        sbBtLockTwiceMs = findViewById(R.id.sb_bt_lock_twice_ms);
        sbBtLockTwiceMs.setMax(3000); // 4000 - 1000
        int lockGapMs = Prefs.btLockTwiceMs(this);
        sbBtLockTwiceMs.setProgress(lockGapMs - 1000);
        tvBtLockTwiceMs.setText(lockGapMs + " ms");
        sectionBtLockTwiceMs.setVisibility(cbBtLockTwice.isChecked() ? View.VISIBLE : View.GONE);
        sbBtLockTwiceMs.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser) tvBtLockTwiceMs.setText((progress + 1000) + " ms");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int val = s.getProgress() + 1000;
                Prefs.setBtLockTwiceMs(MainActivity.this, val);
                tvBtLockTwiceMs.setText(val + " ms");
                logMsg("自动上锁三下间隔已更新：" + val + " ms");
            }
        });
        cbBtLockTwice.setOnCheckedChangeListener((v, checked) -> {
            Prefs.setBtLockTwice(this, checked);
            sectionBtLockTwiceMs.setVisibility(checked ? View.VISIBLE : View.GONE);
            logMsg(checked
                    ? "自动上锁三下已开启：第一下锁车后每隔 " + Prefs.btLockTwiceMs(this) + " ms 再补发，共三下"
                    : "自动上锁三下已关闭：每次自动上锁只发一次锁车指令");
        });

        // v1.9.65：手动测试连按锁车（真实下发锁车指令，按当前滑块间隔；v1.9.81 起为三下）
        findViewById(R.id.btn_bt_lock_twice_test).setOnClickListener(v -> {
            if (!Prefs.isLoggedIn(this)) { logMsg("【三下测试】请先获取凭证"); return; }
            int gap = Prefs.btLockTwiceMs(this);
            if (CarActions.testTripleLock(getApplicationContext())) {
                logMsg("【三下测试】已发起：共三下，间隔 " + gap + " ms，结果见指令日志");
            } else {
                logMsg("【三下测试】正在执行或凭证无效，本次未发起");
            }
        });

        // v1.9.85：BLE 熄屏首信号亮屏保活——开关 + 保持时长滑块（1~30 秒，默认 10 秒）
        CheckBox cbWake = findViewById(R.id.cb_ble_wake_screen);
        LinearLayout secWake = findViewById(R.id.section_ble_wake_screen);
        TextView tvWakeSec = findViewById(R.id.tv_ble_wake_screen_sec);
        SeekBar sbWakeSec = findViewById(R.id.sb_ble_wake_screen_sec);
        cbWake.setChecked(Prefs.bleWakeScreenEnabled(this));
        sbWakeSec.setMax(29); // 30 - 1
        int wakeSec = Prefs.bleWakeScreenSec(this);
        sbWakeSec.setProgress(wakeSec - 1);
        tvWakeSec.setText(wakeSec + " 秒");
        secWake.setVisibility(cbWake.isChecked() ? View.VISIBLE : View.GONE);
        sbWakeSec.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser) tvWakeSec.setText((progress + 1) + " 秒");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int val = s.getProgress() + 1;
                Prefs.setBleWakeScreenSec(MainActivity.this, val);
                tvWakeSec.setText(val + " 秒");
                logMsg("BLE 熄屏亮屏保持时间已更新：" + val + " 秒");
            }
        });
        // v1.9.86：触发亮屏的信号间隔（1~30 秒，默认 3 秒）
        TextView tvWakeGap = findViewById(R.id.tv_ble_wake_screen_gap);
        SeekBar sbWakeGap = findViewById(R.id.sb_ble_wake_screen_gap);
        sbWakeGap.setMax(29);
        int wakeGap = Prefs.bleWakeScreenGapSec(this);
        sbWakeGap.setProgress(wakeGap - 1);
        tvWakeGap.setText(wakeGap + " 秒");
        sbWakeGap.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser) tvWakeGap.setText((progress + 1) + " 秒");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int val = s.getProgress() + 1;
                Prefs.setBleWakeScreenGapSec(MainActivity.this, val);
                tvWakeGap.setText(val + " 秒");
                logMsg("BLE 熄屏亮屏触发间隔已更新：" + val + " 秒");
            }
        });
        cbWake.setOnCheckedChangeListener((v, checked) -> {
            Prefs.setBleWakeScreenEnabled(MainActivity.this, checked);
            secWake.setVisibility(checked ? View.VISIBLE : View.GONE);
            logMsg(checked
                    ? "BLE 熄屏首信号亮屏已开启：熄屏从无信号到扫到信号时亮屏并保持 " + Prefs.bleWakeScreenSec(MainActivity.this) + " 秒"
                    : "BLE 熄屏首信号亮屏已关闭");
        });

        btnPickBt.setOnClickListener(v -> {
            if (!hasBtPermission()) { requestBtPermission(); return; }
            startBleDevicePicker();
        });

        int mode = Prefs.autoMode(this);
        btModeSpinnerInit = true;
        spBtMode.setSelection(mode == 1 ? 1 : (mode == 2 ? 2 : 0), false);
        btModeSpinnerInit = false;
        updateBtModeSections(mode);
        spBtMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                applyBtMode(pos == 1 ? 1 : (pos == 2 ? 2 : 0));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        // v1.9.57：服务被系统回收后重新进入界面，统一走全局闸门（含 WiFi 节电判断）
        BtWifiGuard.apply(this);
    }

    /** 设置页实时展示节电闸门状态：连 WiFi 时明确告知蓝牙已暂停，白名单内则提示忽略节电 */
    private void refreshBtWifiState() {
        TextView tv = findViewById(R.id.tv_bt_wifi_state);
        if (tv == null) return;
        if (!Prefs.btWifiSaveEnabled(this)) {
            tv.setText("节电已关闭 · 蓝牙自动控车不受 WiFi 影响");
        } else if (BtWifiGuard.isWifiConnected(this)) {
            String ssid = BtWifiGuard.currentWifiSsid(this);
            if (ssid == null) {
                // v1.9.83：明确告知为什么读不到，而不是笼统显示「未知名称」
                tv.setText("当前已连 WiFi · 读不到名称（" + BtWifiGuard.ssidUnavailableReason(this)
                        + "），按节电暂停处理。请授予本 App「精确位置」权限并打开系统定位，回到本页自动重读；"
                        + "未修复前手动输入的白名单也匹配不上");
            } else if (Prefs.isWifiWhitelisted(this, ssid)) {
                tv.setText("当前已连 WiFi「" + ssid + "」· 在白名单内，忽略节电，蓝牙自动控车正常启用");
            } else {
                tv.setText("当前已连 WiFi「" + ssid + "」· 不在白名单，BLE 扫描与 GATT 连接/重连已暂停（省电）");
            }
        } else {
            tv.setText("当前未连 WiFi · 蓝牙自动控车正常启用");
        }
    }

    /**
     * v1.9.82：WiFi 白名单「添加当前 WiFi」——缺定位权限先申请（Android 8.1+ 读 SSID 必须有定位权限且系统定位开启）。
     * v1.9.83：修复 Android 12+ 只申请 FINE_LOCATION 会被系统直接忽略、永远拿不到授权的问题：
     * 必须 FINE + COARSE 一起申请；同时先查系统定位开关，关着就引导去打开。
     */
    private void onAddCurrentWifiClicked() {
        if (!BtWifiGuard.hasLocationPermission(this)) {
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_WIFI_SSID_PERM);
            return;
        }
        if (!BtWifiGuard.isLocationServiceEnabled(this)) {
            promptOpenLocationSettings();
            return;
        }
        addCurrentWifiToWhitelist();
    }

    /** v1.9.83：系统定位未开启——读 SSID 必须开定位，引导去系统设置打开 */
    private void promptOpenLocationSettings() {
        logMsg("系统定位未开启，无法读取当前 WiFi 名称；请在系统设置中打开定位");
        new AlertDialog.Builder(this)
                .setTitle("需要开启系统定位")
                .setMessage("Android 读取当前 WiFi 名称要求系统定位处于开启状态。请打开系统定位后，再点「添加当前 WiFi」（本 App 不使用定位做其他事）。")
                .setPositiveButton("去打开定位", (d, w) -> {
                    try {
                        startActivity(new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                    } catch (Exception e) {
                        logMsg("无法打开定位设置：" + e.getMessage());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** v1.9.83：定位权限被拒——引导去应用详情页手动授予精确位置 */
    private void promptOpenAppSettingsForLocation() {
        new AlertDialog.Builder(this)
                .setTitle("需要「精确位置」权限")
                .setMessage("Android 读取当前 WiFi 名称必须授予本 App「精确位置」权限（只给「大致位置」系统仍会隐藏名称）。请在应用详情 → 权限 → 位置信息中选择「精确」。")
                .setPositiveButton("去应用设置", (d, w) -> {
                    try {
                        Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        i.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Exception e) {
                        logMsg("无法打开应用设置：" + e.getMessage());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** v1.9.82：读取当前 WiFi SSID 并加入白名单；读不到（无权限/定位关闭/系统脱敏）时提示具体原因 */
    private void addCurrentWifiToWhitelist() {
        if (!BtWifiGuard.isWifiConnected(this)) {
            logMsg("当前未连接 WiFi，无法读取 SSID；请先连上目标 WiFi，或点「手动输入 SSID」添加");
            return;
        }
        String ssid = BtWifiGuard.currentWifiSsid(this);
        if (ssid == null) {
            String why = BtWifiGuard.ssidUnavailableReason(this);
            logMsg("读取不到当前 WiFi 名称：" + why + "；修复前手动输入的白名单也匹配不上");
            refreshBtWifiState();
            if (!BtWifiGuard.hasLocationPermission(this)) {
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION
                }, REQ_WIFI_SSID_PERM);
            } else if (!BtWifiGuard.isLocationServiceEnabled(this)) {
                promptOpenLocationSettings();
            }
            return;
        }
        addWifiSsidToWhitelist(ssid);
    }

    /** 写入白名单并刷新界面/状态/服务；返回 true=新增，false=已存在 */
    private boolean addWifiSsidToWhitelist(String raw) {
        String ssid = raw == null ? "" : raw.trim();
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            ssid = ssid.substring(1, ssid.length() - 1).trim();
        }
        if (ssid.isEmpty()) {
            logMsg("SSID 为空，未添加");
            return false;
        }
        boolean added = Prefs.addWifiWhitelist(this, ssid);
        refreshWhitelistUi();
        refreshBtWifiState();
        BtWifiGuard.apply(this);
        logMsg(added
                ? "WiFi 白名单已添加「" + ssid + "」：连该 WiFi 时忽略节电，蓝牙自动控车正常启用"
                : "WiFi 白名单已存在「" + ssid + "」，无需重复添加");
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            logMsg("提示：未授予定位权限，系统会隐藏当前 WiFi 名称，白名单需授予定位权限才能匹配生效");
        }
        return added;
    }

    /** v1.9.82：手动输入 SSID 添加（读不到当前 SSID、或要提前添加家里/常去 WiFi 时用） */
    private void showManualWifiSsidDialog() {
        final EditText et = new EditText(this);
        et.setHint("WiFi 名称（区分大小写）");
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("手动添加 WiFi 白名单")
                .setView(et)
                .setPositiveButton("添加", (d, w) -> addWifiSsidToWhitelist(et.getText().toString()))
                .setNegativeButton("取消", null)
                .show();
    }

    /** v1.9.82：清空白名单（需确认） */
    private void confirmClearWifiWhitelist() {
        if (Prefs.wifiWhitelist(this).isEmpty()) {
            logMsg("WiFi 白名单本来就是空的");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清空 WiFi 白名单")
                .setMessage("清空后所有 WiFi 都会触发节电暂停，确定清空？")
                .setPositiveButton("清空", (d, w) -> {
                    Prefs.clearWifiWhitelist(this);
                    refreshWhitelistUi();
                    refreshBtWifiState();
                    BtWifiGuard.apply(this);
                    logMsg("WiFi 白名单已清空");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** v1.9.82：刷新 WiFi 白名单列表与清空按钮显隐 */
    private void refreshWhitelistUi() {
        TextView tv = findViewById(R.id.tv_wifi_whitelist);
        LinearLayout ll = findViewById(R.id.ll_wifi_whitelist);
        View clear = findViewById(R.id.btn_wifi_whitelist_clear);
        if (tv == null || ll == null) return;
        java.util.List<String> list = new ArrayList<>(Prefs.wifiWhitelist(this));
        Collections.sort(list);
        ll.removeAllViews();
        if (list.isEmpty()) {
            tv.setText("白名单：空（连任何 WiFi 都触发节电暂停）");
            if (clear != null) clear.setVisibility(View.GONE);
            return;
        }
        tv.setText("白名单（" + list.size() + " 个，连这些 WiFi 时忽略节电）：");
        if (clear != null) clear.setVisibility(View.VISIBLE);
        for (final String ssid : list) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(ssid);
            name.setTextSize(13);
            name.setTextColor(0xFF444444);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button rm = new Button(this);
            rm.setText("移除");
            rm.setTextSize(12);
            rm.setAllCaps(false);
            rm.setMinHeight(0);
            rm.setMinimumHeight(0);
            rm.setPadding(24, 0, 24, 0);
            rm.setOnClickListener(v -> {
                Prefs.removeWifiWhitelist(MainActivity.this, ssid);
                refreshWhitelistUi();
                refreshBtWifiState();
                BtWifiGuard.apply(MainActivity.this);
                logMsg("WiFi 白名单已移除「" + ssid + "」");
            });
            row.addView(name);
            row.addView(rm);
            ll.addView(row);
        }
    }

    /** 下拉切换方案：0=关闭 1=BLE 2=GATT，两套服务互斥 */
    private void applyBtMode(int mode) {
        if (btModeSpinnerInit) return;
        if (mode != 0) {
            if (!hasBtPermission()) {
                requestBtPermission();
                rollbackBtModeSpinner();
                return;
            }
            String mac = Prefs.btMac(this);
            if (mac == null || mac.isEmpty()) {
                rollbackBtModeSpinner();
                logMsg("请先选择蓝牙设备");
                return;
            }
        }
        int old = Prefs.autoMode(this);
        if (old == mode) { updateBtModeSections(mode); return; }

        Prefs.setAutoMode(this, mode);
        // v1.9.57：闩锁按方案独立重置；服务启停统一交给全局闸门（含 WiFi 节电判断）
        if (mode == 1) Prefs.setBleUnlockLatched(this, false);
        else if (mode == 2) Prefs.setGattUnlockLatched(this, false);
        BtWifiGuard.apply(this);
        String msg = mode == 1 ? "已切到 BLE 扫描方案（GATT 连接判定已关闭）"
                : (mode == 2 ? "已切到 GATT 连接判定方案（BLE 扫描已关闭）" : "自动控车已关闭");
        if (mode != 0 && !BtWifiGuard.bluetoothAllowed(this)) {
            msg += "；当前连着 WiFi 且开启节电，蓝牙已暂停，断开后自动恢复";
        }
        logMsg(msg);
        updateBtModeSections(mode);
    }

    private void rollbackBtModeSpinner() {
        btModeSpinnerInit = true;
        int m = Prefs.autoMode(this);
        spBtMode.setSelection(m == 1 ? 1 : (m == 2 ? 2 : 0), false);
        btModeSpinnerInit = false;
        updateBtModeSections(m);
    }

    /** v1.9.87：说明当前 BLE 判定方式的具体规则 */
    private void updateBleJudgeHint(int mode) {
        TextView hint = findViewById(R.id.tv_ble_judge_hint);
        int n = Prefs.bleGateCount(this);
        hint.setText(mode == 1
                ? "达标判定：每 0.3 秒采一个信号（RSSI 数值越大越靠近，如 -60 强于 -70）。信号由弱变强跨越解锁阈值后，连采 " + n
                  + " 个信号，均值 > 解锁阈值才解锁；由强变弱跨越上锁阈值后，连采 " + n
                  + " 个信号，均值 < 上锁阈值才上锁。窗口内跌回反侧即作废重来。静默消失不锁车。"
                : "趋势判定（当前默认）：每 0.3 秒采样，3 点均值去抖；均值达到解锁阈值且斜率不下降才解锁，跌破上锁阈值且持续走低才上锁。WiFi 节电由上方全局开关统一控制。");
        findViewById(R.id.section_ble_gate_count).setVisibility(mode == 1 ? View.VISIBLE : View.GONE);
    }

    /** 选中哪套方案就只显示哪套的阈值选项 */
    private void updateBtModeSections(int mode) {
        findViewById(R.id.section_ble).setVisibility(mode == 1 ? View.VISIBLE : View.GONE);
        findViewById(R.id.section_gatt).setVisibility(mode == 2 ? View.VISIBLE : View.GONE);
        findViewById(R.id.tv_bt_mode_hint).setVisibility(mode == 0 ? View.VISIBLE : View.GONE);
    }

    private void setupBtRssiSliders() {
        setupRssiSlider(sbBtRssi, tvBtRssiValue, Prefs.btRssiThreshold(this), v -> {
            Prefs.setBtRssiThreshold(this, v);
            refreshBtLockSlider(); // 解锁阈值下移会钳低下锁阈值，滑块同步到生效值
            logMsg("BLE 阈值已更新：解锁 " + v + " dBm");
        });
        setupRssiSlider(sbBtLockRssi, tvBtLockRssiValue, Prefs.btLockRssiThreshold(this), v -> {
            Prefs.setBtLockRssiThreshold(this, v);
            refreshBtLockSlider(); // 回读钳制后的生效值，避免显示与判定不一致
            logMsg("BLE 阈值已更新：上锁 " + Prefs.btLockRssiThreshold(this) + " dBm");
        });
    }

    /** RSSI 固定 -100 ~ -30 dBm，progress = dbm + 100 */
    private void setupRssiSlider(SeekBar sb, TextView tv, int current, RssiSeekCb cb) {
        int v = Math.max(-100, Math.min(-30, current));
        sb.setMax(70);
        sb.setProgress(v + 100);
        tv.setText(v + " dBm");
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                tv.setText((progress - 100) + " dBm");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int dbm = s.getProgress() - 100;
                tv.setText(dbm + " dBm");
                cb.onValue(dbm);
            }
        });
    }

    private void refreshBtLockSlider() {
        if (sbBtLockRssi == null) return;
        int v = Prefs.btLockRssiThreshold(this);
        sbBtLockRssi.setProgress(v + 100);
        tvBtLockRssiValue.setText(v + " dBm");
    }

    private interface RssiSeekCb { void onValue(int dbm); }

    /** SeekBar progress = 值 - min，读取/展示统一换算 */
    private void setupGattSlider(int sbId, int tvId, int current, int min, int max,
                                 String unit, GattSeekCb cb) {
        SeekBar sb = findViewById(sbId);
        sb.setMax(max - min);
        sb.setProgress(current - min);
        ((TextView) findViewById(tvId)).setText(current + " " + unit);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                int val = progress + min;
                ((TextView) findViewById(tvId)).setText(val + " " + unit);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                int val = s.getProgress() + min;
                ((TextView) findViewById(tvId)).setText(val + " " + unit);
                cb.onValue(val);
                logMsg("GATT 判定参数已更新");
            }
        });
    }

    private interface GattSeekCb { void onValue(int v); }

    /* ==================== v1.9.51：首页 → 二级设置页导航 ==================== */
    private int currentPageId = 0; // 0 = 首页
    private int[] navPageIds;
    private ScrollView navScroll;
    private View navHome, navBar;

    private void setupNavigation() {
        navScroll = findViewById(R.id.main_scroll);
        navHome = findViewById(R.id.page_home);
        navBar = findViewById(R.id.nav_bar);
        navPageIds = new int[]{
                R.id.page_appearance, R.id.page_account, R.id.page_ble,
                R.id.page_wear, R.id.page_sound, R.id.page_advanced
        };
        int[] entryIds = {
                R.id.btn_go_appearance, R.id.btn_go_account, R.id.btn_go_ble,
                R.id.btn_go_wear, R.id.btn_go_sound, R.id.btn_go_advanced
        };
        String[] titles = {
                "桌面组件外观", "账号与凭证", "蓝牙自动控车",
                "手环遥控", "提示音", "保活与日志"
        };
        for (int i = 0; i < entryIds.length; i++) {
            final int idx = i;
            findViewById(entryIds[i]).setOnClickListener(v -> openPage(pageIds(idx), titles[idx]));
        }
        findViewById(R.id.btn_nav_back).setOnClickListener(v -> goHome());
    }

    private int pageIds(int idx) {
        return navPageIds[idx];
    }

    private void openPage(int pageId, String title) {
        navHome.setVisibility(View.GONE);
        for (int id : navPageIds) {
            findViewById(id).setVisibility(id == pageId ? View.VISIBLE : View.GONE);
        }
        ((TextView) findViewById(R.id.tv_nav_title)).setText(title);
        navBar.setVisibility(View.VISIBLE);
        currentPageId = pageId;
        navScroll.scrollTo(0, 0);
    }

    private void goHome() {
        for (int id : navPageIds) findViewById(id).setVisibility(View.GONE);
        navHome.setVisibility(View.VISIBLE);
        navBar.setVisibility(View.GONE);
        currentPageId = 0;
        navScroll.scrollTo(0, 0);
    }

    @Override
    public void onBackPressed() {
        if (currentPageId != 0) {
            goHome();
            return;
        }
        super.onBackPressed();
    }

    /* ==================== v1.9.50：解锁/上锁提示音设置 ==================== */

    private void setupSound() {
        cbSoundEnable = findViewById(R.id.cb_sound_enable);
        spUnlockSound = findViewById(R.id.sp_unlock_sound);
        spLockSound = findViewById(R.id.sp_lock_sound);
        tvUnlockSound = findViewById(R.id.tv_unlock_sound);
        tvLockSound = findViewById(R.id.tv_lock_sound);

        // Spinner 选项 = 内置音效名 + 末项「自定义音频…」
        final String[] items = new String[BeepHelper.builtinCount() + 1];
        for (int i = 0; i < BeepHelper.builtinCount(); i++) items[i] = BeepHelper.builtinName(i);
        items[items.length - 1] = CUSTOM_SOUND;
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spUnlockSound.setAdapter(adapter);
        spLockSound.setAdapter(adapter);

        cbSoundEnable.setChecked(Prefs.soundEnabled(this));
        cbSoundEnable.setOnCheckedChangeListener((v, checked) -> {
            Prefs.setSoundEnabled(this, checked);
            logMsg(checked ? "解锁/上锁提示音已开启" : "解锁/上锁提示音已关闭（低电压报警仍会响）");
        });

        bindSoundSpinner(spUnlockSound, tvUnlockSound, true);
        bindSoundSpinner(spLockSound, tvLockSound, false);

        findViewById(R.id.btn_unlock_sound_test).setOnClickListener(v ->
                BeepHelper.preview(this, Prefs.unlockSound(this)));
        findViewById(R.id.btn_lock_sound_test).setOnClickListener(v ->
                BeepHelper.preview(this, Prefs.lockSound(this)));
    }

    private void bindSoundSpinner(Spinner sp, TextView tv, boolean isUnlock) {
        String v = isUnlock ? Prefs.unlockSound(this) : Prefs.lockSound(this);
        refreshSoundLabel(tv, v);
        int sel = soundPosition(v);
        soundSpinnerInit = true;
        sp.setSelection(sel, false);
        soundSpinnerInit = false;
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (soundSpinnerInit) return;
                int last = BeepHelper.builtinCount();
                if (pos == last) {
                    // 选「自定义音频…」：打开系统文件选择器；取消则回退到原值
                    pickSoundFile(isUnlock ? REQ_PICK_UNLOCK_SOUND : REQ_PICK_LOCK_SOUND);
                    soundSpinnerInit = true;
                    sp.setSelection(soundPosition(isUnlock ? Prefs.unlockSound(MainActivity.this)
                            : Prefs.lockSound(MainActivity.this)), false);
                    soundSpinnerInit = false;
                    return;
                }
                String val = String.valueOf(pos);
                if (isUnlock) Prefs.setUnlockSound(MainActivity.this, val);
                else Prefs.setLockSound(MainActivity.this, val);
                refreshSoundLabel(tv, val);
                logMsg((isUnlock ? "解锁" : "上锁") + "音效已设为「" + BeepHelper.builtinName(pos) + "」");
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
    }

    private int soundPosition(String v) {
        try {
            int id = Integer.parseInt(v.trim());
            if (id >= 0 && id < BeepHelper.builtinCount()) return id;
        } catch (NumberFormatException ignored) { }
        return BeepHelper.builtinCount(); // 自定义 → 末项
    }

    private void refreshSoundLabel(TextView tv, String v) {
        tv.setText("当前：" + BeepHelper.soundLabel(v));
    }

    private void pickSoundFile(int reqCode) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, reqCode);
        } catch (Exception e) {
            logMsg("无法打开音频文件选择器：" + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int reqCode, int resultCode, Intent data) {
        super.onActivityResult(reqCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        boolean unlock = (reqCode == REQ_PICK_UNLOCK_SOUND);
        if (!unlock && reqCode != REQ_PICK_LOCK_SOUND) return;
        try {
            // 持久化读取授权：重启手机/App 后仍能播放这个文件
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception e) {
            logMsg("音频文件授权失败，重启后可能需重新选择：" + e.getMessage());
        }
        String val = uri.toString();
        if (unlock) {
            Prefs.setUnlockSound(this, val);
            refreshSoundLabel(tvUnlockSound, val);
            soundSpinnerInit = true;
            spUnlockSound.setSelection(BeepHelper.builtinCount(), false);
            soundSpinnerInit = false;
        } else {
            Prefs.setLockSound(this, val);
            refreshSoundLabel(tvLockSound, val);
            soundSpinnerInit = true;
            spLockSound.setSelection(BeepHelper.builtinCount(), false);
            soundSpinnerInit = false;
        }
        logMsg((unlock ? "解锁" : "上锁") + "音效已设为自定义音频：" + BeepHelper.soundLabel(val));
        BeepHelper.preview(this, val); // 选完即试听
    }

    /* ==================== 桌面组件外观设置 ==================== */

    private void setupAppearance() {
        // 载入已保存的外观
        etBrandText.setText(Prefs.brandText(this));
        etBrandColor.setText(hex(Prefs.brandColor(this)));
        etStatusNormalColor.setText(hex(Prefs.statusNormalColor(this)));
        etStatusAlertColor.setText(hex(Prefs.statusAlertColor(this)));

        // 预设色块
        buildColorRow(R.id.row_brand_color, etBrandColor);
        buildColorRow(R.id.row_status_normal_color, etStatusNormalColor);
        buildColorRow(R.id.row_status_alert_color, etStatusAlertColor);

        // 输入时即时预览
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { updateAppearancePreview(); }
        };
        etBrandText.addTextChangedListener(watcher);
        etBrandColor.addTextChangedListener(watcher);
        etStatusNormalColor.addTextChangedListener(watcher);
        etStatusAlertColor.addTextChangedListener(watcher);

        btnSaveAppearance.setOnClickListener(v -> saveAppearance());
        updateAppearancePreview();
        refreshTitleBrand();
    }

    /** 生成一排可点击的预设色块，点击写入目标输入框 */
    private void buildColorRow(int rowId, final EditText target) {
        LinearLayout row = findViewById(rowId);
        if (row == null) return;
        int size = dp(30), gap = dp(10);
        for (final int color : PRESET_COLORS) {
            android.widget.ImageView sw = new android.widget.ImageView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMargins(0, 0, gap, 0);
            sw.setLayoutParams(lp);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(color);
            gd.setCornerRadius(dp(6));
            gd.setStroke(dp(1), 0xFFB0B0B0);
            sw.setImageDrawable(gd);
            sw.setContentDescription(hex(color));
            sw.setOnClickListener(v -> {
                target.setText(hex(color));
                updateAppearancePreview();
            });
            row.addView(sw);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void updateAppearancePreview() {
        String brand = etBrandText.getText().toString().trim();
        tvPreviewBrand.setText(brand.isEmpty() ? "MAZDA 昂克赛拉" : brand);
        tvPreviewBrand.setTextColor(parseColor(etBrandColor.getText().toString(), Prefs.brandColor(this)));
        tvPreviewStatus.setTextColor(parseColor(etStatusNormalColor.getText().toString(), Prefs.statusNormalColor(this)));
    }

    private void refreshTitleBrand() {
        String brand = Prefs.brandText(this);
        tvTitleBrand.setText(brand.isEmpty() ? "MAZDA 昂克赛拉" : brand);
        tvTitleBrand.setTextColor(Prefs.brandColor(this));
    }

    private void saveAppearance() {
        String brand = etBrandText.getText().toString().trim();
        if (brand.isEmpty()) brand = "MAZDA 昂克赛拉";
        String bc = etBrandColor.getText().toString().trim();
        String nc = etStatusNormalColor.getText().toString().trim();
        String ac = etStatusAlertColor.getText().toString().trim();
        int brandColor = parseColor(bc, Prefs.brandColor(this));
        int normalColor = parseColor(nc, Prefs.statusNormalColor(this));
        int alertColor = parseColor(ac, Prefs.statusAlertColor(this));
        // 回写规范化色值，便于核对
        etBrandColor.setText(hex(brandColor));
        etStatusNormalColor.setText(hex(normalColor));
        etStatusAlertColor.setText(hex(alertColor));
        Prefs.saveAppearance(this, brand, brandColor, normalColor, alertColor);
        refreshTitleBrand();
        updateAppearancePreview();
        refreshWidget();
        logMsg("外观已保存，桌面组件已更新");
    }

    /** 解析 #RRGGBB / RRGGBB，失败返回默认值 */
    private static int parseColor(String s, int fallback) {
        if (s == null || s.trim().isEmpty()) return fallback;
        String v = s.trim();
        if (!v.startsWith("#")) v = "#" + v;
        try { return Color.parseColor(v); }
        catch (IllegalArgumentException e) { return fallback; }
    }

    private static String hex(int argb) {
        return String.format("#%06X", argb & 0xFFFFFF);
    }

    /** v1.9.78：一键请求忽略电池优化（Doze 白名单），HyperOS 仍需手动把省电策略设为无限制 */
    private void requestIgnoreBatteryOpt() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                logMsg("已在电池优化白名单内，无需重复设置");
                return;
            }
            Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            logMsg("无法打开电池优化弹窗（" + e.getMessage() + "），已改为打开应用信息");
            openAppDetails();
        }
    }

    /** v1.9.78：打开本应用系统信息页（自启动、省电策略在这个入口附近） */
    private void openAppDetails() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            logMsg("无法打开应用信息：" + e.getMessage());
        }
    }

    /** 无障碍保活按钮状态：从系统设置返回后需实时刷新 */
    private void refreshAccessibilityButton() {
        if (btnAccessibility == null) return;
        boolean on = MzdAccessibilityService.isEnabled(this);
        // v1.9.60：前台检测到授权即记「曾授权」，Root 找回才允许动作
        if (on) Prefs.setA11yEverOn(this, true);
        btnAccessibility.setText(on ? "无障碍保活：已开启（点击去关闭）" : "无障碍保活：未开启（点击去授权，可选）");
        btnAccessibility.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                on ? 0xFF1B8A5A : 0xFF607080));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLowVoltageIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        refreshAccessibilityButton();
        cbA11yRoot.setChecked(Prefs.a11yRootKeep(this));
        A11yWatchdogReceiver.schedule(this); // v1.9.60：回前台补排守护闹钟，防 ROM 清掉
        refreshBtWifiState();
        refreshWhitelistUi();
        BtWifiGuard.apply(this); // 回前台复核一次，防后台网络回调漏送
        try {
            // v1.9.68：targetSdk 34 在 Android 14+ 注册非系统广播必须带导出标记，
            // 否则抛 SecurityException（原写法被静默吞掉 → 手环诊断结果永远收不到）。
            IntentFilter wf = new IntentFilter(WearRelayService.ACTION_WEAR_DIAG);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(wearDiagReceiver, wf, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(wearDiagReceiver, wf);
            }
        } catch (Exception ignored) { }
    }

    @Override protected void onPause() {
        try { unregisterReceiver(wearDiagReceiver); } catch (Exception ignored) { }
        super.onPause();
    }

    /** v1.9.18：处理低电压警示 Intent，取完即清，避免旋转屏幕后重复弹窗。 */
    private void handleLowVoltageIntent(Intent intent) {
        if (intent == null || !intent.hasExtra(LowVoltageAlerter.EXTRA_VOLTAGE)) return;
        double v = intent.getDoubleExtra(LowVoltageAlerter.EXTRA_VOLTAGE, -1d);
        intent.removeExtra(LowVoltageAlerter.EXTRA_VOLTAGE);
        setIntent(intent);
        if (v <= 0) return;
        showLowVoltageDialog(v);
    }

    /** 电瓶电压不足警示窗；同时复用了锁车两声提示音（由 CarStateCache 触发）。 */
    private void showLowVoltageDialog(double voltage) {
        // v1.9.58：低电压广播可能在 Activity 正销毁时送达，直接 show 会抛 BadTokenException
        if (isFinishing() || isDestroyed()) return;
        String msg = "当前电瓶电压 " + String.format("%.1f", voltage) + " V，低于 11.8 V。\n"
                + "请及时检查车辆电瓶 / 充电系统。";
        new AlertDialog.Builder(this)
                .setTitle("电瓶电压不足")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .setCancelable(true)
                .show();
        CtrlLog.i(TAG, "【低电压】警示窗已显示：" + String.format("%.1f", voltage) + "V");
    }

    private void refreshBtDeviceText() {
        String name = Prefs.btName(this);
        String mac = Prefs.btMac(this);
        if (mac == null || mac.isEmpty()) tvBtDevice.setText("当前设备：未选择");
        else tvBtDevice.setText("当前设备：" + (name == null || name.isEmpty() ? mac : name) + "\n" + mac);
    }

    /** 显示 BLE 扫描诊断摘要（长按下方文本可清空） */
    private void refreshBleDiagText() {
        if (tvBleDiag == null) return;
        String d = Prefs.bleDiagText(this);
        tvBleDiag.setText(d.isEmpty() ? "" : "BLE 诊断（长按清空）：\n" + d);
    }

    private boolean hasBtPermission() {
        return BtPerms.granted(this);
    }

    private void requestBtPermission() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(android.Manifest.permission.BLUETOOTH_SCAN);
            perms.add(android.Manifest.permission.BLUETOOTH_CONNECT);
        } else if (Build.VERSION.SDK_INT >= 23) {
            perms.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!perms.isEmpty()) requestPermissions(perms.toArray(new String[0]), REQ_BT_PERMISSION);
    }

    /** 扫描周边正在广播的 BLE 设备，点击选中作为触发设备（无需配对/连接） */
    private void startBleDevicePicker() {
        if (!BtWifiGuard.bluetoothAllowed(this)) {
            logMsg("当前连着 WiFi 且开启节电，蓝牙扫描已暂停；请断开 WiFi 或关闭节电后再选设备");
            return;
        }
        BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
        if (ba == null) { logMsg("本机没有蓝牙"); return; }
        if (!ba.isEnabled()) { logMsg("请先打开手机蓝牙再扫描"); return; }
        pickScanner = ba.getBluetoothLeScanner();
        if (pickScanner == null) { logMsg("本机不支持 BLE 扫描"); return; }

        picked.clear();
        pickDialog = new ProgressDialog(this);
        pickDialog.setTitle("扫描蓝牙设备");
        pickDialog.setMessage("正在扫描周边设备，约 12 秒…");
        // v1.9.68：允许取消（原来强制不可取消，误点要干等 12 秒）
        pickDialog.setCancelable(true);
        pickDialog.setCanceledOnTouchOutside(false);
        pickDialog.setOnCancelListener(d -> {
            stopPickScan();
            logMsg("已取消蓝牙扫描");
        });
        pickDialog.show();

        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            pickScanner.startScan(null, settings, pickCb);
        } catch (SecurityException e) { dismissPick(); logMsg("无扫描权限，请授予后重试"); return; }
        catch (Exception e) { dismissPick(); logMsg("启动扫描失败：" + e.getMessage()); return; }

        pickTimeoutRun = () -> {
            pickTimeoutRun = null;
            // 12 秒内用户可能已返回/旋转屏幕：Activity 已销毁时绝不能弹 Dialog，
            // 否则以已销毁 Activity 为 Context show() 会抛 BadTokenException 崩溃。
            if (isFinishing() || isDestroyed()) return;
            stopPickScan();

            final List<PickedDevice> devs = new ArrayList<>(picked.values());
            // RSSI 是 dBm 负数：-40 强于 -80，按 rssi 降序即信号从强到弱
            Collections.sort(devs, (a, b) -> Integer.compare(b.rssi, a.rssi));
            List<String> labels = new ArrayList<>();
            for (PickedDevice d : devs) {
                String name = (d.name == null || d.name.isEmpty()) ? "未知设备" : d.name;
                labels.add(name + "  [" + d.rssi + " dBm]\n" + d.mac);
            }
            // 即使一个都没扫到也弹窗，让用户在下方手动输入（不再直接 return）
            if (labels.isEmpty()) logMsg("附近没扫到蓝牙设备，可在下方手动输入 MAC");

            View pickView = LayoutInflater.from(MainActivity.this)
                    .inflate(R.layout.dialog_pick_device, null);
            ListView lv = pickView.findViewById(R.id.lv_pick_devices);
            EditText etMac = pickView.findViewById(R.id.et_pick_mac);
            EditText etName = pickView.findViewById(R.id.et_pick_name);
            lv.setAdapter(new ArrayAdapter<>(MainActivity.this,
                    android.R.layout.simple_list_item_1, labels));

            final AlertDialog dlg = new AlertDialog.Builder(MainActivity.this)
                    .setTitle("选择蓝牙设备")
                    .setView(pickView)
                    .setPositiveButton("使用输入", null) // 先占位，下方 OnShowListener 拦截并校验
                    .setNegativeButton("取消", null)
                    .create();
            pickResultDialog = dlg;
            // 列表点选：直接选中该设备（顺序与排序后的列表一致）
            lv.setOnItemClickListener((AdapterView<?> parent, View view, int pos, long id) -> {
                PickedDevice d = devs.get(pos);
                applyPickedDevice(d.mac, d.name);
                dlg.dismiss();
            });
            // 手动输入：MAC 必填且格式合法才保存；校验失败保持弹窗不关闭
            dlg.setOnShowListener(dialog -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        String mac = etMac.getText().toString().trim();
                        if (mac.isEmpty()) {
                            etMac.setError("请从上方列表选择，或手动输入 MAC");
                            return;
                        }
                        if (!BluetoothAdapter.checkBluetoothAddress(mac)) {
                            etMac.setError("MAC 格式不正确，示例 AA:BB:CC:DD:EE:FF");
                            return;
                        }
                        applyPickedDevice(mac, etName.getText().toString().trim());
                        dlg.dismiss();
                    }));
            dlg.show();
        };
        ui.postDelayed(pickTimeoutRun, BLE_PICK_MS);
    }

    /** 统一落盘选中设备：列表点选与手动输入共用同一路径，必要时重启后台扫描服务 */
    private void applyPickedDevice(String mac, String name) {
        Prefs.saveBtDevice(this, mac, name == null ? "" : name);
        refreshBtDeviceText();
        logMsg("已选择蓝牙设备：" + (name == null || name.isEmpty() ? mac : name));
        // v1.9.57：换设备按当前方案重置对应闩锁，启停统一由全局闸门负责；
        // 连 WiFi 且开启节电时只保存设备，不启动任何蓝牙服务。
        if (Prefs.btEnabled(this)) Prefs.setBleUnlockLatched(this, false);
        if (Prefs.gattEnabled(this)) Prefs.setGattUnlockLatched(this, false);
        BtWifiGuard.apply(this);
    }

    private void stopPickScan() {
        if (pickTimeoutRun != null) {
            ui.removeCallbacks(pickTimeoutRun);
            pickTimeoutRun = null;
        }
        if (pickScanner != null) {
            try { pickScanner.stopScan(pickCb); } catch (Exception ignored) { }
        }
        dismissPick();
    }

    private void dismissPick() {
        if (pickDialog != null && pickDialog.isShowing()) {
            try { pickDialog.dismiss(); } catch (Exception ignored) { }
        }
    }

    // ===== v1.9.25 手环遥控转发服务 =====
    private void startWearRelayService() {
        try {
            Intent i = new Intent(this, WearRelayService.class);
            i.setAction(WearRelayService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception e) { logMsg("无法启动手环转发服务：" + e.getMessage()); }
    }

    private void stopWearRelayService() {
        try {
            Intent i = new Intent(this, WearRelayService.class);
            i.setAction(WearRelayService.ACTION_STOP);
            startService(i);
        } catch (Exception ignored) { }
    }

    @Override protected void onDestroy() {
        stopPickScan();
        if (pickResultDialog != null && pickResultDialog.isShowing()) {
            try { pickResultDialog.dismiss(); } catch (Exception ignored) { }
        }
        // 清掉选设备延迟任务及其它待执行 UI 回调，避免用已销毁 Activity 弹窗/更新导致崩溃
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(req, permissions, grantResults);
        // v1.9.82：读当前 WiFi SSID 的定位权限结果——授予后直接继续添加
        // v1.9.83：按实际权限状态核验（FINE+COARSE 一起请求，必须拿到精确位置），
        // 并继续检查系统定位开关；只给大致位置按未授予处理
        if (req == REQ_WIFI_SSID_PERM) {
            refreshBtWifiState();
            if (BtWifiGuard.hasLocationPermission(this)) {
                if (!BtWifiGuard.isLocationServiceEnabled(this)) {
                    promptOpenLocationSettings();
                } else {
                    addCurrentWifiToWhitelist();
                }
            } else {
                logMsg("未授予「精确位置」权限（只给大致位置无法读取 SSID），无法读取当前 WiFi 名称；可去应用设置授予，或手动输入 SSID 提前加入白名单");
                promptOpenAppSettingsForLocation();
            }
            return;
        }
        if (req != REQ_BT_PERMISSION) return;
        // 逐个核对本次请求的全部权限：只看 grantResults[0] 会把
        // 「给了 SCAN 但拒了 CONNECT」误判成全部成功，而 hasBtPermission() 要求两者都给。
        boolean notifDenied = false;
        boolean coreDenied = false;
        for (int i = 0; i < permissions.length; i++) {
            boolean ok = i < grantResults.length && grantResults[i] == PackageManager.PERMISSION_GRANTED;
            String p = permissions[i];
            if (android.Manifest.permission.POST_NOTIFICATIONS.equals(p)) {
                if (!ok) notifDenied = true; // 通知权限只影响状态栏，不影响扫描
            } else if (!ok) {
                coreDenied = true;           // 蓝牙/定位是核心权限，缺一项即不可用
            }
        }
        // 用户取消授权对话框时 grantResults 为空：按全部未授予处理，但同样不动开关
        if (grantResults.length == 0) coreDenied = true;

        if (coreDenied) {
            // 只提示，不 setChecked(false)、不改 Prefs：
            // 用户此前已开启的自动控车服务必须保持原状。
            logMsg("蓝牙/定位权限未完整授予（扫描、连接需同时允许），蓝牙自动控车不可用");
        } else {
            logMsg(notifDenied
                    ? "蓝牙权限已授予；通知被拒，状态栏不显示扫描状态"
                    : "权限已授予，可扫描蓝牙设备");
        }
    }

    private void refreshStatusText() {
        tvStatus.setTextColor(0xFF607080); // 登录信息用默认灰，避免残留车况警示红
        if (Prefs.isLoggedIn(this)) {
            String src;
            String pw = Prefs.password(this);
            String uid = Prefs.userid(this);
            if (!pw.isEmpty()) src = "账号登录";
            else if (!uid.isEmpty()) src = "Root 读取";
            else src = "手动 Token";
            tvStatus.setText("已登录（" + src + "）\n车号：" + Prefs.carid(this)
                    + "\n在桌面添加“MZD 控车”小组件即可使用");
        } else {
            tvStatus.setText("未登录 · 选择下方任一方式");
        }
    }

    /** 方式一：Root 一键读取官方 App 凭证 */
    private void doRootImport() {
        setBusy(true);
        tvStatus.setText("正在申请 Root 权限并读取凭证…");
        new Thread(() -> {
            String msg;
            boolean ok = false;
            try {
                if (!RootTokenReader.hasRoot()) {
                    msg = "未获得 Root 权限：请在 KernelSU/Magisk 管理器里允许本应用的 Root 请求，"
                            + "并确认授权模式为「超级用户」而非「Shell」。";
                } else {
                    RootTokenReader.Result r = RootTokenReader.read();
                    if (r.ok()) {
                        applyResult(r);
                        msg = "读取成功！车号：" + r.carid + "\n\n" + r.diag;
                        ok = true;
                    } else {
                        msg = "已取得 Root，但未解析出凭证。诊断：\n" + r.diag
                                + "\n请确认官方 App 已登录过一次。";
                    }
                }
            } catch (Exception e) {
                msg = "读取失败：" + shortErr(e);
            }
            final String m = msg;
            final boolean success = ok;
            ui.post(() -> {
                setBusy(false);
                if (success) {
                    refreshStatusText();
                    refreshWidget();
                    logMsg("凭证已导入，正在获取车况");
                    doRefresh();
                } else {
                    tvStatus.setText(m);
                    logMsg("Root 读取未成功（详见页面提示）");
                }
            });
        }, "mzd-root").start();
    }

    /** 保存解析结果到 Prefs */
    private void applyResult(RootTokenReader.Result r) {
        Prefs.saveToken(this, r.token, r.carid);
        onCredentialChanged();
        getSharedPreferences("mzd_widget_prefs", MODE_PRIVATE).edit()
                .putString("userid", r.userid).apply();
        ui.post(() -> {
            etToken.setText(r.token == null || r.token.isEmpty() ? "" : "****************");
            etCarid.setText(r.carid);
        });
    }

    /** 方式二：账号密码登录 */
    private void doLogin() {
        String phone = etPhone.getText().toString().trim();
        String pass = etPass.getText().toString();
        if (phone.isEmpty() || pass.isEmpty()) {
            logMsg("请输入手机号和密码"); return;
        }
        setBusy(true);
        tvStatus.setText("登录中…");
        new Thread(() -> {
            String msg;
            try {
                Api.LoginResult r = Api.login(phone, pass);
                Prefs.save(this, r.token, r.carid, r.userid, phone, pass);
                onCredentialChanged();
                msg = "登录成功，车辆ID：" + r.carid;
            } catch (Exception e) {
                msg = "登录失败：" + shortErr(e);
            }
            final String m = msg;
            ui.post(() -> {
                setBusy(false);
                logMsg(m);
                refreshStatusText();
                refreshWidget();
            });
        }, "mzd-login").start();
    }

    /** 方式三：手动填 token + carid */
    private void doSaveToken() {
        String token = etToken.getText().toString().trim();
        String carid = etCarid.getText().toString().trim();
        // 若用户未改动 star 占位符，则沿用已保存的真实 token，不把星号写进去
        if (isStars(token)) token = Prefs.token(this);
        if (token.isEmpty() || carid.isEmpty()) {
            logMsg("请填入 token 和 carid"); return;
        }
        Prefs.saveToken(this, token, carid);
        onCredentialChanged();
        refreshStatusText();
        refreshWidget();
        logMsg("已保存 Token，正在获取车况");
        doRefresh();
    }

    private static boolean isStars(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) != '*') return false;
        return true;
    }

    /** 刷新车况 */
    private void doRefresh() {
        if (!Prefs.isLoggedIn(this)) { logMsg("请先获取凭证"); return; }
        new Thread(() -> {
            String msg;
            try {
                Api.CarState s = CarStateCache.get(this).refreshAndWait(this);
                if (s == null) throw new Exception("车况未确认");
                String engine = "发动机" + (s.started == null ? "—" : (s.started ? "已启动" : "未启动"));
                String door = "车辆" + (s.unlocked == null ? "—" : (s.unlocked ? "未锁" : "已锁"));
                // 发动机状态与车门状态同一行；油量已去除
                StringBuilder b = new StringBuilder(engine).append("  ").append(door);
                if (s.mileage != null && !s.mileage.isEmpty()) b.append("\n里程 ").append(s.mileage).append(" km");
                msg = b.toString();
                // 未启动且已锁=黑色；已启动或车门未锁=红色（警示）
                final boolean alert = (s.started != null && s.started) || (s.unlocked != null && s.unlocked);
                final int normalC = Prefs.statusNormalColor(this);
                final int alertC = Prefs.statusAlertColor(this);
                ui.post(() -> tvStatus.setTextColor(alert ? alertC : normalC));
            } catch (Exception e) {
                msg = "获取车况失败：" + shortErr(e);
                ui.post(() -> tvStatus.setTextColor(0xFF607080));
            }
            final String m = msg;
            ui.post(() -> {
                tvStatus.setText(m);
                refreshBleDiagText();
                refreshWidget();
            });
        }, "mzd-status").start();
    }

    private void setBusy(boolean b) {
        btnRootImport.setEnabled(!b);
        btnLogin.setEnabled(!b);
        btnSaveToken.setEnabled(!b);
    }

    /** 原 toast 提示改为写 log（本项目已移除所有 Toast） */
    private void logMsg(String s) { CtrlLog.i(TAG, s); }

    /** 底部按钮：弹窗查看已落盘的指令/判定日志，可清空 */
    private void showCtrlLogDialog() {
        final TextView tv = new TextView(this);
        tv.setText(CtrlLog.text());
        tv.setTextSize(11f);
        tv.setTextColor(0xFF212121);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFFFFFFFF);
        sv.addView(tv, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("指令日志（最新在前，最多 200 条）")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("清空", (d, w) -> {
                    CtrlLog.clear();
                    tv.setText("暂无日志");
                })
                .show();
    }

    private static String shortErr(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.toString();
        return m.length() > 100 ? m.substring(0, 100) : m;
    }

    private void refreshWidget() {
        Intent i = new Intent(this, WidgetActions.class);
        i.setAction(CarWidget.ACTION_REFRESH);
        sendBroadcast(i);
    }

    /**
     * 凭证/车辆发生变更（登录、登出、换 Token、Root 导入）后调用：
     * 同时清掉全局车况缓存与桌面已写盘的车况，防止上一个账号/车辆的旧车况
     * 被当作新账号的实时状态显示（v1.9.4）。
     */
    private void onCredentialChanged() {
        CarStateCache.get(this).invalidate();
        CarWidget.clearStatusOnCredentialChange(this);
        // v1.9.58：凭证变更后重新对齐自动控车服务——退出登录立即停 BLE/GATT，
        // 重新登录则按用户保存的方案恢复（闸门内已含登录状态判断）。
        BtWifiGuard.apply(this);
    }
}
