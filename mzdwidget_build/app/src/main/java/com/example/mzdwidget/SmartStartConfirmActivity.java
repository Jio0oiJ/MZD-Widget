package com.example.mzdwidget;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 一键启动确认页：桌面组件点击「一键启动+解锁」后弹出，全屏半透明遮罩。
 * 点「确认启动」才真正执行三步流程，取消/点空白处关闭。
 * 桌面组件（RemoteViews）无法识别长按三秒，故用确认页防误触。
 */
public class SmartStartConfirmActivity extends Activity {
    private static final String TAG = "MZDCtrlLog";
    private boolean handled;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_confirm_start);
        final Context app = getApplicationContext();
        final Button cancel = findViewById(R.id.btn_cancel);
        final Button confirm = findViewById(R.id.btn_confirm);
        final TextView tip = findViewById(R.id.tv_confirm_tip);

        View.OnClickListener cancelClick = v -> closeSelf();
        cancel.setOnClickListener(cancelClick);
        // 点遮罩空白处也关闭；卡片自身 clickable 会吃掉点击
        findViewById(R.id.confirm_root).setOnClickListener(cancelClick);

        if (!Prefs.isLoggedIn(app)) {
            tip.setText("尚未登录或未填写 Token，无法一键启动");
            tip.setTextColor(0xFFC41230);
            cancel.setText("知道了");
            confirm.setEnabled(false);
            confirm.setAlpha(0.4f);
            return;
        }

        confirm.setOnClickListener(v -> {
            if (handled) return;
            handled = true;
            cancel.setEnabled(false);
            confirm.setEnabled(false);
            startSmartStart(app);
            closeSelf();
        });
    }

    /** 独立 task 窗口：连同空 task 一起关闭，回到点击组件前的桌面/应用，不落到主界面 */
    private void closeSelf() {
        finishAndRemoveTask();
    }

    @Override
    public void onBackPressed() {
        closeSelf();
    }

    private void startSmartStart(Context app) {
        try {
            Intent svc = new Intent(app, ActionService.class);
            svc.setAction(ActionService.ACTION_SMART_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "已确认：开始一键启动", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            CtrlLog.w(TAG, "确认页启动一键启动服务失败，退化为后台线程：" + e.getMessage());
            new Thread(() -> {
                try {
                    CarActions.smartStartAndUnlock(app,
                            (ok, msg) -> CtrlLog.i(TAG, "一键启动结果=" + msg));
                    CarWidget.redraw(app);
                } catch (Exception ex) {
                    CtrlLog.e(TAG, "一键启动异常：" + ex.getMessage());
                }
            }, "mzd-smart-fallback").start();
        }
    }
}
