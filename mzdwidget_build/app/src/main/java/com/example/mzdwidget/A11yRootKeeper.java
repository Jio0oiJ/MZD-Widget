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
    /** v1.9.78：心跳有效期（服务内 recheck 10 分钟 + Doze 余量） */
    private static final long ALIVE_FRESH_MS = 35 * 60 * 1000L;
    /** v1.9.78：两次强制重绑的最小间隔，避免反复开关无障碍设置 */
    private static final long REBIND_COOLDOWN_MS = 25 * 60 * 1000L;

    private A11yRootKeeper() {}

    /**
     * 尝试恢复无障碍授权，返回可直接展示的诊断文本。
     * 调用方保证在后台线程执行（su 最长 30 秒）。
     *
     * v1.9.78：区分两种失效：
     *  - 设置里授权被清掉 → 写回列表；
     *  - 设置里授权还在，但服务 35 分钟没有心跳（系统杀进程后未重新绑定）→
     *    把本服务从 secure 列表摘掉再写回，强制系统重新绑定（其余 App 的服务原样保留）。
     */
    public static String restore(Context c) {
        try {
            if (!Prefs.a11yRootKeep(c)) {
                CtrlLog.i(TAG, "【Root找回】开关已关闭，跳过");
                return "Root 找回已关闭";
            }
            boolean enabled = MzdAccessibilityService.isEnabled(c);
            if (enabled) {
                Prefs.setA11yEverOn(c, true);
                long now = System.currentTimeMillis();
                long alive = Prefs.a11yAliveAt(c);
                if (alive > 0 && now - alive <= ALIVE_FRESH_MS) {
                    return "无障碍已启用，服务在线，无需恢复";
                }
                // 授权还在但服务没有心跳：先限频，再用 root 强制重绑
                if (now - Prefs.a11yRebindAt(c) < REBIND_COOLDOWN_MS) {
                    return "无障碍已启用，等待系统重新绑定服务";
                }
                if (!RootTokenReader.hasRoot()) {
                    Prefs.setA11yRebindAt(c, now); // 无 root 也限频，避免每 10 分钟刷日志
                    CtrlLog.w(TAG, "【Root找回】无障碍开关在但服务未运行，且未检测到 Root，无法强制重绑");
                    return "无障碍已启用但服务未运行，且未检测到 Root，无法强制重绑";
                }
                Set<String> cur = readList(c);
                if (cur == null) return "现有无障碍列表含异常内容，已放弃写入（安全保护）";
                Set<String> without = new LinkedHashSet<>(cur);
                without.remove(COMPONENT);
                Set<String> with = new LinkedHashSet<>(without);
                with.add(COMPONENT);
                String withoutStr = TextUtils.join(":", without);
                String withStr = TextUtils.join(":", with);
                if (!withStr.matches(SAFE) || (!withoutStr.isEmpty() && !withoutStr.matches(SAFE))) {
                    CtrlLog.e(TAG, "【Root找回】重绑列表未通过校验，放弃写入");
                    return "授权列表校验失败，已放弃写入";
                }
                StringBuilder script = new StringBuilder();
                if (withoutStr.isEmpty()) {
                    script.append("settings delete secure enabled_accessibility_services\n");
                } else {
                    script.append("settings put secure enabled_accessibility_services '")
                            .append(withoutStr).append("'\n");
                }
                script.append("sleep 1\n");
                script.append("settings put secure enabled_accessibility_services '")
                        .append(withStr).append("'\n");
                script.append("settings put secure accessibility_enabled 1\necho done=rebind\nexit\n");
                Prefs.setA11yRebindAt(c, now);
                String out = RootTokenReader.exec(script.toString());
                CtrlLog.i(TAG, "【Root找回】授权开关仍在但服务无心跳，已强制重绑：输出=" + out.trim());
                return "无障碍服务未运行，已通过 Root 强制重绑（其他无障碍服务已保留）";
            }
            if (!Prefs.a11yEverOn(c)) {
                CtrlLog.i(TAG, "【Root找回】未曾手动授权过无障碍，跳过（不擅自开启）");
                return "尚未手动授权过无障碍，已跳过（不会擅自开启）";
            }
            if (!RootTokenReader.hasRoot()) {
                CtrlLog.w(TAG, "【Root找回】未检测到 Root 权限，无法写回授权");
                return "未检测到 Root 权限";
            }

            Set<String> items = readList(c);
            if (items == null) return "现有无障碍列表含异常内容，已放弃写入（安全保护）";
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

    /** 读取当前无障碍服务列表（系统允许冒号或空格分隔）；含非法字符返回 null（调用方放弃写入） */
    private static Set<String> readList(Context c) {
        String cur = "";
        try {
            cur = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        } catch (Exception e) {
            CtrlLog.w(TAG, "【Root找回】读取现有无障碍列表失败：" + e.getMessage());
        }
        Set<String> items = new LinkedHashSet<>();
        if (!TextUtils.isEmpty(cur)) {
            for (String part : cur.split("[\\s:]+")) {
                if (part.isEmpty()) continue;
                if (!part.matches(SAFE)) {
                    CtrlLog.e(TAG, "【Root找回】列表含非法字符，放弃整次写入：" + part);
                    return null;
                }
                items.add(part);
            }
        }
        return items;
    }
}
