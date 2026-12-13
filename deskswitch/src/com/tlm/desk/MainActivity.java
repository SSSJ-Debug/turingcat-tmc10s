package com.tlm.desk;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101820);
        root.setPadding(dp(40), dp(30), dp(40), dp(30));
        root.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("桌面一键切换");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("\n点下面的按钮启动悬浮球。桌面上会常驻一个「桌」字圆球：\n"
                + "· 单击 = 在当贝 / 原版桌面之间切换\n"
                + "· 拖动 = 换个位置（位置会记住）\n\n"
                + "当贝：日常用，干净\n"
                + "原版：拍演示用，有中控界面\n");
        desc.setTextColor(0xFFB0BEC5);
        desc.setTextSize(15);
        desc.setLineSpacing(dp(4), 1f);
        root.addView(desc);

        Button start = new Button(this);
        start.setText("启动悬浮球");
        start.setTextSize(18);
        start.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, DeskService.class));
                finish();
            }
        });
        root.addView(start, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)));

        Button toOrig = new Button(this);
        toOrig.setText("直接切到原版桌面");
        toOrig.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, DeskService.class));
                new Thread(new Runnable() {
                    public void run() {
                        try {
                            Process p = Runtime.getRuntime().exec("su");
                            java.io.DataOutputStream os = new java.io.DataOutputStream(p.getOutputStream());
                            os.writeBytes("pm enable " + DeskService.PKG_ORIG + "\n");
                            os.writeBytes("sleep 1\n");
                            os.writeBytes("am start -n " + DeskService.ACT_ORIG + "\n");
                            os.writeBytes("exit\n");
                            os.flush();
                            p.waitFor();
                        } catch (Throwable t) {
                        }
                    }
                }).start();
                finish();
            }
        });
        root.addView(toOrig, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        Button toDang = new Button(this);
        toDang.setText("直接切到当贝桌面");
        toDang.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                new Thread(new Runnable() {
                    public void run() {
                        try {
                            Process p = Runtime.getRuntime().exec("su");
                            java.io.DataOutputStream os = new java.io.DataOutputStream(p.getOutputStream());
                            os.writeBytes("am start -n " + DeskService.ACT_DANG + "\n");
                            os.writeBytes("sleep 1\n");
                            os.writeBytes("pm disable-user --user 0 " + DeskService.PKG_ORIG + "\n");
                            os.writeBytes("exit\n");
                            os.flush();
                            p.waitFor();
                        } catch (Throwable t) {
                        }
                    }
                }).start();
                finish();
            }
        });
        root.addView(toDang, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        setContentView(root);
    }
}
