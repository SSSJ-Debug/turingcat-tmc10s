/*
 * hcikey2 —— 接管 /dev/rtk_btusb 的正确姿势（分析得出）
 *
 * 关键：这个字符设备是 hci_uart 风格，必须先
 *         ioctl(HCIUARTSETPROTO, HCI_UART_H4)
 *       再 ioctl(HCIDEVUP)
 *       之后 write/read 才是真正的 HCI 包。
 *
 * 用法： hcikey2 [设备] [hex命令]
 *        不给命令默认发 HCI_Reset
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <sys/select.h>

#define HCIUARTSETPROTO _IOW('U', 200, int)
#define HCIUARTGETPROTO _IOR('U', 201, int)
#define HCIDEVUP        _IOW('H', 201, int)
#define HCIDEVDOWN      _IOW('H', 202, int)

static void hexdump(const char *tag, const uint8_t *b, int n) {
    printf("%s (%d 字节):", tag, n);
    for (int i = 0; i < n; i++) {
        if (i % 16 == 0) printf("\n  ");
        printf("%02x ", b[i]);
    }
    printf("\n");
}

/* 等一条完整 HCI 事件（按包头长度自动收全） */
static int recv_event(int fd, uint8_t *buf, int cap, int ms) {
    int total = 0;
    while (total < cap) {
        fd_set rs;
        FD_ZERO(&rs);
        FD_SET(fd, &rs);
        struct timeval tv = { ms / 1000, (ms % 1000) * 1000 };
        int r = select(fd + 1, &rs, NULL, NULL, &tv);
        if (r <= 0) break;
        int n = read(fd, buf + total, cap - total);
        if (n <= 0) break;
        total += n;
        /* 收到完整一包就返回：04 evt len payload */
        if (total >= 2) {
            int need = 2 + buf[1];
            if (total >= need) return need;
        }
    }
    return total;
}

