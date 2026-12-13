package com.tlm.desk;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.util.List;

/**
 * 常驻悬浮球：点一下在「当贝桌面」和「图灵猫原版桌面」之间来回切。
 * 设备已 root，切换用 su 里跑 pm enable/disable + am start。
 */
public class DeskService extends Service {

    public static final String PKG_DANG = "com.dangbei.tvlauncher";
    public static final String ACT_DANG = "com.dangbei.tvlauncher/com.dangbei.launcher.ui.main.MainActivity";
    public static final String PKG_ORIG = "com.turingcat.controller";
    public static final String ACT_ORIG = "com.turingcat.controller/.MainActivity";

    private WindowManager wm;
    private TextView ball;
    private WindowManager.LayoutParams lp;
    private final Handler h = new Handler(Looper.getMainLooper());
    private SharedPreferences sp;

    private int startX, startY;
    private float downX, downY;
    private long downT;
    private boolean moved;
    private volatile boolean busy;

    @Override
    public void onCreate() {
        super.onCreate();
        sp = getSharedPreferences("desk", 0);
        try {
            Notification n = new Notification.Builder(this)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("桌面切换")
                    .setContentText("悬浮球运行中")
                    .build();
            startForeground(9, n);
        } catch (Throwable t) {
            // 4.4 通知不合法会被杀，失败就退化成普通服务
        }
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        addBall();
        armRevive();
    }

