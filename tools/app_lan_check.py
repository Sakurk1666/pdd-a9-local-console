#!/usr/bin/env python3
"""Join camera AP as a second client (like the main phone) and check the old-phone console at 192.168.9.100:8080."""
import json
import os
import sys
import time
import urllib.request
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from migrate import CAM_SSID, HOTSPOT_SSID, current_ssid, local_ips, profile_mode, run, set_profile_mode  # noqa: E402

LOG = os.path.join(HERE, "app-lan-log.txt")


def log(s=""):
    line = time.strftime("%H:%M:%S ") + str(s) if s else ""
    print(line, flush=True)
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(line + "\n")


def main():
    open(LOG, "w", encoding="utf-8").close()
    log("=== A9 app LAN check @ " + time.strftime("%Y-%m-%d %H:%M:%S") + " ===")
    orig = current_ssid()
    names = []
    for ln in run(["netsh", "wlan", "show", "profiles"]).splitlines():
        if ":" in ln and ("所有用户配置文件" in ln or "当前用户配置文件" in ln):
            nm = ln.split(":", 1)[1].strip()
            if nm and nm not in names:
                names.append(nm)
    saved = {nm: profile_mode(nm) for nm in names}
    for nm, m in saved.items():
        if m == "auto":
            set_profile_mode(nm, "manual")
    guard = orig if (orig and orig not in (CAM_SSID, HOTSPOT_SSID)) else "KCXY-Student"
    try:
        run(["netsh", "wlan", "disconnect"])
        time.sleep(1)
        run(["netsh", "wlan", "connect", "name=" + CAM_SSID, "ssid=" + CAM_SSID])
        t0 = time.time()
        while time.time() - t0 < 35:
            if current_ssid() == CAM_SSID and any(i.startswith("192.168.9.") for i in local_ips()):
                break
            time.sleep(1)
        log("joined camera AP as second client, PC ip=%s" % local_ips())
        p = run(["ping", "-n", "3", "192.168.9.50"])
        log("ping old phone: " + " | ".join(x.strip() for x in p.splitlines() if "ms" in x or "丢失" in x)[:200])
        st = json.loads(OPENER.open("http://192.168.9.50:8080/api/status", timeout=6).read().decode())
        log("status from phone console: connected=%s fps=%s res=%s audio_live=%s" % (st.get("connected"), st.get("fps"), st.get("res"), st.get("audio_live")))
        page = OPENER.open("http://192.168.9.50:8080/", timeout=6).read()
        log("page bytes=%d" % len(page))
        jpg = OPENER.open("http://192.168.9.50:8080/snapshot.jpg", timeout=6).read()
        log("snapshot bytes=%d jpeg=%s" % (len(jpg), jpg[:2] == b"\xff\xd8"))
        # count MJPEG frames for 12 s
        req = OPENER.open("http://192.168.9.50:8080/stream.mjpeg", timeout=8)
        t1 = time.time()
        n = 0
        total = 0
        buf = b""
        while time.time() - t1 < 12:
            chunk = req.read(8192)
            if not chunk:
                break
            total += len(chunk)
            buf += chunk
            n += buf.count(b"--frame")
            buf = buf[-16:]
        req.close()
        log("mjpeg second-client: frames=%d in %.1fs -> %.1f fps, %d bytes" % (n, time.time() - t1, n / max(0.01, time.time() - t1), total))
        st2 = json.loads(OPENER.open("http://192.168.9.50:8080/api/status", timeout=6).read().decode())
        log("status during/after: connected=%s fps=%s size=%s" % (st2.get("connected"), st2.get("fps"), st2.get("size")))
    except Exception as e:
        log("ERROR: %s: %s" % (type(e).__name__, e))
    finally:
        run(["netsh", "wlan", "disconnect"])
        time.sleep(1)
        run(["netsh", "wlan", "connect", "name=" + guard, "ssid=" + guard])
        t0 = time.time()
        while time.time() - t0 < 30:
            if current_ssid() == guard and any(not i.startswith(("169.254.", "192.168.9.")) for i in local_ips()):
                break
            time.sleep(1)
        for nm, m in saved.items():
            if m and m != profile_mode(nm):
                set_profile_mode(nm, m)
        log("restored ssid=%s ips=%s" % (current_ssid(), local_ips()))
        log("=== END ===")


if __name__ == "__main__":
    main()
