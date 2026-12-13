#!/usr/bin/env python3
"""Send command(s) to the UART console and print what comes back.

usage:
  serial_cmd.py /dev/ttyUSB1 "command" [seconds]
  serial_cmd.py /dev/ttyUSB1 @/path/to/cmd.txt [seconds]

If the argument starts with '@', the file content (all lines) is sent
verbatim, so quoting is never mangled by layers of shells.
"""
import os
import select
import subprocess
import sys
import time

dev = sys.argv[1]
arg = sys.argv[2] if len(sys.argv) > 2 else ""
dur = float(sys.argv[3]) if len(sys.argv) > 3 else 3.0

if arg.startswith("@"):
    with open(arg[1:], "r", encoding="utf-8") as fh:
        payload = fh.read()
else:
    payload = arg + "\n"

subprocess.run(
    ["stty", "-F", dev, "115200", "cs8", "-cstopb", "-parenb",
     "raw", "-echo", "clocal", "-crtscts"],
    check=False,
)

fd = os.open(dev, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
try:
    os.write(fd, b"\r\n")
    time.sleep(0.25)
    while True:
        r, _, _ = select.select([fd], [], [], 0.05)
        if not r:
            break
        try:
            os.read(fd, 65536)
        except BlockingIOError:
            break

    if payload:
        # send line by line until the reader-emulated flow control catches up
        for line in payload.splitlines(True):
            os.write(fd, line.encode())
            time.sleep(0.12)

    buf = b""
    end = time.time() + dur
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.2)
        if r:
            try:
                buf += os.read(fd, 65536)
            except BlockingIOError:
                pass
finally:
    os.close(fd)

sys.stdout.buffer.write(buf.replace(b"\x00", b""))
sys.stdout.buffer.write(b"\n")
