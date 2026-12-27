#!/usr/bin/env python3
"""Fill LineageOS Wi-Fi static IP dialog on the old phone via adb + uiautomator."""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ADB = r"D:\Android\Sdk\platform-tools\adb.exe"
SER = "c56c226"


def sh(cmd, timeout=15):
    p = subprocess.run([ADB, "-s", SER, "shell", cmd], capture_output=True, timeout=timeout)
    return (p.stdout or b"").decode("utf-8", "replace") + (p.stderr or b"").decode("utf-8", "replace")


def dump():
    for _ in range(3):
        out = sh("uiautomator dump /sdcard/ui.xml 2>&1; cat /sdcard/ui.xml", timeout=15)
        i = out.find("<?xml")
        if i >= 0:
            return ET.fromstring(out[i:])
        time.sleep(0.5)
    raise RuntimeError("uiautomator dump failed: " + out[:200])


def find(node, rid=None, text=None):
    for n in node.iter("node"):
        if rid and n.get("resource-id", "").endswith("/" + rid):
            return n
        if text and n.get("text") == text:
            return n
    return None


def tap_bounds(n):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds"))
    x = (int(m.group(1)) + int(m.group(3))) // 2
    y = (int(m.group(2)) + int(m.group(4))) // 2
    sh(f"input tap {x} {y}")
    time.sleep(0.6)


def hide_kb():
    sh("input keyevent 4")
    time.sleep(0.5)


def set_field(rid, value, scroll=False):
    if scroll:
        sh("input swipe 540 1900 540 900 300")
        time.sleep(0.8)
    root = dump()
    n = find(root, rid=rid)
    if n is None:
        print("field not found:", rid)
        return False
    tap_bounds(n)
    sh("input keyevent KEYCODE_MOVE_END")
    sh("input keyevent " + " ".join(["67"] * 24))
    sh("input text " + value)
    time.sleep(0.4)
    hide_kb()
    root = dump()
    n = find(root, rid=rid)
    print(rid, "->", n.get("text") if n is not None else "?")
    return n is not None and n.get("text") == value


def main():
    root = dump()
    if find(root, rid="ipaddress") is None:
        print("not on static IP dialog")
        return
    ok1 = set_field("ipaddress", "192.168.9.50")
    ok2 = set_field("gateway", "192.168.9.252")
    ok3 = set_field("network_prefix_length", "24")
    ok4 = set_field("dns1", "192.168.9.252", scroll=True)
    print("filled:", ok1, ok2, ok3, ok4)
    root = dump()
    btn = find(root, rid="button1")
    if btn is None:
        btn = find(root, text="保存")
    if btn is None:
        print("save button not found")
        return
    tap_bounds(btn)
    time.sleep(3)
    print(sh("cmd wifi status 2>&1 | head -4; ip -o -4 addr show wlan0 2>/dev/null"))


if __name__ == "__main__":
    main()
