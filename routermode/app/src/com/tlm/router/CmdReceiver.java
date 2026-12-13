package com.tlm.router;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.widget.Toast;

/** 供 adb / 自动化调用的开关入口 */
public class CmdReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context c, final Intent it) {
        final PendingResult pr = goAsync();
        new Thread(new Runnable() { public void run() {
            try { handle(c, it); } catch (Throwable t) { android.util.Log.e("TLMRouter", "err", t); }
            finally { pr.finish(); }
        }}).start();
    }

    private void handle(Context c, Intent it) {
        String a = it.getAction();
        WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
        String r;
        if ("com.tlm.router.ON".equals(a)) {
            r = RouterOps.turnOn(c, wm);
        } else if ("com.tlm.router.OFF".equals(a)) {
            r = RouterOps.turnOff(c, wm);
        } else {
            r = "APSTATE=" + (RouterOps.isOn(c, wm) ? "on" : "off") + " " + RouterCore.status(c);
        }
        android.util.Log.i("TLMRouter", r);
        final Context ctx = c;
        final String msg = r;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            public void run() {
                try { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
            }
        });
    }
}
