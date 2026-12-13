package com.tlm.router;

import android.content.Context;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/** 路由模式底层控制：root 脚本 + 框架热点 */
public class RouterCore {

    public static final String SSID = "TLM-ROUTER";
    public static final String PSK = "tlm12345678";

    private static Method M_GET_AP_STATE = null;
    private static Method M_SET_AP = null;
    private static Method M_IS_AP = null;

    static {
        try {
            M_GET_AP_STATE = WifiManager.class.getMethod("getWifiApState");
        } catch (Throwable ignored) {}
        try {
            M_SET_AP = WifiManager.class.getMethod(
                    "setWifiApEnabled", WifiConfiguration.class, boolean.class);
        } catch (Throwable ignored) {}
        try {
            M_IS_AP = WifiManager.class.getMethod("isWifiApEnabled");
        } catch (Throwable ignored) {}
    }

    /** 直接读网卡地址，不调 root */
    public static String localIp(String iface) {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!iface.equals(ni.getName())) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress())
                        return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static class Res {
        public int code = -1;
        public String out = "";
        public String toString() { return out; }
    }

    /** 保证脚本落地（App 私有目录，root 可读） */
    public static File script(Context c) {
        File f = new File(c.getFilesDir(), "routermode.sh");
        if (!f.exists() || f.length() < 200) {
            InputStream in = null;
            OutputStream out = null;
            try {
                in = c.getAssets().open("routermode.sh");
                out = new FileOutputStream(f);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } catch (Throwable ignored) {
            } finally {
                try { if (in != null) in.close(); } catch (Throwable ignored) {}
                try { if (out != null) out.close(); } catch (Throwable ignored) {}
            }
            exec(new String[]{"su", "-c", "chmod 700 " + f.getAbsolutePath()});
        }
        return f;
    }

    static Res exec(String[] cmd) {
        Res r = new Res();
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(cmd);
            final Process fp = p;
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(40000); } catch (Throwable ignored) {}
                    try { fp.destroy(); } catch (Throwable ignored) {}
                }
            });
            t.setDaemon(true);
            t.start();

            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            BufferedReader er = new BufferedReader(new InputStreamReader(p.getErrorStream()));
            while ((line = er.readLine()) != null) sb.append(line).append('\n');
            r.code = p.waitFor();
            r.out = sb.toString();
            t.interrupt();
        } catch (Throwable e) {
            r.code = -1;
            r.out = "EXEC 异常: " + e;
        }
        return r;
    }

    public static Res sh(Context c, String arg) {
        File f = script(c);
        String path = f.getAbsolutePath();
        Res r = exec(new String[]{"su", "-c", "sh " + path + " " + arg});
        String o = r.out == null ? "" : r.out;
        boolean bad = r.code == 127 || o.contains("Unknown id") || o.contains("Permission denied")
                || o.contains("not found") || o.contains("must be root") || o.length() == 0;
        if (bad) {
            Res r2 = exec(new String[]{"su", "0", "sh", path, arg});
            if (r2.out != null && r2.out.trim().length() > 0) return r2;
        }
        return r;
    }

    /** 解析 status 输出为 KV */
    public static Map<String, String> status(Context c) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        Res r = sh(c, "status");
        if (r.out != null) {
            String[] lines = r.out.split("\n");
            for (int i = 0; i < lines.length; i++) {
                int eq = lines[i].indexOf('=');
                if (eq > 0) m.put(lines[i].substring(0, eq).trim(), lines[i].substring(eq + 1).trim());
            }
        }
        return m;
    }

    public static boolean apOn(WifiManager wm, Map<String, String> st) {
        if (st != null && "up".equals(st.get("APSTATE"))) return true;
        if (M_IS_AP != null) {
            try {
                Object v = M_IS_AP.invoke(wm);
                if (v instanceof Boolean && ((Boolean) v)) return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /** 11=DISABLED 12=ENABLING 13=ENABLED 14=FAILED 10=DISABLING */
    public static int apState(WifiManager wm) {
        if (M_GET_AP_STATE != null) {
            try {
                Object v = M_GET_AP_STATE.invoke(wm);
                if (v instanceof Integer) return ((Integer) v).intValue();
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    public static String setAp(WifiManager wm, boolean on) {
        if (M_SET_AP == null) return "本机没有热点接口(API 缺失)";
        WifiConfiguration cfg = new WifiConfiguration();
        cfg.SSID = SSID;
        cfg.preSharedKey = PSK;
        cfg.hiddenSSID = false;
        cfg.allowedAuthAlgorithms.clear();
        cfg.allowedGroupCiphers.clear();
        cfg.allowedKeyManagement.clear();
        cfg.allowedPairwiseCiphers.clear();
        cfg.allowedProtocols.clear();
        cfg.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
        cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
        cfg.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
        cfg.allowedProtocols.set(WifiConfiguration.Protocol.WPA);
        cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
        cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
        cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
        cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.TKIP);
        try {
            Object r = M_SET_AP.invoke(wm, cfg, on);
            return String.valueOf(r);
        } catch (Throwable t) {
            return "ERR:" + t;
        }
    }
}
