package com.lm.btsink;

/** 原生串口访问：raw 模式，二进制安全 */
public class NativeTty {

    private static boolean loaded;

    static {
        try {
            System.load(Cfg.get("sbc.so", "/data/local/tmp/libsbcjni.so"));
            loaded = true;
        } catch (Throwable t) {
            BtSink.log("串口原生库加载失败: " + t);
        }
    }

    public static boolean available() { return loaded; }

    private int fd = -1;

    public boolean open(String path) {
        if (!loaded) return false;
        int r = nOpen(path);
        if (r < 0) { BtSink.log("打开 " + path + " 失败 errno=" + (-r)); return false; }
        fd = r;
        return true;
    }

    public int fd() { return fd; }
    public int readByte() { return fd < 0 ? -1 : nReadByte(fd); }
    public int read(byte[] b, int off, int len) { return fd < 0 ? -1 : nRead(fd, b, off, len); }
    public int write(byte[] b, int off, int len) { return fd < 0 ? -1 : nWrite(fd, b, off, len); }
    public void close() { if (fd >= 0) { nClose(fd); fd = -1; } }

    static native int nOpen(String path);
    static native int nReadByte(int fd);
    static native int nRead(int fd, byte[] b, int off, int len);
    static native int nWrite(int fd, byte[] b, int off, int len);
    static native void nClose(int fd);
}
