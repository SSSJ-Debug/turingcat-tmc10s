package com.lm.btsink;

/** SBC 解码器（原生库，Open Interface codec / Apache-2.0） */
public class SbcCodec {

    private static boolean loaded;
    private long h;

    static {
        try {
            System.load(Cfg.get("sbc.so", "/data/local/tmp/libsbcjni.so"));
            loaded = true;
        } catch (Throwable t) {
            BtSink.log("SBC 原生库加载失败: " + t);
        }
    }

    public static boolean available() { return loaded; }

    public SbcCodec(int maxChannels) {
        if (loaded) h = nInit(maxChannels);
    }

    /** 解一帧；返回样本数，负数表示错误码 */
    public int decode(byte[] in, int off, int len, short[] out) {
        if (h == 0) return -1;
        return nDecode(h, in, off, len, out);
    }

    public int sampleRate() { return h == 0 ? 44100 : nRate(h); }
    public int channels()   { return h == 0 ? 2 : nChannels(h); }
    public int blocks()     { return h == 0 ? 16 : nFrames(h); }
    public void close()     { if (h != 0) { nFree(h); h = 0; } }

    static native long nInit(int maxChannels);
    static native int nDecode(long h, byte[] in, int off, int len, short[] out);
    static native int nRate(long h);
    static native int nChannels(long h);
    static native int nFrames(long h);
    static native void nFree(long h);
}
