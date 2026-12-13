#include <stdio.h>
#include <unistd.h>
#include <errno.h>
#include <string.h>
#include <fcntl.h>

int main(void) {
    const char *target = "/dev/rtk_btusb";
    const char *linkname = "/dev/ttyS1";

    unlink(linkname);
    if (symlink(target, linkname) == 0) {
        printf("symlink %s -> %s 成功\n", linkname, target);
    } else {
        printf("symlink 失败: %s\n", strerror(errno));
    }

    /* 顺带验证一下能否打开并作 HCI 交互 */
    int fd = open(linkname, O_RDWR);
    if (fd < 0) { printf("打开 %s 失败: %s\n", linkname, strerror(errno)); return 1; }
    printf("打开 %s 成功 fd=%d\n", linkname, fd);
    close(fd);
    return 0;
}
