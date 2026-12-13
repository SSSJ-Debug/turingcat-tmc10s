/*
 * jni_btsink.c —— 为 RTL8723BU 面板定制的 libsbcjni.so
 *
 * 两件事：
 *   1) NativeTty：打开 /dev/rtk_btusb，并且**必须**先
 *        ioctl(HCIUARTSETPROTO, HCI_UART_H4) 再 ioctl(HCIDEVUP)
 *      否则驱动里 "hci running" 为 0，write 直接被丢（实测：写完 0 应答）。
 *      这是本项目移植到这颗芯片的核心修正，原 sbcjni.c 是给 BCM4330 的 tty 写的。
 *   2) SbcCodec：用 BlueZ 的 sbc.c 实现（原来那份 OI codec 源码没随项目提供）。
 *
 * JNI 方法名/签名与项目自带的 btsink.jar 完全一致。
 */
#include <jni.h>
#include <stdint.h>
#include <sys/types.h>
#include <stdlib.h>

/* shim.c 提供的系统调用封装（不依赖 libc） */
extern int  btk_open(const char *path, int flags);
extern long btk_read(int fd, void *buf, size_t n);
extern long btk_write(int fd, const void *buf, size_t n);
extern int  btk_close(int fd);
extern int  btk_ioctl(int fd, unsigned long req, long arg);
extern int  btk_fcntl(int fd, int cmd, long arg);
extern int *__errno_location(void);

#define O_RDWR   0x0002
#define O_NOCTTY 0x0100
#define O_NONBLOCK 0x0800
#define F_GETFL 3
#define F_SETFL 4

static int btk_errno(void) { return *__errno_location(); }

#include "sbc.h"

/* hci_uart.h 标准定义；协议 0 = HCI_UART_H4 */
#define BTK_IOW(type,nr,size) ((1u<<30)|((size)<<16)|((type)<<8)|(nr))
#define HCIUARTSETPROTO BTK_IOW('U', 200, 4)
#define HCIDEVUP        BTK_IOW('H', 201, 4)

/* ======================= SbcCodec ======================= */

