#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
央视 1-12 转码中转（跑在跳板机 192.168.1.200，端口 8899）

背景（已用字节级验证确认）：
  联通 IPTV 平台给央视 1-12 只有一路 1920x1080 隔行(1080i) High@4.0 / 8.0~8.8Mbps。
  图灵猫(S5P4418)的硬解器吃不动这么高的码率，画面会块状错色、跳跳跳。
  同一平台 CCTV-13(0013) 是 720x576 逐行 3Mbps，同一台盒子完全正常。
  所以解法：在此机器上把 1080i 8.8M 实时转成 960x540 / 1.7Mbps 逐行，盒子播这个。
  实测 Atom x5-Z8350 约 1.8 倍速，单路够用。

设计要点：
  * 不用 ffmpeg 直接读 HLS 列表（上游列表有坏标签、MEDIA-SEQUENCE 也是错的，
    ffmpeg 会一直等，实测冷启动能拖到 40~65 秒）。
  * 改成本进程按序拉分片，以连续 MPEG-TS 流从 stdin 喂给 ffmpeg —— 简单、稳、起播快。
  * 分片积压超过 3 片就跳到最新的，避免延迟越积越大。
  * 闲置 120 秒自动关掉转码，不白烧 CPU。

路由：
  GET /cctv<N>.m3u8    N=1..12 转码后的播放列表
  GET /cctv<N>/<file>  转码后的分片
  GET /ping            自检
"""
import os
import re
import time
import threading
import subprocess
import urllib.request
import http.server
import socketserver
from concurrent.futures import ThreadPoolExecutor, as_completed

PORT = 8899
UP_BASE = "http://124.165.251.82:85/tsfile/live/"
SEG_BASE = "http://124.165.251.82:85/tsfile/live/"
ROOT = "/tmp/tlmrelay"
FFMPEG = "/usr/bin/ffmpeg"
IDLE_KILL = 120
UA = "TlmRelay/2.0"

_lock = threading.Lock()
_state = {}      # n -> {"p": Popen, "last": ts}


def out_dir(n):
    return os.path.join(ROOT, "out%d" % n)


def fetch(url, timeout=10):
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Cache-Control": "no-cache"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def fetch_parallel(url, workers=10, timeout=10):
    """上游按「每连接」限速约 1.4Mbps，单连接下不满 8.8Mbps 的流。
       这里用多连接 Range 分块把聚合速度拉上去（实测 8 路 ≈ 8.9Mbps）。"""
    # 先探总长度
    total = None
    try:
        req = urllib.request.Request(url, headers={"User-Agent": UA, "Range": "bytes=0-0"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            cr = r.headers.get("Content-Range", "")
            m = re.search(r"/(\d+)$", cr)
            if m:
                total = int(m.group(1))
    except Exception:
        total = None
    if not total or total <= 0:
        return fetch(url, timeout=timeout)

    n = max(2, min(workers, total // 200000 + 1))
    step = (total + n - 1) // n
    parts = [None] * n

    def one(i):
        a = i * step
        b = min(total - 1, a + step - 1)
        if a > b:
            return i, b""
        for _ in range(3):
            try:
                req = urllib.request.Request(
                    url, headers={"User-Agent": UA, "Range": "bytes=%d-%d" % (a, b)})
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    d = r.read()
                if len(d) == b - a + 1:
                    return i, d
            except Exception:
                time.sleep(0.2)
        return i, None

    with ThreadPoolExecutor(max_workers=n) as ex:
        futs = [ex.submit(one, i) for i in range(n)]
        for f in as_completed(futs):
            i, d = f.result()
            if d is None:
                return fetch(url, timeout=timeout)     # 有一块失败就退回单连接
            parts[i] = d
    return b"".join(parts)


def seg_list(n):
    """取上游分片名（按时间先后），自动丢掉 ## 坏标签"""
    url = UP_BASE + "%04d_1.m3u8?key=txiptv&playlive=1&authid=0" % n
    raw = fetch(url).decode("utf-8", "ignore")
    out = []
    for line in raw.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        out.append(line)
    return out


def seg_seq(name):
    m = re.search(r"_(\d+)\.ts", name.split("?")[0])
    return int(m.group(1)) if m else -1


def log(msg):
    try:
        print("[%.1f] %s" % (time.time() % 10000, msg), flush=True)
    except Exception:
        pass


