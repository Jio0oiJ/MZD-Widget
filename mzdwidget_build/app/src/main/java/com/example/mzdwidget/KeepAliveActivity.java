package com.example.mzdwidget;

import android.app.Activity;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;

/**
 * v1.9.79：KernelSU 保活模块兜底专用空界面。
 *
 * 模块静默广播拉不起进程时，改用 am start 启动本界面而不是主界面：
 * 1×1 像素透明窗口、不可触摸/不可聚焦、不显示在最近任务，不遮画面、不抢按键、不亮屏；
 * 仅占一个「可见 Activity」提升进程优先级，让进程在后台活下来。
 * 本身不做任何业务、不读业务设置、不注册服务，完全独立于主界面。
 */
public class KeepAliveActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        // 锁屏上也保持可见（避免被锁屏遮住后降级/onStop）；turnScreenOn=false 不点亮屏幕
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(false);
        } else {
            w.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = 1;
        lp.height = 1;
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        w.setAttributes(lp);
        w.setDimAmount(0f);
        // 不调用 setContentView：纯空界面
    }
}