int main(int argc, char **argv) {
    const char *dev = (argc > 1) ? argv[1] : "/dev/rtk_btusb";

    int fd = open(dev, O_RDWR | O_NOCTTY | O_NONBLOCK);
    if (fd < 0) { printf("open 失败 errno=%d (%s)\n", errno, strerror(errno)); return 1; }
    printf("open %s 成功 fd=%d\n", dev, fd);

    int noioctl = (argc >= 3 && strcmp(argv[2], "noioctl") == 0);
    if (noioctl) { printf("[noioctl 模式] 跳过所有 ioctl\n"); argv++; argc--; }
    errno = 0;
    int rc = noioctl ? 0 : ioctl(fd, HCIUARTSETPROTO, 0);          /* 0 = HCI_UART_H4 */
    printf("HCIUARTSETPROTO(H4) -> rc=%d errno=%d (%s)\n", rc, errno, strerror(errno));

    errno = 0;
    rc = noioctl ? 0 : ioctl(fd, HCIDEVUP, 0);
    printf("HCIDEVUP -> rc=%d errno=%d (%s)\n", rc, errno, strerror(errno));

    uint8_t cmd[300];
    int len = 0;

    /* 模式： hcikey2 <dev> adv <名称>  —— 设名字/CoD/扫描使能后常驻不关，供手机搜索 */
    if (argc >= 4 && strcmp(argv[2], "adv") == 0) {
        const char *nm = argv[3];
        uint8_t b1[252]; uint8_t buf2[256];
        int sl = 0; while (nm[sl] && sl < 248) sl++;
        b1[0]=0x01; b1[1]=0x13; b1[2]=0x0c; b1[3]=0xf8;
        for (int i=0;i<248;i++) b1[4+i] = (i<sl)?(uint8_t)nm[i]:0;
        write(fd, b1, 252); recv_event(fd, buf2, sizeof(buf2), 1500);
        printf("  名字已写: %s\n", nm);
        uint8_t cod[7] = {0x01,0x24,0x0c,0x03,0x14,0x04,0x24};
        write(fd, cod, 7); recv_event(fd, buf2, sizeof(buf2), 1500);
        printf("  CoD 已写: 0x240414\n");
        uint8_t se[5] = {0x01,0x1a,0x0c,0x01,0x03};
        write(fd, se, 5); recv_event(fd, buf2, sizeof(buf2), 1500);
        uint8_t rd[4] = {0x01,0x19,0x0c,0x00};
        write(fd, rd, 4);
        int n = recv_event(fd, buf2, sizeof(buf2), 1500);
        printf("  扫描使能读回: "); if(n>0) hexdump("", buf2, n); else printf("超时\n");
        printf("=== 进入常驻广播，保持 fd 不关（300 秒）===\n");
        fflush(stdout);
        for (int i=0;i<300;i++) sleep(1);
        close(fd);
        return 0;
    }

    /* 模式： hcikey2 <dev> scan  —— 同一 fd 内：写扫描使能 -> 立刻读回 -> 复位后读 */
    if (argc >= 3 && strcmp(argv[2], "scan") == 0) {
        uint8_t buf2[256];
        struct { uint8_t b[8]; int n; const char *tag; } seq[] = {
            {{0x01,0x1a,0x0c,0x01,0x03}, 5, "Write_Scan_Enable(3)"},
            {{0x01,0x19,0x0c,0x00},      4, "Read_Scan_Enable"},
            {{0x01,0x24,0x0c,0x03,0x14,0x04,0x24}, 7, "Write_CoD(0x240414)"},
            {{0x01,0x1a,0x0c,0x01,0x03}, 5, "Write_Scan_Enable(3) 再写"},
            {{0x01,0x19,0x0c,0x00},      4, "Read_Scan_Enable"},
        };
        for (unsigned k = 0; k < sizeof(seq)/sizeof(seq[0]); k++) {
            printf("--- %s ---\n", seq[k].tag);
            errno = 0;
            int w = write(fd, seq[k].b, seq[k].n);
            printf("  write=%d errno=%d\n", w, errno);
            int n2 = recv_event(fd, buf2, sizeof(buf2), 1500);
            if (n2 > 0) hexdump("  resp", buf2, n2);
            else printf("  超时无应答\n");
        }
        close(fd);
        return 0;
    }
    /* 模式： hcikey2 <dev> name <文本>   —— 改蓝牙本地名（Write_Local_Name 0x0C13） */
    if (argc >= 4 && strcmp(argv[2], "name") == 0) {
        const char *nm = argv[3];
        int sl = 0; while (nm[sl] && sl < 248) sl++;
        cmd[0] = 0x01; cmd[1] = 0x13; cmd[2] = 0x0c; cmd[3] = 0xf8;   /* len 248 */
        for (int i = 0; i < 248; i++) cmd[4 + i] = (i < sl) ? (uint8_t) nm[i] : 0x00;
        len = 252;
        printf("=== 设置本地名 = \"%s\" (%d 字节) ===\n", nm, sl);
        errno = 0;
        int wn = write(fd, cmd, len);
        printf("  write -> %d errno=%d (%s)\n", wn, errno, strerror(errno));
        close(fd);
        return 0;
    }
    if (argc >= 3) {
        const char *h = argv[2];
        while (h[0] && h[1] && len < (int)sizeof(cmd)) {
            unsigned v = 0;
            sscanf(h, "%2x", &v);
            cmd[len++] = (uint8_t) v;
            h += 2;
        }
    } else {
        uint8_t r[4] = {0x01, 0x03, 0x0c, 0x00};      /* HCI_Reset */
        memcpy(cmd, r, 4);
        len = 4;
    }

    printf("=== 发送 %d 字节 ===\n", len);
    hexdump("  ", cmd, len);
    errno = 0;
    int w = write(fd, cmd, len);
    printf("  write -> %d errno=%d (%s)\n", w, errno, strerror(errno));

    uint8_t buf[512];
    int n = recv_event(fd, buf, sizeof(buf), 3000);
    if (n > 0) hexdump("★ 收到应答", buf, n);
    else printf("  读不到任何字节（超时）\n");

    close(fd);
    return 0;
}
