package com.tlm.router;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.util.Map;

/** 开/关一次完整流程（App 与广播共用） */
public class RouterOps {

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (Throwable ignored) {}
    }

    public static String turnOn(Context c, WifiManager wm) {
        Map<String, String> st = RouterCore.status(c);
        if (!"1".equals(st.get("LINK"))) {
            return "ERR 网线未连接：先把网线插到图灵猫的网口";
        }
        if (st.get("WAN_IP") == null || st.get("WAN_IP").length() == 0) {
            return "ERR 网线已插，但没拿到 IP（上级没开 DHCP）";
        }
        RouterCore.Res r = RouterCore.sh(c, "on");
        if (r.out != null && r.out.indexOf("ERR:") >= 0) {
            return "ERR 路由设置失败：" + r.out.trim();
        }
        boolean wifiWasOn = wm.isWifiEnabled();
        if (wifiWasOn) {
            try { wm.setWifiEnabled(false); } catch (Throwable ignored) {}
            sleep(3000);
        }
        android.util.Log.i("TLMRouter", "before setAp: wifiEnabled=" + wm.isWifiEnabled()
                + " apState=" + RouterCore.apState(wm) + " st=" + st);
        String apRet = RouterCore.setAp(wm, true);
        for (int i = 0; i < 30; i++) {
            sleep(500);
            android.util.Log.i("TLMRouter", "t=" + i + " apState=" + RouterCore.apState(wm)
                + " wifiEnabled=" + wm.isWifiEnabled());
            if (RouterCore.apOn(wm, RouterCore.status(c))) {
                RouterCore.sh(c, "keep");
                return "OK 路由模式已开启";
            }
        }
        // 失败回滚，绝不留半开状态
        RouterCore.setAp(wm, false);
        sleep(1500);
        RouterCore.sh(c, "off");
        try { if (!wm.isWifiEnabled()) wm.setWifiEnabled(true); } catch (Throwable ignored) {}
        return "ERR 热点没起来，已回滚到原状态 (" + apRet + ")";
    }

    public static String turnOff(Context c, WifiManager wm) {
        RouterCore.setAp(wm, false);
        for (int i = 0; i < 25; i++) {
            sleep(400);
            if (!RouterCore.apOn(wm, RouterCore.status(c))) break;
        }
        RouterCore.sh(c, "off");
        sleep(800);
        // 确保 WiFi 上网恢复
        try {
            if (!wm.isWifiEnabled()) wm.setWifiEnabled(true);
        } catch (Throwable ignored) {}
        return "OK 已关闭，恢复到原来的状态";
    }

    public static boolean isOn(Context c, WifiManager wm) {
        return RouterCore.apOn(wm, RouterCore.status(c));
    }
}
