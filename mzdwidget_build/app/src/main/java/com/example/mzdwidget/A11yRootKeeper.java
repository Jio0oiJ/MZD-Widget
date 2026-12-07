package com.example.mzdwidget;

import android.content.Context;
import android.provider.Settings;
import android.text.TextUtils;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * v1.9.60：Root 找回无障碍权限。
 *
 * 背景：无障碍服务被系统/用户关掉后，服务自身不再运行，其内部 recheck 也随之失效。
 * 因此恢复必须由独立守护（A11yWatchdogReceiver + AlarmManager）从外部触发。
 *
 * 原则：
 *  1. 只对「用户曾手动授权过无障碍」的设备生效（Prefs.a11yEverOn）——不替用户擅自开启系统无障碍；
 *  2. 不是把列表清掉只写自己：先读现有列表，保留其他 App 的无障碍服务，去重后写回；
 *  3. 所有写入内容先做白名单校验再拼进 su 命令，杜绝 shell 注入；
 *  4. 每一步都写 CtrlLog，便于实机排查 ROM 差异。
 */
public final class A11yRootKeeper {

    private static final String TAG = "MZDA11y";
    private static final String COMPONENT =
            "com.example.mzdwidget/com.example.mzdwidget.MzdAccessibilityService";
    /** 组件名/列表允许的字符：包名类名、冒号、斜杠、点、下划线、短横线、星号、美元符 */
    private static final String SAFE = "[A-Za-z0-9_.:/$\\-]+";

    private A11yRootKeeper() {}

    /**
     * 尝试恢复无障碍授权，返回可直接展示的诊断文本。
     * 调用方保证在后台线程执行（su 最长 30 秒）。
     */
    public static String restore(Context c) {
        try {
            if (!Prefs.a11yRootKeep(c)) {
                CtrlLog.i(TAG, "【Root找回】开关已关闭，跳过");
                return "Root 找回已关闭";
            }
            if (MzdAccessibilityService.isEnabled(c)) {
                Prefs.setA11yEverOn(c, true);
                return "无障碍已启用，无需恢复";
            }
            if (!Prefs.a11yEverOn(c)) {
                CtrlLog.i(TAG, "【Root找回】未曾手动授权过无障碍，跳过（不擅自开启）");
                return "尚未手动授权过无障碍，已跳过（不会擅自开启）";
            }
            if (!RootTokenReader.hasRoot()) {
                CtrlLog.w(TAG, "【Root找回】未检测到 Root 权限，无法写回授权");
                return "未检测到 Root 权限";
            }

            // 读现有列表（含其他 App 的服务），去重合并自己
            String cur = "";
            try {
                cur = Settings.Secure.getString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            } catch (Exception e) {
                CtrlLog.w(TAG, "【Root找回】读取现有无障碍列表失败：" + e.getMessage());
            }
            Set<String> items = new LinkedHashSet<>();
            if (!TextUtils.isEmpty(cur)) {
                // 系统允许冒号或空格分隔
                for (String part : cur.split("[\\s:]+")) {
                    if (part.isEmpty()) continue;
                    if (!part.matches(SAFE)) {
                        CtrlLog.e(TAG, "【Root找回】列表含非法字符，放弃整次写入：" + part);
                        return "现有无障碍列表含异常内容，已放弃写入（安全保护）";
                    }
                    items.add(part);
                }
            }
            boolean already = items.contains(COMPONENT);
            items.add(COMPONENT);
            String next = TextUtils.join(":", items);
            if (!next.matches(SAFE)) {
                CtrlLog.e(TAG, "【Root找回】拼接结果未通过校验，放弃写入");
                return "授权列表校验失败，已放弃写入";
            }

            // 已含本组件但整体开关为关：只需把 accessibility_enabled 置 1，列表不动
            StringBuilder script = new StringBuilder();
            if (!already) {
                script.append("settings put secure enabled_accessibility_services '").append(next).append("'\n");
            }
            script.append("settings put secure accessibility_enabled 1\n");
            script.append("echo done=").append(already ? "1" : "0").append("\nexit\n");

            String out = RootTokenReader.exec(script.toString());
            CtrlLog.i(TAG, "【Root找回】已提交写回：" + (already ? "仅开总开关" : "列表新增本服务")
                    + " 输出=" + out.trim());

            // 写回后复核：secure 设置的读对普通 App 开放，无需 root
            boolean ok;
            try {
                ok = MzdAccessibilityService.isEnabled(c);
            } catch (Exception e) {
                ok = false;
            }
            if (ok) {
                CtrlLog.i(TAG, "【Root找回】成功：无障碍授权已恢复，系统将重新绑定服务");
                return "已通过 Root 写回无障碍授权，服务将在数秒内重新绑定";
            }
            CtrlLog.w(TAG, "【Root找回】写回后仍未检测到授权，可能被 ROM 重置；输出=" + out.trim());
            return "已尝试写回，但系统仍未显示已授权（该 ROM 可能限制，详见日志）";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            CtrlLog.e(TAG, "【Root找回】失败：" + msg);
            return "Root 恢复失败：" + msg;
        }
    }
}