    /** 原版桌面会清后台，靠 8 秒闹钟把自己拉回来 */
    private void armRevive() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            Intent i = new Intent(this, ReviveReceiver.class);
            PendingIntent pi = PendingIntent.getBroadcast(this, 100, i,
                    PendingIntent.FLAG_UPDATE_CURRENT);
            am.setRepeating(AlarmManager.RTC, System.currentTimeMillis() + 8000, 8000, pi);
        } catch (Throwable t) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (ball == null) addBall();
        armRevive();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void log(String s) {
        try {
            java.io.FileWriter fw = new java.io.FileWriter("/sdcard/desk.log", true);
            fw.write(new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date())
                    + " " + s + "\n");
            fw.close();
        } catch (Throwable t) {
        }
    }

    private void addBall() {
        if (ball != null) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();

        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(0xB3223344);
        gd.setStroke(dp(2), 0xFF4FC3F7);

        ball = new TextView(this);
        ball.setText("桌");
        ball.setTextColor(Color.WHITE);
        ball.setTextSize(15);
        ball.setGravity(Gravity.CENTER);
        ball.setBackground(gd);

        lp = new WindowManager.LayoutParams(
                dp(46), dp(46),
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;

        int savedX = sp.getInt("x", -1);
        int savedY = sp.getInt("y", -1);
        lp.x = savedX >= 0 ? savedX : dm.widthPixels - dp(56);
        lp.y = savedY >= 0 ? savedY : dm.heightPixels / 2;

        ball.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        log("DOWN " + (int) e.getRawX() + "," + (int) e.getRawY());
                        startX = lp.x;
                        startY = lp.y;
                        downX = e.getRawX();
                        downY = e.getRawY();
                        downT = System.currentTimeMillis();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getRawX() - downX) > 8 || Math.abs(e.getRawY() - downY) > 8) {
                            moved = true;
                        }
                        lp.x = startX + (int) (e.getRawX() - downX);
                        lp.y = startY + (int) (e.getRawY() - downY);
                        try {
                            wm.updateViewLayout(ball, lp);
                        } catch (Throwable t) {
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        long dt = System.currentTimeMillis() - downT;
                        log("UP moved=" + moved + " dt=" + dt);
                        if (moved) {
                            sp.edit().putInt("x", lp.x).putInt("y", lp.y).commit();
                        } else if (dt > 900) {
                            // 长按 = 保命键：不管现在停在哪个桌面，强制回当贝。
                            // 万一陷入"无桌面/黑屏"，这是唯一还能点到的东西。
                            forceDang();
                        } else {
                            doSwitch();
                        }
                        return true;
                }
                return false;
            }
        });

        try {
            wm.addView(ball, lp);
            log("BALL at " + lp.x + "," + lp.y + " size=" + lp.width + "x" + lp.height);
        } catch (Throwable t) {
            ball = null;
            log("BALL FAIL " + t);
            toast("悬浮球没权限: " + t.getClass().getSimpleName());
        }
    }

    /** 前台归属：0=当贝, 1=原版, 2=其它（电视/市场等第三方 app） */
    private int whereNow() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> l = am.getRunningTasks(1);
            if (l != null && !l.isEmpty() && l.get(0).topActivity != null) {
                String p = l.get(0).topActivity.getPackageName();
                if (PKG_DANG.equals(p)) return 0;
                if (PKG_ORIG.equals(p)) return 1;
                return 2;
            }
        } catch (Throwable t) {
        }
        return "orig".equals(sp.getString("cur", "dang")) ? 1 : 0;
    }

    /** 长按：无条件回当贝（不管当前状态、不看 mode 文件） */
    private void forceDang() {
        busy = true;
        sp.edit().putString("cur", "dang").commit();
        toast("强制回当贝桌面…");
        try {
            java.io.FileWriter fw = new java.io.FileWriter("/sdcard/switch.req");
            fw.write("dang\n");
            fw.close();
            log("REQ dang (long press)");
        } catch (Throwable t) {
            log("REQ FAIL " + t);
        }
        h.postDelayed(new Runnable() {
            public void run() {
                busy = false;
            }
        }, 12000);
    }

    /**
     * 写切换请求。v2 起【目标显式化】：文件里直接写要去哪个桌面，
     * 守护不再靠猜 —— 以前靠猜，猜错就原地踏步，表现就是"点球没反应/切不回"。
     */
    private void doSwitch() {
        if (busy) {
            toast("正在切，稍等…");
            return;
        }
        busy = true;
        // 语义（越用越顺手）：
        //   在当贝桌面点球 -> 切到图灵猫原版
        //   在原版桌面点球 -> 回当贝
        //   在任何第三方 app（看电视、市场…）里点球 -> 回当贝
        int where = whereNow();
        final String target = (where == 0) ? "orig" : "dang";
        sp.edit().putString("cur", target).commit();
        toast("orig".equals(target) ? "切到原版，按 Home 键回当贝" : "回当贝桌面…");
        try {
            java.io.FileWriter fw = new java.io.FileWriter("/sdcard/switch.req");
            fw.write(target + "\n");
            fw.close();
            log("REQ " + target);
        } catch (Throwable t) {
            log("REQ FAIL " + t);
        }
        // 12 秒后解锁（切换 + 原版 force-stop 后重新拉起球的时间）
        h.postDelayed(new Runnable() {
            public void run() {
                busy = false;
            }
        }, 12000);
    }

    /** 执行命令并读回输出 */
    private String shOut(String cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec("su");
            DataOutputStream os = new DataOutputStream(p.getOutputStream());
            os.writeBytes(cmd + "\n");
            os.writeBytes("exit\n");
            os.flush();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
            p.waitFor();
        } catch (Throwable t) {
        }
        return sb.toString();
    }

    /** 走 su 的 stdin，避开 su -c 引号被吃的坑 */
    private void sh(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec("su");
            DataOutputStream os = new DataOutputStream(p.getOutputStream());
            os.writeBytes(cmd + "\n");
            os.writeBytes("exit\n");
            os.flush();
            p.waitFor();
        } catch (Throwable t) {
        }
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
        }
    }

    private void toast(final String s) {
        h.post(new Runnable() {
            public void run() {
                try {
                    Toast.makeText(DeskService.this, s, Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                }
            }
        });
    }

    @Override
    public void onDestroy() {
        if (ball != null && wm != null) {
            try {
                wm.removeView(ball);
            } catch (Throwable t) {
            }
            ball = null;
        }
        super.onDestroy();
    }
}