def feeder(n, proc):
    """按序把分片写进 ffmpeg stdin"""
    last = None
    log("feed start ch=%d" % n)
    while proc.poll() is None:
        try:
            segs = seg_list(n)
            log("ch=%d 取到 %d 片 末片=%s" % (n, len(segs), segs[-1][:28] if segs else "-"))
            if not segs:
                time.sleep(1)
                continue
            if last is None:
                # 起播不要抓最新那片（上游可能还没写完，会一直卡到超时），
                # 从倒数第 3 片起播，那几片一定是完整的
                todo = segs[-3:-1] if len(segs) >= 3 else segs[:1]
            else:
                todo = [s for s in segs if seg_seq(s) > last]
                if not todo:
                    time.sleep(1)
                    continue
                if len(todo) > 3:                 # 落后太多就跳到最新两片
                    todo = todo[-2:]
            for s in todo:
                if proc.poll() is not None:
                    return
                try:
                    data = fetch_parallel(SEG_BASE + s, workers=20, timeout=8)
                    log("ch=%d 下载 %s -> %d KB" % (n, s[:26], len(data) // 1024))
                except Exception as e:
                    log("ch=%d 下载失败 %s: %r" % (n, s[:26], e))
                    if last is None:
                        last = 0
                    last = max(last, seg_seq(s))
                    continue
                try:
                    proc.stdin.write(data)
                    proc.stdin.flush()
                    log("ch=%d 已送 ffmpeg %d KB" % (n, len(data) // 1024))
                except Exception as e:
                    log("ch=%d 写 stdin 失败: %r" % (n, e))
                    return
                last = seg_seq(s)
            time.sleep(0.3)
        except Exception as e:
            log("ch=%d 循环异常: %r" % (n, e))
            time.sleep(1)
    log("ch=%d feeder 退出 rc=%s" % (n, proc.poll()))
    try:
        proc.stdin.close()
    except Exception:
        pass


def start(n):
    with _lock:
        st = _state.get(n)
        if st and st["p"].poll() is None:
            st["last"] = time.time()
            return
        d = out_dir(n)
        os.makedirs(d, exist_ok=True)
        for f in os.listdir(d):
            try:
                os.remove(os.path.join(d, f))
            except OSError:
                pass
        cmd = [FFMPEG, "-nostdin", "-v", "error",
               "-fflags", "nobuffer", "-probesize", "300000", "-analyzeduration", "300000",
               "-f", "mpegts", "-i", "pipe:0",
               "-vf", "yadif,scale=960:544,format=yuv420p",
               "-profile:v", "main",
               "-colorspace", "bt709", "-color_primaries", "bt709",
               "-color_trc", "bt709", "-color_range", "tv",
               "-x264-params", "repeat-headers=1",
               "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
               "-threads", "3", "-g", "50", "-keyint_min", "50", "-sc_threshold", "0",
               "-b:v", "1700k", "-maxrate", "2100k", "-bufsize", "3600k",
               "-c:a", "aac", "-b:a", "96k", "-ar", "44100", "-ac", "2",
               "-f", "hls", "-hls_time", "2", "-hls_list_size", "6",
               "-hls_flags", "delete_segments+omit_endlist",
               "-hls_segment_filename", os.path.join(d, "s%05d.ts"),
               os.path.join(d, "index.m3u8")]
        log = open(os.path.join(d, "ffmpeg.log"), "ab")
        p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=log, stderr=log)
        threading.Thread(target=feeder, args=(n, p), daemon=True).start()
        _state[n] = {"p": p, "last": time.time()}


def stop(n):
    with _lock:
        st = _state.pop(n, None)
        if st and st["p"].poll() is None:
            try:
                st["p"].kill()
                st["p"].wait(timeout=5)
            except Exception:
                pass


def watchdog():
    while True:
        time.sleep(10)
        now = time.time()
        for n in list(_state.keys()):
            if now - _state[n].get("last", 0) > IDLE_KILL:
                stop(n)


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt, *args):
        pass

    def send(self, code, body, ctype="text/plain; charset=utf-8"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store, no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        try:
            self.wfile.write(body)
        except Exception:
            pass

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/ping":
            return self.send(200, b"ok")
        m = re.match(r"^/cctv(\d{1,2})\.m3u8$", path)
        if m:
            return self.playlist(int(m.group(1)))
        m = re.match(r"^/cctv(\d{1,2})/([A-Za-z0-9_.-]+)$", path)
        if m:
            return self.seg(int(m.group(1)), m.group(2))
        self.send(404, b"not found")

    def playlist(self, n):
        if not (1 <= n <= 12):
            return self.send(404, b"bad channel")
        st = _state.get(n)
        if st:
            st["last"] = time.time()
        start(n)
        idx = os.path.join(out_dir(n), "index.m3u8")
        t0 = time.time()
        body = None
        while time.time() - t0 < 3:
            try:
                if os.path.getsize(idx) > 0:
                    txt = open(idx, "r", encoding="utf-8", errors="ignore").read()
                    if "#EXTINF" in txt:
                        body = txt
                        break
            except OSError:
                pass
            time.sleep(0.15)
        if body is None:
            return self.send(503, b"warming up")
        out = []
        for line in body.splitlines():
            line = line.strip()
            if not line:
                continue
            out.append(line if line.startswith("#") else "/cctv%d/%s" % (n, line))
        self.send(200, ("\n".join(out) + "\n").encode(), "application/vnd.apple.mpegurl")

    def seg(self, n, name):
        st = _state.get(n)
        if st:
            st["last"] = time.time()
        p = os.path.join(out_dir(n), name)
        try:
            with open(p, "rb") as f:
                body = f.read()
        except OSError:
            return self.send(404, b"no seg")
        # 支持 Range：App 自带的代理是按 512KB 块用 Range 拉分片的
        rng = self.headers.get("Range")
        if rng and rng.startswith("bytes="):
            m = re.match(r"bytes=(\d*)-(\d*)", rng)
            if m:
                a = int(m.group(1)) if m.group(1) else 0
                b = int(m.group(2)) if m.group(2) else len(body) - 1
                a = max(0, min(a, len(body) - 1))
                b = max(a, min(b, len(body) - 1))
                part = body[a:b + 1]
                self.send_response(206)
                self.send_header("Content-Type", "video/mp2t")
                self.send_header("Content-Length", str(len(part)))
                self.send_header("Content-Range", "bytes %d-%d/%d" % (a, b, len(body)))
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Cache-Control", "no-store, no-cache")
                self.send_header("Connection", "close")
                self.end_headers()
                try:
                    self.wfile.write(part)
                except Exception:
                    pass
                return
        self.send(200, body, "video/mp2t")


class Srv(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    os.makedirs(ROOT, exist_ok=True)
    threading.Thread(target=watchdog, daemon=True).start()
    Srv(("0.0.0.0", PORT), H).serve_forever()


if __name__ == "__main__":
    main()