JNIEXPORT jlong JNICALL
Java_com_lm_btsink_SbcCodec_nInit(JNIEnv *e, jclass c, jint maxCh) {
    (void) e; (void) c; (void) maxCh;
    sbc_t *s = (sbc_t *) malloc(sizeof(sbc_t));
    if (!s) return 0;
    if (sbc_init(s, 0) != 0) { free(s); return 0; }
    return (jlong) (intptr_t) s;
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_SbcCodec_nDecode(JNIEnv *e, jclass c, jlong h,
                                    jbyteArray in, jint off, jint len, jshortArray out) {
    sbc_t *s = (sbc_t *) (intptr_t) h;
    if (!s) return -1;

    jbyte  *ib = (*e)->GetByteArrayElements(e, in, NULL);
    jshort *ob = (*e)->GetShortArrayElements(e, out, NULL);

    size_t out_bytes = (size_t) (*e)->GetArrayLength(e, out) * sizeof(jshort);
    size_t written = 0;

    ssize_t used = sbc_decode(s, ib + off, (size_t) len, ob, out_bytes, &written);

    /* 诊断：记录前若干次解码结果 */
    {
        static int calls;
        char m[80]; int k = 0;
        const char *p0 = " head="; 
        const char *p1 = "DEC in="; while (*p1) m[k++] = *p1++;
        int v = len; char t[12]; int tt = 0;
        if (!v) t[tt++] = '0';
        while (v) { t[tt++] = (char)('0' + v % 10); v /= 10; }
        while (tt) m[k++] = t[--tt];
        while (*p0) m[k++] = *p0++;
        for (int q = 0; q < 4 && q < len; q++) {
            unsigned char c = (unsigned char) ib[off + q];
            const char *H = "0123456789abcdef";
            m[k++] = H[c >> 4]; m[k++] = H[c & 15];
        }
        const char *p2 = " used="; while (*p2) m[k++] = *p2++;
        v = (int) used; tt = 0;
        if (v < 0) { m[k++] = '-'; v = -v; }
        if (!v) t[tt++] = '0';
        while (v) { t[tt++] = (char)('0' + v % 10); v /= 10; }
        while (tt) m[k++] = t[--tt];
        const char *p3 = " wr="; while (*p3) m[k++] = *p3++;
        v = (int) written; tt = 0;
        if (!v) t[tt++] = '0';
        while (v) { t[tt++] = (char)('0' + v % 10); v /= 10; }
        while (tt) m[k++] = t[--tt];
        m[k++] = '\n';
        if (calls < 30 || (calls % 200) == 0) {
            int f = btk_open("/data/local/tmp/dec.log", 0x0241);
            if (f >= 0) { btk_write(f, m, (size_t) k); btk_close(f); }
        }
        calls++;
    }

    (*e)->ReleaseByteArrayElements(e, in, ib, JNI_ABORT);
    (*e)->ReleaseShortArrayElements(e, out, ob, 0);

    if (used < 0) return -2;

    int n = (int) (written / 2);          /* 以 short 个数返回，与 Java 侧约定一致 */
    if (n > 0xffff) n = 0xffff;
    return ((int) (used & 0xffff) << 16) | (n & 0xffff);
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_SbcCodec_nRate(JNIEnv *e, jclass c, jlong h) {
    (void) e; (void) c;
    sbc_t *s = (sbc_t *) (intptr_t) h;
    if (!s) return 44100;
    switch (s->frequency) {
        case SBC_FREQ_16000: return 16000;
        case SBC_FREQ_32000: return 32000;
        case SBC_FREQ_48000: return 48000;
        default:             return 44100;
    }
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_SbcCodec_nChannels(JNIEnv *e, jclass c, jlong h) {
    (void) e; (void) c;
    sbc_t *s = (sbc_t *) (intptr_t) h;
    if (!s) return 2;
    return (s->mode == SBC_MODE_MONO) ? 1 : 2;
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_SbcCodec_nFrames(JNIEnv *e, jclass c, jlong h) {
    (void) e; (void) c;
    sbc_t *s = (sbc_t *) (intptr_t) h;
    if (!s) return 16;
    switch (s->blocks) {
        case SBC_BLK_4:  return 4;
        case SBC_BLK_8:  return 8;
        case SBC_BLK_12: return 12;
        default:         return 16;
    }
}

JNIEXPORT void JNICALL
Java_com_lm_btsink_SbcCodec_nFree(JNIEnv *e, jclass c, jlong h) {
    (void) e; (void) c;
    sbc_t *s = (sbc_t *) (intptr_t) h;
    if (s) { sbc_finish(s); free(s); }
}


/* 调试埋点：写文件，定位卡死位置 */
static void mklog(const char *s, int len) {
    int f = btk_open("/data/local/tmp/nopen.log", 0x0241 /*WRONLY|CREAT|APPEND*/);
    if (f >= 0) { btk_write(f, s, (size_t) len); btk_close(f); }
}
#define MK(x) mklog(x, (int)(sizeof(x)-1))

/* ======================= NativeTty ======================= */

JNIEXPORT jint JNICALL
Java_com_lm_btsink_NativeTty_nOpen(JNIEnv *e, jclass c, jstring path) {
    (void) c;
    const char *p = (*e)->GetStringUTFChars(e, path, NULL);
    MK("1:enter nOpen\n");
    int fd = btk_open(p, O_RDWR | O_NOCTTY | O_NONBLOCK);
    (*e)->ReleaseStringUTFChars(e, path, p);
    if (fd < 0) { MK("2:open failed\n"); return -btk_errno(); }
    MK("3:open ok\n");

    /* ★ 核心修正：这颗芯片是 hci_uart 风格字符设备，必须设协议 + 拉起 */
    MK("4:before setproto\n");
    int r1 = btk_ioctl(fd, HCIUARTSETPROTO, 0);
    MK("5:after setproto\n");   /* 0 = HCI_UART_H4 */
    int r2 = btk_ioctl(fd, HCIDEVUP, 0);
    MK("6:after hcidevup\n");
    (void) r1; (void) r2;

    /* 不做排空：该驱动即便 O_NONBLOCK 也会阻塞读（实测卡死），
       残留字节由上层 HCI 帧解析的 0x04 同步自行纠偏 */
    MK("7:drain skipped\n");
    int fl = btk_fcntl(fd, F_GETFL, 0);
    if (fl >= 0) btk_fcntl(fd, F_SETFL, fl & ~O_NONBLOCK);
    MK("8:return fd\n");
    return fd;
}

/* 老版本 jar 会调它设波特率；字符设备不需要，做成空操作 */
JNIEXPORT jint JNICALL
Java_com_lm_btsink_NativeTty_nSetRate(JNIEnv *e, jclass c, jint fd, jint rate) {
    (void) e; (void) c; (void) fd; (void) rate;
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_NativeTty_nRead(JNIEnv *e, jclass c, jint fd, jbyteArray buf, jint off, jint len) {
    (void) c;
    jbyte *b = (*e)->GetByteArrayElements(e, buf, NULL);
    long n = btk_read(fd, b + off, (size_t) len);
    int err = btk_errno();
    (*e)->ReleaseByteArrayElements(e, buf, b, 0);

    /* 诊断：统计读到的字节，特别是大于 50 字节的包（媒体包都很长） */
    {
        static unsigned long total_bytes, big_pkts, logs;
        static unsigned char msg[64];
        if (n > 0) {
            total_bytes += (unsigned long) n;
            if (n > 50) big_pkts++;
            if (logs < 25 && n > 50) {
                logs++;
                /* 手工拼一行，避免依赖 snprintf */
                const char *p = "RX big n="; int k = 0;
                while (p[k]) { msg[k] = (unsigned char) p[k]; k++; }
                /* 十进制长度 */
                unsigned long v = (unsigned long) n; char tmp[12]; int t = 0;
                if (!v) tmp[t++] = '0';
                while (v) { tmp[t++] = (char) ('0' + v % 10); v /= 10; }
                while (t) msg[k++] = (unsigned char) tmp[--t];
                msg[k++] = '\n';
                int f = btk_open("/data/local/tmp/rx.log", 0x0241);
                if (f >= 0) { btk_write(f, msg, (size_t) k); btk_close(f); }
            }
        }
    }

    return (n < 0) ? -err : (jint) n;
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_NativeTty_nReadByte(JNIEnv *e, jclass c, jint fd) {
    (void) e; (void) c;
    unsigned char b;
    long n = btk_read(fd, &b, 1);
    if (n == 1) return (jint) b;
    return (n < 0) ? -btk_errno() : -1000;
}

JNIEXPORT jint JNICALL
Java_com_lm_btsink_NativeTty_nWrite(JNIEnv *e, jclass c, jint fd, jbyteArray buf, jint off, jint len) {
    (void) c;
    jbyte *b = (*e)->GetByteArrayElements(e, buf, NULL);

    /* ★ 名字过滤器（全文替换）
       jar 里写死的名字出现在多个地方：Write_Local_Name(0x0C13)、
       Write_Extended_Inquiry_Response(0x0C52) 的 EIR 负载等。
       手机扫描时看到的名字其实多来自 EIR。
       旧名 "T70L 音箱" 与新名 "TLM-SPEAKER" 都是 11 字节，等长替换，
       不改动任何长度字段，结构安全。 */
    {
        static const jbyte OLDN[11] = {'T','7','0','L',' ', (jbyte)0xE9,(jbyte)0x9F,(jbyte)0xB3,(jbyte)0xE7,(jbyte)0xAE,(jbyte)0xB1};
        static const jbyte NEWN[11] = {'T','L','M',' ','C','a','t',' ','0','0','1'};
        for (int p = off; p + 11 <= off + len; p++) {
            int k = 0;
            while (k < 11 && b[p + k] == OLDN[k]) k++;
            if (k == 11) {
                for (int m = 0; m < 11; m++) b[p + m] = NEWN[m];
                p += 10;
            }
        }
    }

    long n = btk_write(fd, b + off, (size_t) len);
    int err = btk_errno();
    (*e)->ReleaseByteArrayElements(e, buf, b, JNI_ABORT);
    return (n < 0) ? -err : (jint) n;
}

JNIEXPORT void JNICALL
Java_com_lm_btsink_NativeTty_nClose(JNIEnv *e, jclass c, jint fd) {
    (void) e; (void) c;
    if (fd >= 0) btk_close(fd);
}
