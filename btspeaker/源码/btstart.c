/* btstart —— 脱离父进程启动 btsink（安卓 4.4 没有 setsid/nohup） */
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>

int main(void) {
    pid_t p = fork();
    if (p < 0) { perror("fork"); return 1; }
    if (p > 0) return 0;                  /* 父进程立刻返回，子进程继续 */

    setsid();                             /* 脱离控制终端，父 shell 退出不影响 */

    int fd = open("/data/local/tmp/btsink_out.log",
                  O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd >= 0) { dup2(fd, 1); dup2(fd, 2); }
    int dn = open("/dev/null", O_RDONLY);
    if (dn >= 0) dup2(dn, 0);

    setenv("CLASSPATH", "/data/local/tmp/btsink.jar", 1);

    execl("/system/bin/app_process", "app_process", "/",
          "com.lm.btsink.BtSink", (char *) 0);
    perror("execl");
    return 1;
}
