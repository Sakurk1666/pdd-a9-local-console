#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""USB 网关: 让局域网里的其他设备访问「只连了摄像头热点」的旧手机。

原理:
    旧手机 --WiFi--> 摄像头热点 (192.168.9.x)
       |
       +--USB--> 电脑 (同时连着宿舍/校园 Wi-Fi)
    
    电脑上:
      1) adb forward tcp:18080 tcp:8080      把手机 8080 映射到电脑本地
      2) 本脚本监听 0.0.0.0:8080 -> 127.0.0.1:18080
    宿舍内其他设备访问 http://<电脑IP>:8080 即可看到 A9 控制台(仍带密码)。

用法:
    python tools/usb_gateway.py
    python tools/usb_gateway.py --adb "D:/Android/Sdk/platform-tools/adb.exe"
    python tools/usb_gateway.py --listen 8080 --forward 18080

手机端不需要连任何有外网的 Wi-Fi，只用摄像头热点。
"""
import argparse
import asyncio
import os
import shutil
import socket
import subprocess
import sys


def find_adb(explicit: str | None) -> str | None:
    if explicit and os.path.exists(explicit):
        return explicit
    env = os.environ.get("ADB")
    if env and os.path.exists(env):
        return env
    found = shutil.which("adb")
    if found:
        return found
    for p in (
        r"D:\Android\Sdk\platform-tools\adb.exe",
        r"C:\Android\Sdk\platform-tools\adb.exe",
        r"C:\platform-tools\adb.exe",
        os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"),
    ):
        if os.path.exists(p):
            return p
    return None


def lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except OSError:
        pass
    return ips


async def pipe(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    try:
        while True:
            data = await reader.read(65536)
            if not data:
                break
            writer.write(data)
            await writer.drain()
    except (ConnectionError, asyncio.CancelledError, OSError):
        pass
    finally:
        try:
            writer.close()
        except Exception:
            pass


async def handle(client_reader: asyncio.StreamReader, client_writer: asyncio.StreamWriter) -> None:
    try:
        up_reader, up_writer = await asyncio.open_connection("127.0.0.1", FORWARD_PORT)
    except OSError as e:
        print(f"[!] 连不上 adb 转发端口 127.0.0.1:{FORWARD_PORT}: {e} (手机 USB 掉线或 adb forward 失效)")
        try:
            client_writer.close()
        except Exception:
            pass
        return
    try:
        await asyncio.gather(pipe(client_reader, up_writer), pipe(up_reader, client_writer))
    finally:
        for w in (up_writer, client_writer):
            try:
                w.close()
            except Exception:
                pass


FORWARD_PORT = 18080
LISTEN_PORT = 8080


async def main() -> None:
    global FORWARD_PORT, LISTEN_PORT

    ap = argparse.ArgumentParser(description="A9 USB 网关: 0.0.0.0:<listen> -> adb forward 127.0.0.1:<forward>")
    ap.add_argument("--adb", default=None, help="adb.exe 路径(默认自动查找)")
    ap.add_argument("--forward", type=int, default=18080, help="adb forward 使用的本机端口(默认 18080)")
    ap.add_argument("--listen", type=int, default=8080, help="对外监听的端口(默认 8080)")
    args = ap.parse_args()
    FORWARD_PORT, LISTEN_PORT = args.forward, args.listen

    adb = find_adb(args.adb)
    if adb:
        r = subprocess.run(
            [adb, "forward", f"tcp:{FORWARD_PORT}", "tcp:8080"],
            capture_output=True, text=True,
        )
        print(f"[adb] {adb} forward tcp:{FORWARD_PORT} tcp:8080 -> rc={r.returncode} {r.stdout.strip()} {r.stderr.strip()}")
    else:
        print("[!] 没找到 adb, 请先手动执行: adb forward tcp:%d tcp:8080" % FORWARD_PORT)

    server = await asyncio.start_server(handle, "0.0.0.0", LISTEN_PORT)
    print(f"[ok] USB 网关已启动: 0.0.0.0:{LISTEN_PORT} -> 127.0.0.1:{FORWARD_PORT} (手机 8080)")
    for ip in lan_ips():
        print(f"     宿舍内访问: http://{ip}:{LISTEN_PORT}")
    print("     手机只连摄像头热点, 不连校园网; 保持 USB 连接即可。Ctrl+C 退出。")
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
