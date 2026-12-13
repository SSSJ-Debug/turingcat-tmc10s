package com.tlm.router;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;

public class MainActivity extends Activity {

    private WifiManager wm;
    private TextView tvState, tvDetail, tvLog;
    private Button btn;
    private final Handler ui = new Handler();
    private volatile boolean busy = false;
    private volatile boolean alive = false;
    private volatile String clients = "0";

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private TextView text(String s, int size, String color, int gravity) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(Color.parseColor(color));
        t.setGravity(gravity);
        return t;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        wm = (WifiManager) getSystemService(WIFI_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B0F14"));
        root.setPadding(dp(40), dp(22), dp(40), dp(38));

        TextView title = text("图灵猫 · 路由器模式", 26, "#E8EDF5", Gravity.LEFT);
        root.addView(title);
        TextView sub = text("插上网线 → 一键变无线路由器；关掉立刻回到原来的音箱状态。",
                14, "#78839A", Gravity.LEFT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        root.addView(sub, lp);

        // 状态卡片
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#131A23"));
        bg.setCornerRadius(dp(14));
        card.setBackground(bg);
        LinearLayout.LayoutParams lpc = new LinearLayout.LayoutParams(-1, 0, 1f);
        lpc.topMargin = dp(16);
        root.addView(card, lpc);

        tvState = text("读取状态…", 36, "#8A94A6", Gravity.CENTER);
        card.addView(tvState);

        tvDetail = text("", 16, "#A7B2C4", Gravity.CENTER);
        tvDetail.setLineSpacing(dp(6), 1f);
        LinearLayout.LayoutParams lpd = new LinearLayout.LayoutParams(-2, -2);
        lpd.topMargin = dp(10);
        card.addView(tvDetail, lpd);

        btn = new Button(this);
        btn.setTextSize(25);
        btn.setText("开启路由器模式");
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(-1, dp(76));
        lp3.topMargin = dp(16);
        root.addView(btn, lp3);
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggle(); }
        });

        tvLog = text("", 13, "#5C6675", Gravity.CENTER);
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(-1, -2);
        lp4.topMargin = dp(10);
        root.addView(tvLog, lp4);

        setContentView(root);
        btn.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        alive = true;
        refresh();
        // 仅当热点已开时才读一次客户端数（普通模式下完全不碰 root，不弹授权提示）
        if (RouterCore.apState(wm) != 13 && RouterCore.apState(wm) != 12) return;
        new Thread(new Runnable() {
            public void run() {
                final Map<String, String> st = RouterCore.status(MainActivity.this);
                String c = st.get("CLIENTS");
                if (c != null) clients = c;
                ui.post(new Runnable() {
                    public void run() { render(); }
                });
            }
        }).start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        alive = false;
    }

    /** 纯系统 API 轮询，不调 root → 不触发授权提示 */
    private void refresh() {
        if (!alive) return;
        render();
        ui.postDelayed(new Runnable() {
            public void run() { refresh(); }
        }, 3000);
    }

    private void render() {
        if (busy || !alive) return;
        int ap = RouterCore.apState(wm);
        boolean on = (ap == 13 || ap == 12);
        String eth = RouterCore.localIp("eth0");
        boolean cable = eth != null && eth.length() > 0;

        if (on) {
            tvState.setText("路由模式：已开启");
            tvState.setTextColor(Color.parseColor("#4FD07A"));
            btn.setText("关闭路由，恢复原状态");
            tvDetail.setText("Wi-Fi：" + RouterCore.SSID + "    密码：" + RouterCore.PSK + "\n"
                    + "上游（网线）：" + (cable ? eth : "—") + "\n"
                    + "已连设备：" + clients + " 台    本机上网：走网线");
        } else {
            tvState.setText("当前：普通模式（智能音箱）");
            tvState.setTextColor(Color.parseColor("#8A94A6"));
            btn.setText(cable ? "开启路由器模式" : "开启路由器模式（网线未插）");
            tvDetail.setText("网线：" + (cable ? "已连接  " + eth : "未连接")
                    + "\nWi-Fi 上网：正常    热点：关闭    转发：关闭");
        }
        btn.setEnabled(true);
        btn.setAlpha(1f);
    }

    private void toggle() {
        if (busy) return;
        busy = true;
        btn.setEnabled(false);
        btn.setAlpha(0.55f);
        tvState.setTextColor(Color.parseColor("#E5B94E"));
        tvState.setText("处理中…");
        tvLog.setText("正在切换，最多 25 秒；中途别断电。");

        new Thread(new Runnable() {
            public void run() {
                final boolean wasOn = RouterOps.isOn(MainActivity.this, wm);
                final String msg = wasOn
                        ? RouterOps.turnOff(MainActivity.this, wm)
                        : RouterOps.turnOn(MainActivity.this, wm);
                final Map<String, String> st = RouterCore.status(MainActivity.this);
                String c = st.get("CLIENTS");
                if (c != null) clients = c;
                ui.post(new Runnable() {
                    public void run() {
                        busy = false;
                        tvLog.setText(msg);
                        render();
                        btn.requestFocus();
                    }
                });
            }
        }).start();
    }
}
