# 08 · Home Assistant 移植

> 目标：在这台 828 MB 内存、内核 3.4.39、Android 4.4 的机器上跑起 **Home Assistant Core**。
>
> 结果：**真的跑起来了**（HA 2024.3.3，官方 armv7 镜像，chroot 方式）。
> 最后**主动移除**，因为 828 MB 内存跑 HA 太勉强。

---

## 1. 结论先说

| 项 | 实测值 |
|---|---|
| 版本 | Home Assistant **2024.3.3**（官方 armv7 镜像内容，不是网页壳） |
| 运行方式 | Alpine rootfs + **chroot**，Python **3.12.2** |
| 访问 | `http://<设备IP>:8123` |
| 引导 | 四步全 done（user / core_config / analytics / integration） |
| 内存增量 | **约 128 MB**（空闲 290 MB → 162 MB） |
| 开机自启 | 写进 `/system/etc/install-recovery.sh` |

---

## 2. 为什么用官方镜像而不是 pip 装

**pip 装 HA 在 armv7 上是死路一条**：

- HA 对依赖**严格 pin 版本**
- 32 位 ARM 缺 `aiohttp==3.8.5`、`cryptography==41.0.1` 等 wheel
- 源码编译在 Cortex-A9 上**几乎不可能**（有的包要 Rust / 要 cmake / 要几小时）

**解法**：直接拉 HA 官方镜像
`ghcr.io/home-assistant/armv7-homeassistant:2024.3.3`（30 层、545 MB），
解包成 rootfs。

- 里面 Python 与全部依赖都是**预编译好的**，零编译
- 镜像基于 **musl libc**，在**内核 3.4.39 上可正常运行**（实测 Python 3.12.2 起得来）

---

## 3. 目录结构

```
/data/local/ha/haos/          Alpine rootfs（1947 MB，含 Python 3.12 + HA 全部依赖）
/data/local/ha/haos/config/   HA 配置目录（configuration.yaml、.storage）
/data/local/ha/ha.log         HA 运行日志
/data/local/ha/mem.log        每 15 秒一条内存曲线
/data/local/tmp/ha_run.sh     启动脚本（挂载 + 写配置 + chroot 起 python）
```

---

## 4. 启动

```sh
# 手动起（root）
su 0 /data/local/tmp/dstart /system/bin/sh /data/local/tmp/ha_run.sh

# 看日志 / 看内存
su 0 busybox tail -20 /data/local/ha/ha.log
su 0 busybox tail -10 /data/local/ha/mem.log
```

`ha_run.sh` 的骨架：

```sh
ROOT=/data/local/ha/haos
mount --bind /dev  $ROOT/dev
mount --bind /proc $ROOT/proc
mount --bind /sys  $ROOT/sys
chroot $ROOT /usr/local/bin/python3.12 -m homeassistant --config /config >> /data/local/ha/ha.log 2>&1
```

---

## 5. 五个坑（都踩过）

### 5.1 chroot 内路径必须是 `/usr/local/bin/python3.12`

写成宿主的绝对路径（`/data/local/ha/haos/usr/local/bin/python3.12`）会报
`No such file or directory` —— 因为 chroot 之后 `/` 就是 rootfs 了。

### 5.2 必须先 `mount --bind /dev`

不挂 `/dev` 的话，Python 报：

```
failed to get random numbers
```

（`/dev/urandom` 找不到）。

### 5.3 日志重定向要写在脚本内部

靠外层 `dstart ... > log` **会丢**。必须在 `ha_run.sh` 里自己 `>>`。

### 5.4 安卓 shell 没有 `sort` / `wc` 原生命令

脚本里一律加 `busybox` 前缀。

### 5.5 `pm disable-user` 在内存紧张时会被系统 KILL

**别在 HA 运行时批量禁用包**，会中途被杀，`pm` 状态可能半残。

---

## 6. 内存红线（重要）

总内存 **828 MB**，**内核 `CONFIG_SWAP` 未开、也没有 zram**，没有交换可用。

| 状态 | free |
|---|---|
| 干净开机 | 290 MB |
| + HA 运行 | **162 MB** |
| HA 首次启动峰值 | 曾压到极低 → **adbd 无法 fork，`adb shell` 卡死** |

**关键应急知识**：

> 真卡死了（`adb shell` 无响应），**`adb reboot` 仍然可用** ——
> 它不依赖 shell 服务，走的是 USB/TCP 协议层。重启即恢复。

---

## 7. 为什么最后移除

用户决定：**这台机器不适合跑 HA**。

- 828 MB 内存，HA 常驻 128 MB，一跑重活就 OOM
- 没有 swap，没有 zram，没有任何缓冲
- 前台还要跑电视 / 蓝牙音频，抢内存

**移除操作**（这里有个坑）：

```bash
# ❌ 错误：前台 rm 1.9G 会把 adb shell 卡死
rm -rf /data/local/ha/haos

# ✅ 正确：先改名，再后台删
mv /data/local/ha/haos /data/local/ha/haos.del
/data/local/tmp/dstart /system/bin/sh -c 'busybox rm -rf /data/local/ha/haos.del'
```

**效果**：`/data` 使用率 **62% → 22%**，腾出约 2.3 GB。

---

## 8. 如果你也想要手机 App 端的 HA

`hapanel/` 目录里有做过的实验（未采用）：

- `apk/`：两个自编译的 **ARM 版 System WebView / Bromite WebView**（因为 4.4 自带 WebView 太老，HA 前端跑不动）
- `src/ha-android/`：Home Assistant 官方 Android App 的部分源码（Kotlin，含 `microwakeword`）
- `captest.html` / `captest.png`：WebView 能力测试页

**结论**：4.4 上的 WebView 太老，HA 前端（现代 JS）跑不起来。这条路没走通。

---

## 9. 一句话总结

> **能跑，但别跑。**
> 官方镜像 chroot 这个思路是对的（零编译，绕开 armv7 wheel 地狱），
> 但 828 MB 无 swap 的机器是硬伤 —— 想在这台设备上玩智能家居中枢，
> 不如把这台机器当"前端面板"，HA 跑在别的地方。
