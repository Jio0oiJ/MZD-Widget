package com.example.mzdwidget;

import android.util.Log;

/**
 * v1.9.61：未捕获异常记录器。
 *
 * 闪退时把异常类型、原因与关键堆栈同步写进 CtrlLog（commit 落盘），
 * 下次打开 App 在「指令日志」里就能看到确切崩溃点。
 * 不吞异常：记录后仍交回系统默认处理器，保持原有崩溃行为。
 */
public final class CrashLogger implements Thread.UncaughtExceptionHandler {

    private static final String TAG = "MZDCrash";
    private final Thread.UncaughtExceptionHandler previous;

    private CrashLogger(Thread.UncaughtExceptionHandler previous) {
        this.previous = previous;
    }

    public static void install() {
        try {
            Thread.UncaughtExceptionHandler cur = Thread.getDefaultUncaughtExceptionHandler();
            if (!(cur instanceof CrashLogger)) {
                Thread.setDefaultUncaughtExceptionHandler(new CrashLogger(cur));
            }
        } catch (Throwable ignored) {
            // 日志设施绝不能自己导致启动失败
        }
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("【闪退】线程=").append(t == null ? "?" : t.getName());
            Throwable cur = e;
            int depth = 0;
            while (cur != null && depth < 3) {
                sb.append(depth == 0 ? " | " : " | 起因").append(cur.getClass().getName());
                String m = cur.getMessage();
                if (m != null && !m.isEmpty()) {
                    if (m.length() > 160) m = m.substring(0, 160);
                    sb.append(": ").append(m);
                }
                StackTraceElement[] es = cur.getStackTrace();
                if (es != null && es.length > 0) {
                    StackTraceElement top = es[0];
                    sb.append(" @ ").append(top.getClassName()).append('.')
                            .append(top.getMethodName()).append('(')
                            .append(top.getFileName()).append(':')
                            .append(top.getLineNumber()).append(')');
                }
                cur = cur.getCause();
                depth++;
            }
            String msg = sb.toString();
            if (msg.length() > 700) msg = msg.substring(0, 700);
            CtrlLog.fatal(TAG, msg);
            Log.e(TAG, "未捕获异常已落盘", e);
        } catch (Throwable ignored) {
        } finally {
            if (previous != null) {
                try { previous.uncaughtException(t, e); } catch (Throwable ignored) { }
            }
        }
    }
}
