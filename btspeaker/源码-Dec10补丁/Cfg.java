package com.lm.btsink;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.HashMap;
import java.util.Map;

/**
 * 运行配置：换设备只改配置，不改代码。
 *
 * 取值优先级（高 → 低）：
 *   1. 系统属性  -Dbtsink.&lt;key&gt;=value
 *   2. 配置文件  默认 /data/local/tmp/btsink.conf，可用 -Dbtsink.conf 指定
 *   3. 代码里的默认值（第三参数）
 *
 * 配置文件格式（一行一条，# 开头为注释）：
 *   hci.dev=/dev/ttyS1
 *   bt.name=我的音箱
 *
 * 所有 key 见项目根的 btsink.conf.example。
 */
public final class Cfg {

    private static final Map<String, String> FILE = new HashMap<String, String>();
    private static boolean loaded;

    private Cfg() {}

    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        String p = System.getProperty("btsink.conf", "/data/local/tmp/btsink.conf");
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(p));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.length() == 0 || line.charAt(0) == '#') continue;
                int i = line.indexOf('=');
                if (i <= 0) continue;
                FILE.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
            }
        } catch (Exception e) {
            // 没有配置文件是正常情况，全部走默认值。此处不写日志，避免与 BtSink.log 循环依赖。
        } finally {
            if (r != null) try { r.close(); } catch (Exception e) {}
        }
    }

    public static String get(String key, String def) {
        String v = System.getProperty("btsink." + key);
        if (v != null && v.length() > 0) return v;
        load();
        v = FILE.get(key);
        if (v != null && v.length() > 0) return v;
        return def;
    }

    public static int getInt(String key, int def) {
        String v = get(key, null);
        if (v == null) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (Exception e) {
            return def;
        }
    }

    public static boolean getBool(String key, boolean def) {
        String v = get(key, null);
        if (v == null) return def;
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }
}
