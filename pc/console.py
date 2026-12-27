#!/usr/bin/env python3
"""A9 local camera console: live MJPEG + microphone + controls + recording, no cloud.

Usage: python console.py [noswitch] [port=8080]

Serves a mobile-friendly web UI on LAN:
  /                 control panel (responsive, add-to-home-screen ready)
  /stream.mjpeg     live MJPEG stream
  /audio.pcm        live microphone PCM16 8 kHz mono (decoded from G.711 A-law)
  /snapshot.jpg     latest JPEG
  /api/status       JSON status (video + audio stats)
  /api/night?mode=enabled|disabled|automatic
  /api/quality?value=5|10|15|20|25|30   (camera ignores QoS; kept for tests)
  /api/record?action=start|stop
  /api/shot         save snapshot to snapshots\
  /api/snapshots    list saved snapshots
  /api/camtime      read camera clock (cmd 2632)
  /api/time         calibrate camera clock (cmd 2631, tries several shapes)
  /manifest.webmanifest, /icon.svg
  /recordings       list saved clips
  /rec/<name>       download clip (concatenated JPEG / MJPEG)
"""
import atexit
import ipaddress
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
# The Python PPRPC helpers live in the third-party ino-a9-local-bridge project.
# Clone it first:  git clone https://github.com/IvanFogel/ino-a9-local-bridge vendor/ino-a9-local-bridge
for _p in (
    os.environ.get("INO_A9_BRIDGE_SRC", ""),
    os.path.join(HERE, "vendor", "ino-a9-local-bridge", "ino_a9_bridge", "src"),
    os.path.join(HERE, "..", "vendor", "ino-a9-local-bridge", "ino_a9_bridge", "src"),
    os.path.join(HERE, "..", "research", "ino-a9-local-bridge", "ino_a9_bridge", "src"),
):
    if _p and os.path.isdir(_p):
        sys.path.insert(0, _p)
        break

from wificam_bridge.camera import (  # noqa: E402
    CameraClient,
    CameraCredentials,
    pack_rpc,
    decrypt_rpc_payload,
    encode_protobuf_varint,
)
from wificam_bridge.pprpc import RPCPacket, iter_tcp_packets  # noqa: E402

CAM_SSID = "LLM_Y0A9_1DE655"
CAM_IP = "192.168.9.252"
CAM_PORT = 20190
PREKEY = b"A2r0i1m1a2M0a1x6toriQue"
LOG = os.path.join(HERE, "console-log.txt")
REC_DIR = os.path.join(HERE, "recordings")
SNAP_DIR = os.path.join(HERE, "snapshots")
HOTSPOT_SSID = "Xiaomi MI 8 SE_8643"
LAN_MODE = "lan" in sys.argv
LAN_CAM_FILE = os.path.join(HERE, "lan-camera.txt")
NOSWITCH = "noswitch" in sys.argv
PORT = 8080
for _a in sys.argv[1:]:
    if _a.startswith("port="):
        PORT = int(_a.split("=", 1)[1])

NIGHT_CMD_SET = 2635
NIGHT_CMD_GET = 2636
QOS_CMD = 2612

_state = {
    "jpeg": None, "seq": 0, "fps": 0.0, "kbps": 0.0, "size": 0, "res": "",
    "connected": False, "night": None, "qos": 30,
    "recording": False, "rec_name": None, "frames_total": 0,
}
_cond = threading.Condition()
_client = None
_client_lock = threading.Lock()
_rec_file = None
_restore_needed = {"on": False, "orig": None, "mode": None}
_frame_times = []
_byte_times = []

# ---- microphone (G.711 A-law 8 kHz, cmd 2614), decoded to PCM16 for the browser
_audio = {"on": False, "chunks": 0, "bytes": 0, "last_ts": 0.0, "kbps": 0.0,
          "buf": bytearray(), "base": 0, "times": []}
_audio_cond = threading.Condition()
AUDIO_RING_BYTES = 48000  # keep 3 s of PCM16
TIME_GET = 2632
TIME_SET = 2631


def _build_alaw_table():
    out = []
    for i in range(256):
        a = i ^ 0x55
        t = (a & 0x0F) << 4
        seg = (a & 0x70) >> 4
        if seg == 0:
            t += 8
        elif seg == 1:
            t += 0x108
        else:
            t = (t + 0x108) << (seg - 1)
        out.append(t if (a & 0x80) else -t)
    return out


ALAW_PCM = [struct.pack("<h", v) for v in _build_alaw_table()]


def push_audio(alaw):
    pcm = b"".join(ALAW_PCM[b] for b in alaw)
    now = time.time()
    with _audio_cond:
        buf = _audio["buf"]
        buf.extend(pcm)
        if len(buf) > AUDIO_RING_BYTES:
            drop = len(buf) - AUDIO_RING_BYTES
            del buf[:drop]
            _audio["base"] += drop
        _audio["chunks"] += 1
        _audio["bytes"] += len(pcm)
        _audio["last_ts"] = now
        _audio["times"].append((now, len(pcm)))
        cut = now - 2.0
        while _audio["times"] and _audio["times"][0][0] < cut:
            _audio["times"].pop(0)
        if len(_audio["times"]) >= 2:
            span = now - _audio["times"][0][0]
            total = sum(n for _, n in _audio["times"])
            _audio["kbps"] = round(total * 8 / 1000 / max(span, 0.5), 0)
        _audio_cond.notify_all()


def audio_stats():
    now = time.time()
    with _audio_cond:
        last = _audio["last_ts"]
        return {
            "audio_on": bool(_audio["on"]),
            "audio_live": bool(last and now - last < 3.0),
            "audio_chunks": _audio["chunks"],
            "audio_kbps": _audio["kbps"],
        }


def log(s):
    line = time.strftime("%H:%M:%S ") + str(s)
    print(line, flush=True)
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def run(cmd, timeout=20):
    try:
        p = subprocess.run(cmd, capture_output=True, timeout=timeout)
        return (p.stdout or b"").decode("gbk", "replace") + (p.stderr or b"").decode("gbk", "replace")
    except Exception as e:
        return f"[run error] {e}"


def local_ips():
    out = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
        s.close()
        if ip:
            out.append(ip)
    except Exception:
        pass
    return out


def current_ssid():
    out = run(["netsh", "wlan", "show", "interfaces"])
    for line in out.splitlines():
        if "SSID" in line and ":" in line and "BSSID" not in line:
            return line.split(":", 1)[1].strip()
    return None


def connect_wifi(ssid):
    out = run(["netsh", "wlan", "connect", "name=" + ssid, "ssid=" + ssid])
    log(f"netsh connect {ssid}: {' '.join(out.split())}")


def restore_network():
    if _restore_needed["on"] and _restore_needed["orig"]:
        log("restoring Wi-Fi to " + _restore_needed["orig"])
        connect_wifi(_restore_needed["orig"])
        t0 = time.time()
        while time.time() - t0 < 25:
            ips = local_ips()
            if current_ssid() == _restore_needed["orig"] and ips and not any(ip.startswith("192.168.9.") for ip in ips):
                break
            time.sleep(1)
        if _restore_needed.get("mode"):
            set_profile_mode(_restore_needed["orig"], _restore_needed["mode"])
            _restore_needed["mode"] = None
        _restore_needed["on"] = False


def profile_mode(ssid):
    out = run(["netsh", "wlan", "show", "profile", "name=" + ssid])
    for line in out.splitlines():
        if "连接模式" in line or "Connection mode" in line:
            low = line.lower()
            return "auto" if ("自动" in line or "automatic" in low) else "manual"
    return None


def set_profile_mode(ssid, mode):
    out = run(["netsh", "wlan", "set", "profileparameter", "name=" + ssid, "connectionmode=" + mode])
    log(f"profile {ssid} connectionmode={mode}: {' '.join(out.split())[:80]}")


def join_camera():
    for attempt in range(1, 4):
        if attempt > 1:
            log(f"join attempt {attempt}: disconnecting first")
            run(["netsh", "wlan", "disconnect"])
            time.sleep(2)
        connect_wifi(CAM_SSID)
        t0 = time.time()
        while time.time() - t0 < 40:
            if any(ip.startswith("192.168.9.") for ip in local_ips()):
                log(f"joined camera hotspot on attempt {attempt} after {time.time()-t0:.0f}s")
                return True
            time.sleep(1)
        log(f"join attempt {attempt} failed: ssid={current_ssid()} ips={local_ips()}")
    return False


def read_varint(data, i):
    v = 0
    sh = 0
    while True:
        b = data[i]
        i += 1
        v |= (b & 0x7F) << sh
        if b < 0x80:
            return v, i
        sh += 7
        if sh > 70:
            raise ValueError("varint too long")


def pb_fields(data):
    out = []
    i = 0
    while i < len(data):
        tag, i = read_varint(data, i)
        f, wt = tag >> 3, tag & 7
        if wt == 0:
            v, i = read_varint(data, i)
            out.append((f, v))
        elif wt == 2:
            ln, i = read_varint(data, i)
            out.append((f, data[i:i + ln]))
            i += ln
        else:
            break
    return out


def jpeg_dims(data):
    try:
        i = 2
        while i < len(data):
            if data[i] != 0xFF:
                i += 1
                continue
            m = data[i + 1]
            if m in (0xC0, 0xC1, 0xC2):
                h, w = struct.unpack(">HH", data[i + 5:i + 9])
                return w, h
            if m in (0xD8, 0xD9):
                i += 2
                continue
            ln = struct.unpack(">H", data[i + 2:i + 4])[0]
            i += 2 + ln
    except Exception:
        pass
    return 0, 0


def discovery():
    """UDP discovery with retries (camera's localsrv can answer late right after joining)."""
    pkt = pack_rpc(sequence=1, command_id=2600, plaintext=b"", prefix=PREKEY)
    last = None
    for attempt in range(1, 5):
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.settimeout(3.0)
        try:
            u.sendto(b"Qp" + pkt, (CAM_IP, CAM_PORT))
            data, addr = u.recvfrom(65536)
        except Exception as e:
            last = e
            log(f"discovery attempt {attempt} failed: {type(e).__name__}: {e}")
            time.sleep(0.8)
            continue
        finally:
            u.close()
        raw = data[2:] if data[:2] == b"Qp" else data
        pkts, _ = iter_tcp_packets(raw)
        for p in pkts:
            if isinstance(p, RPCPacket) and p.command_id == 2600 and p.rpc_type == 1:
                did = lsign = None
                for f, v in pb_fields(decrypt_rpc_payload(p, PREKEY)):
                    if isinstance(v, bytes):
                        if f == 1:
                            did = v.decode()
                        elif f == 8:
                            lsign = v.decode()
                if did and lsign:
                    return did, lsign
        last = RuntimeError("no usable discovery response")
        log(f"discovery attempt {attempt}: unusable reply, retrying")
        time.sleep(0.8)
    raise last or RuntimeError("no usable discovery response")


def publish(jpeg):
    global _rec_file
    w, h = jpeg_dims(jpeg)
    now = time.time()
    with _cond:
        if not _rec_file is None and _state["recording"]:
            try:
                _rec_file.write(jpeg)
                _rec_file.flush()
            except Exception as e:
                log(f"record write error: {e}")
                _state["recording"] = False
                _state["rec_name"] = None
        _state["jpeg"] = jpeg
        _state["seq"] += 1
        _state["frames_total"] += 1
        _state["size"] = len(jpeg)
        if w:
            _state["res"] = f"{w}x{h}"
        _frame_times.append(now)
        _byte_times.append((now, len(jpeg)))
        cut = now - 2.0
        while _frame_times and _frame_times[0] < cut:
            _frame_times.pop(0)
        while _byte_times and _byte_times[0][0] < cut:
            _byte_times.pop(0)
        if len(_frame_times) >= 2:
            span = _frame_times[-1] - _frame_times[0]
            _state["fps"] = round((len(_frame_times) - 1) / span, 1) if span > 0 else 0
            total = sum(n for _, n in _byte_times)
            _state["kbps"] = round(total * 8 / 1000 / max(span, 0.5), 0)
        _cond.notify_all()


def scan_cam_port(ip_own, timeout=0.35):
    """Return hosts in the local /24 with TCP 20190 open (camera on a normal LAN)."""
    net = ipaddress.ip_interface(ip_own + "/24").network
    own = str(ipaddress.ip_address(ip_own))
    cand = [str(h) for h in net.hosts() if str(h) != own]

    def probe(host):
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(timeout)
        try:
            s.connect((host, CAM_PORT))
            return host
        except Exception:
            return None
        finally:
            s.close()

    out = []
    with ThreadPoolExecutor(max_workers=96) as ex:
        for r in ex.map(probe, cand):
            if r:
                out.append(r)
    return out


def find_camera_on_lan(ip_own, seconds=75):
    """Use the hint in lan-camera.txt if still valid, else scan the /24 for port 20190."""
    hint = None
    try:
        with open(LAN_CAM_FILE, encoding="utf-8") as f:
            hint = f.read().strip().split("\n")[0].strip() or None
    except Exception:
        pass
    if hint:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(1.0)
        try:
            s.connect((hint, CAM_PORT))
            s.close()
            return hint
        except Exception:
            s.close()
    t0 = time.time()
    while time.time() - t0 < seconds:
        hosts = scan_cam_port(ip_own)
        if hosts:
            return hosts[0]
        time.sleep(4)
    return None


def join_lan_hotspot(timeout=45):
    """Join the old-phone hotspot; returns the PC LAN IP or None."""
    for attempt in range(1, 4):
        if attempt > 1:
            run(["netsh", "wlan", "disconnect"])
            time.sleep(2)
        connect_wifi(HOTSPOT_SSID)
        t0 = time.time()
        while time.time() - t0 < timeout:
            ss = current_ssid()
            ips = [i for i in local_ips() if not i.startswith(("192.168.9.", "169.254."))]
            if ss == HOTSPOT_SSID and ips:
                log(f"joined hotspot {HOTSPOT_SSID} on attempt {attempt} ip={ips[0]}")
                return ips[0]
            time.sleep(1)
        log(f"join hotspot attempt {attempt} failed: ssid={current_ssid()} ips={local_ips()}")
    return None


def camera_worker():
    global _client
    while True:
        client = None
        try:
            did, lsign = discovery()
            creds = CameraCredentials(bootstrap_prefix=PREKEY, user=did, lan_password=lsign)
            client = CameraClient(CAM_IP, creds, port=CAM_PORT,
                                  connect_timeout=6.0, frame_timeout=10.0)
            client.connect()
            with _client_lock:
                _client = client
            _state["connected"] = True
            log(f"camera session open (user={did}, lsign={lsign[:4]}...)")
            try:
                client.start_audio()
                with _audio_cond:
                    _audio["on"] = True
                log("audio stream started (AudioPlay 2614)")
            except Exception as e:
                log(f"audio start failed: {type(e).__name__}: {e}")
            for frame in client.frames(audio_callback=push_audio):
                publish(frame)
        except Exception as e:
            log(f"camera session error: {type(e).__name__}: {e}")
        finally:
            _state["connected"] = False
            with _audio_cond:
                _audio["on"] = False
                _audio_cond.notify_all()
            with _client_lock:
                _client = None
            if client is not None:
                try:
                    client.close()
                except Exception:
                    pass
        time.sleep(2)


def send_control(cmd, payload=b"", timeout=6.0):
    with _client_lock:
        c = _client
    if c is None:
        raise RuntimeError("camera not connected")
    return c.send_control(cmd, payload, timeout=timeout)


def get_night():
    try:
        r = send_control(NIGHT_CMD_GET)
        pt = decrypt_rpc_payload(r, PREKEY)
        for f, v in pb_fields(pt):
            if f == 1 and isinstance(v, int):
                return {1: "enabled", 2: "disabled", 3: "automatic"}.get(v, str(v))
    except Exception as e:
        log(f"get night failed: {e}")
    return None


def list_snapshots(limit=24):
    out = []
    if os.path.isdir(SNAP_DIR):
        for n in sorted(os.listdir(SNAP_DIR), reverse=True):
            p = os.path.join(SNAP_DIR, n)
            if os.path.isfile(p) and n.lower().endswith(".jpg"):
                out.append({"name": n, "size": os.path.getsize(p)})
                if len(out) >= limit:
                    break
    return out


def cam_time_epoch():
    """Read the camera's own clock (cmd 2632 TimeGet -> field 3 epoch seconds)."""
    r = send_control(TIME_GET)
    pt = decrypt_rpc_payload(r, PREKEY)
    for f, v in pb_fields(pt):
        if f == 3 and isinstance(v, int):
            return v
    return None


def calibrate_camera_clock():
    """Try a few protobuf shapes for cmd 2631 TimeSet until TimeGet agrees."""
    now = int(time.time())
    before = cam_time_epoch()
    attempts = []
    plans = (
        (3, now, "f3=seconds"),
        (3, now * 1000, "f3=ms"),
        (2, now, "f2=seconds"),
        (1, now, "f1=seconds"),
    )
    for field, val, label in plans:
        try:
            send_control(TIME_SET, encode_protobuf_varint(field, val))
        except Exception as e:
            attempts.append(f"{label}: send failed {type(e).__name__}: {e}")
            continue
        time.sleep(0.3)
        try:
            after = cam_time_epoch()
        except Exception as e:
            attempts.append(f"{label}: readback failed {type(e).__name__}: {e}")
            continue
        attempts.append(f"{label}: camera now {after}")
        if after is None:
            continue
        if abs(after - now) <= 5:
            return {"ok": True, "method": label, "before": before, "after": after,
                    "after_ts": after, "attempts": attempts}
        if abs(after - now * 1000) <= 5000:
            return {"ok": True, "method": label, "before": before, "after": after,
                    "after_ts": after / 1000.0, "attempts": attempts}
    return {"ok": False, "before": before, "attempts": attempts}


def start_record():
    global _rec_file
    os.makedirs(REC_DIR, exist_ok=True)
    name = time.strftime("rec-%Y%m%d-%H%M%S") + ".mjpg"
    path = os.path.join(REC_DIR, name)
    with _cond:
        if _state["recording"]:
            return name
        _rec_file = open(path, "wb")
        _state["recording"] = True
        _state["rec_name"] = name
    log("recording start: " + path)
    return name


def stop_record():
    global _rec_file
    with _cond:
        if _rec_file is not None:
            try:
                _rec_file.close()
            except Exception:
                pass
            _rec_file = None
        was = _state["recording"]
        _state["recording"] = False
        name = _state["rec_name"]
        _state["rec_name"] = None
    if was:
        log("recording stop: " + str(name))


def list_recordings():
    out = []
    if os.path.isdir(REC_DIR):
        for n in sorted(os.listdir(REC_DIR), reverse=True):
            p = os.path.join(REC_DIR, n)
            if os.path.isfile(p):
                out.append({"name": n, "size": os.path.getsize(p)})
    return out


PAGE = r"""<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0b0d10">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="mobile-web-app-capable" content="yes">
<link rel="manifest" href="/manifest.webmanifest">
<link rel="icon" href="/icon.svg" type="image/svg+xml">
<title>A9 本地摄像头</title>
<style>
:root{--bg:#0b0d10;--card:#14181e;--line:#222a33;--fg:#e9edf2;--mut:#8b97a6;--acc:#2f6fed;--rec:#e5484d;--ok:#35d07f;--sb:env(safe-area-inset-bottom,0px);--st:env(safe-area-inset-top,0px)}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html,body{margin:0;background:var(--bg);color:var(--fg);font-family:-apple-system,system-ui,"Segoe UI","Microsoft YaHei",sans-serif}
body{padding-bottom:calc(86px + var(--sb));font-size:14px;line-height:1.45}
header{position:sticky;top:0;z-index:10;display:flex;align-items:center;gap:9px;padding:calc(10px + var(--st)) 14px 10px;background:rgba(11,13,16,.9);backdrop-filter:blur(12px);-webkit-backdrop-filter:blur(12px);border-bottom:1px solid var(--line)}
.dot{width:9px;height:9px;border-radius:50%;background:#666;flex:none}
.dot.on{background:var(--ok);box-shadow:0 0 8px var(--ok)}
.dot.off{background:var(--rec)}
h1{font-size:15px;margin:0;font-weight:650;letter-spacing:.3px;white-space:nowrap}
#stats{margin-left:auto;font-size:11.5px;color:var(--mut);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;min-width:0}
main{max-width:780px;margin:0 auto;padding:10px 10px 0}
.player{position:relative;background:#000;border-radius:14px;overflow:hidden;border:1px solid var(--line);aspect-ratio:4/3;width:100%}
.player img{display:block;width:100%;height:100%;object-fit:contain;background:#000}
.tag{position:absolute;top:10px;left:10px;display:flex;align-items:center;gap:6px;font-size:11px;padding:4px 9px;border-radius:999px;background:rgba(0,0,0,.55);color:#fff;backdrop-filter:blur(4px)}
.tag i{width:6px;height:6px;border-radius:50%;background:var(--rec);display:inline-block;animation:pulse 1.6s infinite}
.tag.offline i{background:#8b97a6;animation:none}
@keyframes pulse{50%{opacity:.25}}
#rate{left:auto;right:10px}
#btnFull{position:absolute;right:10px;bottom:10px;display:flex;align-items:center;gap:5px;background:rgba(0,0,0,.55);border:0;color:#fff;border-radius:10px;padding:8px 11px;font-size:12px;backdrop-filter:blur(4px)}
#btnFull svg{width:15px;height:15px}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:12px;margin-top:10px}
.card h2{font-size:12.5px;font-weight:600;margin:0 0 9px;color:var(--mut);display:flex;align-items:center;gap:6px}
.card h2 span{margin-left:auto;font-weight:400;color:#64707e;font-size:11.5px}
.grid2{display:grid;grid-template-columns:1fr 1fr;gap:12px}
label{display:block;font-size:11.5px;color:var(--mut);margin-bottom:5px}
select{width:100%;font-size:14px;padding:10px 10px;border-radius:10px;border:1px solid #2b3541;background:#1b222b;color:var(--fg);appearance:none;-webkit-appearance:none}
.inlinerow{display:flex;align-items:center;gap:8px;min-height:42px}
#camTime{font-size:13px;font-variant-numeric:tabular-nums;color:#cfd8e3;flex:1;min-width:0;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
button{font-family:inherit;color:var(--fg);border:1px solid #2b3541;background:#1b222b;border-radius:10px;font-size:13px;padding:9px 12px;cursor:pointer}
button:active{transform:scale(.97)}
button:disabled{opacity:.5}
button.mini{padding:7px 10px;font-size:12.5px;border-radius:9px;flex:none}
.hint{font-size:11.5px;color:#66717f;margin-top:10px;line-height:1.55}
.shots{display:flex;gap:8px;overflow-x:auto;padding-bottom:2px;scrollbar-width:none}
.shots::-webkit-scrollbar{display:none}
.thumb{flex:none;width:96px;height:72px;border-radius:9px;overflow:hidden;border:1px solid #2a333f;background:#000;cursor:pointer}
.thumb img{width:100%;height:100%;object-fit:cover;display:block}
.empty{font-size:12.5px;color:#5f6b78}
.file{display:flex;align-items:center;gap:10px;padding:8px 0;border-top:1px solid #1e252e;font-size:12.5px}
.file:first-of-type{border-top:0}
.fname{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:#cfd8e3}
.fsize{color:#64707e;flex:none}
.dl{flex:none;text-decoration:none;color:#9cc2ff;border:1px solid #2b3a55;background:#1a2434;padding:6px 10px;border-radius:8px;font-size:12.5px}
.dock{position:fixed;left:0;right:0;bottom:0;z-index:30;display:flex;gap:8px;padding:9px 12px calc(9px + var(--sb));background:rgba(11,13,16,.94);backdrop-filter:blur(12px);-webkit-backdrop-filter:blur(12px);border-top:1px solid var(--line)}
.dock button{flex:1;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;padding:8px 4px 7px;border-radius:12px;border:1px solid transparent;background:#171d25;font-size:11.5px;color:#c7d1dc;min-height:56px}
.dock button svg{width:22px;height:22px;fill:none;stroke:currentColor;stroke-width:1.9;stroke-linecap:round;stroke-linejoin:round}
.dock button.on{background:var(--acc);border-color:#5b8ff9;color:#fff}
.dock button.rec.on{background:var(--rec);border-color:#ff7b7f;color:#fff}
.dock button.rec.on svg circle{fill:#fff}
.overlay{position:fixed;inset:0;z-index:60;background:rgba(0,0,0,.94);display:none;align-items:center;justify-content:center;padding:14px}
.overlay.show{display:flex}
.overlay img{max-width:100%;max-height:100%;border-radius:10px;display:block}
#toast{position:fixed;left:50%;bottom:calc(94px + var(--sb));transform:translate(-50%,8px);z-index:70;max-width:88vw;text-align:center;padding:9px 14px;border-radius:10px;background:#222c37;border:1px solid #354456;color:#fff;font-size:13px;opacity:0;transition:opacity .18s,transform .18s;pointer-events:none}
#toast.show{opacity:1;transform:translate(-50%,0)}
@media (max-width:420px){.grid2{grid-template-columns:1fr}.player{border-radius:12px}}
</style></head><body>
<header>
  <span id="dot" class="dot"></span>
  <h1>A9 本地摄像头</h1>
  <span id="stats">连接中…</span>
</header>
<main>
  <div class="player" id="player">
    <img id="live" src="/stream.mjpeg" alt="实时画面">
    <div class="tag" id="liveTag"><i></i><span>实时</span></div>
    <div class="tag" id="rate">--</div>
    <button id="btnFull" aria-label="全屏">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5"/></svg>全屏
    </button>
  </div>

  <section class="card">
    <div class="grid2">
      <div>
        <label for="selNight">夜视模式</label>
        <select id="selNight">
          <option value="automatic">自动</option>
          <option value="enabled">开启（红外）</option>
          <option value="disabled">关闭</option>
        </select>
      </div>
      <div>
        <label>摄像头时钟</label>
        <div class="inlinerow">
          <span id="camTime">—</span>
          <button class="mini" id="btnSync">校准</button>
        </div>
      </div>
    </div>
    <div class="hint">画面固定 640×480 · 约 10fps（实测 QoS 5–30 无任何差别，所以不再提供画质档位）。摄像头自身不带时钟电池，断电或连不上网时时间会停在 2018 年，点“校准”可把时间写进去。</div>
  </section>

  <section class="card">
    <h2>最近快照 <span id="shotCount"></span></h2>
    <div class="shots" id="shots"><span class="empty">还没有快照</span></div>
  </section>

  <section class="card">
    <h2>已保存录像 <span>MJPG，电脑用 VLC / PotPlayer 播放</span></h2>
    <div id="recs"><span class="empty">暂无</span></div>
  </section>
</main>

<nav class="dock">
  <button id="btnShot" aria-label="拍照">
    <svg viewBox="0 0 24 24"><path d="M4 8.5h3l1.4-2h7.2L17 8.5h3v10.5H4z"/><circle cx="12" cy="13.5" r="3.2"/></svg>
    拍照
  </button>
  <button id="btnRec" class="rec" aria-label="录像">
    <svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="6"/></svg>
    <span id="recLabel">录像</span>
  </button>
  <button id="btnSound" aria-label="听声音">
    <svg viewBox="0 0 24 24"><path d="M4.5 10v4h3l4 3V7l-4 3h-3z"/><path d="M15 9.2a4 4 0 0 1 0 5.6"/><path d="M17.6 6.6a7.6 7.6 0 0 1 0 10.8"/></svg>
    <span id="soundLabel">听声音</span>
  </button>
</nav>

<div class="overlay" id="overlay"><img id="overlayImg" alt="快照"></div>
<div id="toast"></div>

<script>
const $=id=>document.getElementById(id);
let toastTimer=null;
function toast(t){
  const el=$('toast');el.textContent=t;el.classList.add('show');
  clearTimeout(toastTimer);toastTimer=setTimeout(()=>el.classList.remove('show'),2400);
}
async function api(path,opt){
  const r=await fetch(path,Object.assign({cache:'no-store'},opt||{}));
  let j=null;try{j=await r.json();}catch(e){}
  if(!j) throw new Error('HTTP '+r.status);
  return j;
}
function fmtSize(n){return n>=1048576?(n/1048576).toFixed(1)+' MB':Math.max(1,Math.round(n/1024))+' KB';}
function fmtClock(ts){
  const d=new Date(ts*1000);
  const p=x=>String(x).padStart(2,'0');
  return d.getFullYear()+'-'+p(d.getMonth()+1)+'-'+p(d.getDate())+' '+p(d.getHours())+':'+p(d.getMinutes())+':'+p(d.getSeconds());
}
function showPreview(src){$('overlayImg').src=src;$('overlay').classList.add('show');}
$('overlay').onclick=()=>{$('overlay').classList.remove('show');$('overlayImg').src='';};
$('btnFull').onclick=()=>{
  const el=$('player');
  if(document.fullscreenElement){document.exitFullscreen&&document.exitFullscreen();return;}
  if(el.requestFullscreen){el.requestFullscreen().catch(()=>toast('此浏览器不允许全屏'));}
  else if($('live').webkitEnterFullscreen){$('live').webkitEnterFullscreen();}
  else toast('此浏览器不支持全屏');
};

/* ---------- status polling ---------- */
let lastReload=0;
async function refresh(){
  try{
    const s=await api('/api/status');
    $('dot').className='dot '+(s.connected?'on':'off');
    let t=(s.connected?'在线 ':'离线 ');
    if(s.connected) t+=(s.res||'--')+' · '+(s.fps||0)+'fps · '+fmtSize(s.size||0);
    if(s.audio_live) t+=' · 有声';
    $('stats').textContent=t;
    $('rate').textContent=(s.res||'--')+' · '+(s.fps||0)+'fps';
    $('liveTag').className='tag'+(s.connected?'':' offline');
    $('selNight').value=s.night||'automatic';
    $('btnRec').classList.toggle('on',!!s.recording);
    $('recLabel').textContent=s.recording?'停止录像':'录像';
    if(!s.connected&&Date.now()-lastReload>5000){lastReload=Date.now();$('live').src='/stream.mjpeg?t='+Date.now();}
  }catch(e){
    $('dot').className='dot off';$('stats').textContent='服务未响应';
  }
}
async function loadShots(){
  try{
    const r=await api('/api/snapshots');
    const el=$('shots');
    if(!r.items.length){el.innerHTML='<span class="empty">还没有快照</span>';$('shotCount').textContent='';return;}
    el.innerHTML=r.items.map(x=>'<div class="thumb" data-full="/snapshots/'+encodeURIComponent(x.name)+'"><img loading="lazy" src="/snapshots/'+encodeURIComponent(x.name)+'" alt=""></div>').join('');
    $('shotCount').textContent='共 '+r.items.length+' 张';
  }catch(e){}
}
$('shots').onclick=e=>{const a=e.target.closest('.thumb');if(a)showPreview(a.dataset.full);};
async function loadRecs(){
  try{
    const r=await api('/api/recordings');
    const el=$('recs');
    if(!r.items.length){el.innerHTML='<span class="empty">暂无</span>';return;}
    el.innerHTML=r.items.map(x=>'<div class="file"><span class="fname">'+x.name+'</span><span class="fsize">'+fmtSize(x.size)+'</span><a class="dl" href="/rec/'+encodeURIComponent(x.name)+'" download>下载</a></div>').join('');
  }catch(e){}
}
async function loadCamTime(){
  try{
    const r=await api('/api/camtime');
    $('camTime').textContent=r.ok?fmtClock(r.epoch):'读取失败';
  }catch(e){$('camTime').textContent='—';}
}

/* ---------- actions ---------- */
$('btnShot').onclick=async()=>{
  const b=$('btnShot');b.disabled=true;
  try{
    const r=await api('/api/shot',{method:'POST'});
    if(r.ok){toast('已保存快照');loadShots();showPreview('/snapshots/'+r.name);}
    else toast(r.error||'拍照失败');
  }catch(e){toast('拍照失败：'+e.message);}
  b.disabled=false;
};
$('btnRec').onclick=async()=>{
  const b=$('btnRec');b.disabled=true;
  try{
    const s=await api('/api/status');
    const a=s.recording?'stop':'start';
    const r=await api('/api/record?action='+a,{method:'POST'});
    if(r.ok) toast(a==='start'?('开始录像：'+r.name):('已停止录像：'+(r.name||'')));
    else toast(r.error||'操作失败');
  }catch(e){toast('操作失败：'+e.message);}
  b.disabled=false;refresh();loadRecs();
};
$('selNight').onchange=async e=>{
  const v=e.target.value;const sel=e.target;sel.disabled=true;
  try{
    const r=await api('/api/night?mode='+v,{method:'POST'});
    toast(r.ok?'夜视已设为 '+sel.options[sel.selectedIndex].text:'设置失败：'+(r.error||''));
  }catch(e){toast('设置失败');}
  sel.disabled=false;setTimeout(refresh,400);
};
$('btnSync').onclick=async()=>{
  const b=$('btnSync');b.disabled=true;b.textContent='…';
  try{
    const r=await api('/api/time',{method:'POST'});
    if(r.ok){toast('摄像头时间已校准：'+fmtClock(r.after_ts||r.after));}
    else toast('对时未生效（'+(r.attempts&&r.attempts[0]||'超时')+'）');
  }catch(e){toast('对时失败：'+e.message);}
  b.disabled=false;b.textContent='校准';loadCamTime();
};

/* ---------- live microphone ---------- */
const au={ctx:null,ctrl:null,on:false,busy:false,next:0};
function setSoundUI(){
  $('btnSound').classList.toggle('on',au.on);
  $('soundLabel').textContent=au.on?'关闭声音':'听声音';
}
async function audioStart(){
  if(au.busy||au.on)return;
  au.busy=true;
  try{
    const AC=window.AudioContext||window.webkitAudioContext;
    if(!AC) throw new Error('此浏览器不支持 Web Audio');
    const ctx=new AC();
    if(ctx.state==='suspended') await ctx.resume();
    const ctrl=new AbortController();
    const res=await fetch('/audio.pcm?ts='+Date.now(),{signal:ctrl.signal,cache:'no-store'});
    if(!res.ok||!res.body) throw new Error('HTTP '+res.status);
    au.ctx=ctx;au.ctrl=ctrl;au.on=true;au.next=0;
    setSoundUI();toast('声音已开启（首次会有约 0.2 秒缓冲）');
    pumpAudio(res.body.getReader(),ctx);
  }catch(e){
    if(e.name!=='AbortError') toast('开启声音失败：'+e.message);
    audioStop();
  }finally{au.busy=false;}
}
async function pumpAudio(reader,ctx){
  let pending=new Uint8Array(0);
  try{
    for(;;){
      const {done,value}=await reader.read();
      if(done||!au.on) break;
      let merged;
      if(pending.length){
        merged=new Uint8Array(pending.length+value.length);
        merged.set(pending);merged.set(value,pending.length);
      }else merged=value;
      const n=merged.length&~1;
      pending=merged.slice(n);
      if(n<2) continue;
      const num=n>>1;
      const buf=ctx.createBuffer(1,num,8000);
      const ch=buf.getChannelData(0);
      for(let i=0;i<num;i++){
        let v=merged[2*i]|(merged[2*i+1]<<8);
        if(v&0x8000) v-=0x10000;
        ch[i]=v/32768;
      }
      const src=ctx.createBufferSource();
      src.buffer=buf;src.connect(ctx.destination);
      const now=ctx.currentTime;
      if(!au.next||au.next<now+0.05) au.next=now+0.18;
      src.start(au.next);
      au.next+=buf.duration;
    }
  }catch(e){ if(e.name!=='AbortError') console.warn('audio stream',e); }
  if(au.on){ audioStop(); toast('声音流已断开'); }
}
function audioStop(){
  au.on=false;
  try{au.ctrl&&au.ctrl.abort();}catch(e){}
  try{au.ctx&&au.ctx.close();}catch(e){}
  au.ctrl=null;au.ctx=null;setSoundUI();
}
$('btnSound').onclick=()=>{ if(au.on||au.busy){ if(au.busy)return; audioStop(); toast('已关闭声音'); } else audioStart(); };
document.addEventListener('visibilitychange',()=>{ if(document.hidden&&au.on){audioStop();} });

/* ---------- boot ---------- */
refresh();loadShots();loadRecs();loadCamTime();
setInterval(refresh,2000);
setInterval(()=>{ if(!document.hidden) loadShots(); },15000);
setInterval(()=>{ if(!document.hidden) loadRecs(); },8000);
</script>
</body></html>"""


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_bytes(self, data, ctype, code=200, extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        if extra:
            for k, v in extra.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        u = urlparse(self.path)
        path, qs = u.path, parse_qs(u.query)
        if path == "/":
            self._send_bytes(PAGE.encode("utf-8"), "text/html; charset=utf-8")
        elif path == "/snapshot.jpg":
            with _cond:
                jpeg = _state["jpeg"]
            if not jpeg:
                self._json({"ok": False, "error": "no frame yet"}, 503)
            else:
                self._send_bytes(jpeg, "image/jpeg")
        elif path.startswith("/snapshots/"):
            name = os.path.basename(path)
            fp = os.path.join(SNAP_DIR, name)
            if os.path.isfile(fp):
                self._send_bytes(open(fp, "rb").read(), "image/jpeg")
            else:
                self._json({"ok": False, "error": "not found"}, 404)
        elif path == "/stream.mjpeg":
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            last = -1
            try:
                while True:
                    with _cond:
                        _cond.wait_for(lambda: _state["seq"] != last, timeout=15)
                        if _state["seq"] == last:
                            continue
                        last = _state["seq"]
                        jpeg = _state["jpeg"]
                    if not jpeg:
                        continue
                    self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                                     + str(len(jpeg)).encode() + b"\r\n\r\n" + jpeg + b"\r\n")
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                return
        elif path == "/audio.pcm":
            self.send_response(200)
            self.send_header("Content-Type", "audio/L16;rate=8000;channels=1")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            pos = None
            try:
                while True:
                    with _audio_cond:
                        end = _audio["base"] + len(_audio["buf"])
                        if pos is None or pos < _audio["base"] or pos > end:
                            pos = max(_audio["base"], end - 1600)
                        if pos < end:
                            chunk = bytes(_audio["buf"][pos - _audio["base"]:])
                            pos = end
                        else:
                            chunk = b""
                            _audio_cond.wait(timeout=5.0)
                    if chunk:
                        self.wfile.write(chunk)
                        self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                return
        elif path == "/api/status":
            with _cond:
                st = dict(_state)
                st.pop("jpeg", None)
            st.update(audio_stats())
            st["recordings_dir"] = REC_DIR
            self._json(st)
        elif path == "/api/snapshots":
            self._json({"ok": True, "items": list_snapshots()})
        elif path == "/api/camtime":
            try:
                ts = cam_time_epoch()
                self._json({"ok": ts is not None, "epoch": ts,
                            "text": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts)) if ts else None})
            except Exception as e:
                self._json({"ok": False, "error": f"{type(e).__name__}: {e}"})
        elif path == "/manifest.webmanifest":
            m = {"name": "A9 本地摄像头", "short_name": "A9 摄像头", "start_url": "/",
                 "display": "standalone", "background_color": "#0b0d10", "theme_color": "#0b0d10",
                 "icons": [{"src": "/icon.svg", "sizes": "any", "type": "image/svg+xml", "purpose": "any"}]}
            self._send_bytes(json.dumps(m, ensure_ascii=False).encode("utf-8"),
                             "application/manifest+json; charset=utf-8", extra={"Cache-Control": "no-cache"})
        elif path == "/icon.svg":
            svg = ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 192 192">'
                   '<rect width="192" height="192" rx="42" fill="#11151b"/>'
                   '<rect x="34" y="58" width="96" height="76" rx="14" fill="none" stroke="#e9edf2" stroke-width="10"/>'
                   '<circle cx="82" cy="96" r="20" fill="none" stroke="#3b82f6" stroke-width="10"/>'
                   '<path d="M130 78l24-14v64l-24-14z" fill="#e9edf2"/></svg>')
            self._send_bytes(svg.encode("utf-8"), "image/svg+xml")
        elif path == "/api/recordings":
            self._json({"ok": True, "items": list_recordings()})
        elif path.startswith("/rec/"):
            name = os.path.basename(path[len("/rec/"):])
            fp = os.path.join(REC_DIR, name)
            if not name.endswith(".mjpg") or not os.path.isfile(fp):
                self._json({"ok": False, "error": "not found"}, 404)
            else:
                data = open(fp, "rb").read()
                self._send_bytes(data, "video/x-motion-jpeg",
                                 extra={"Content-Disposition": f'attachment; filename="{name}"'})
        else:
            self._json({"ok": False, "error": "not found"}, 404)

    def do_POST(self):
        u = urlparse(self.path)
        path, qs = u.path, parse_qs(u.query)
        try:
            if path == "/api/shot":
                with _cond:
                    jpeg = _state["jpeg"]
                if not jpeg:
                    self._json({"ok": False, "error": "还没有画面"}, 503)
                    return
                os.makedirs(SNAP_DIR, exist_ok=True)
                name = time.strftime("shot-%Y%m%d-%H%M%S") + ".jpg"
                with open(os.path.join(SNAP_DIR, name), "wb") as f:
                    f.write(jpeg)
                self._json({"ok": True, "name": name})
            elif path == "/api/record":
                action = (qs.get("action") or [""])[0]
                if action == "start":
                    self._json({"ok": True, "name": start_record()})
                elif action == "stop":
                    name = _state.get("rec_name")
                    stop_record()
                    self._json({"ok": True, "name": name})
                else:
                    self._json({"ok": False, "error": "bad action"}, 400)
            elif path == "/api/night":
                mode = (qs.get("mode") or [""])[0]
                val = {"enabled": 1, "disabled": 2, "automatic": 3}.get(mode)
                if val is None:
                    self._json({"ok": False, "error": "bad mode"}, 400)
                    return
                payload = encode_protobuf_varint(2, val)
                send_control(NIGHT_CMD_SET, payload)
                _state["night"] = mode
                self._json({"ok": True, "night": mode})
            elif path == "/api/quality":
                val = int((qs.get("value") or ["30"])[0])
                payload = encode_protobuf_varint(2, val)
                send_control(QOS_CMD, payload)
                _state["qos"] = val
                self._json({"ok": True, "qos": val})
            elif path == "/api/time":
                res = calibrate_camera_clock()
                log(f"clock calibration: {res}")
                self._json(res)
            else:
                self._json({"ok": False, "error": "not found"}, 404)
        except Exception as e:
            self._json({"ok": False, "error": f"{type(e).__name__}: {e}"}, 503)


def listening_pids(ports=(8080, 8098, 8099)):
    out = run(["netstat", "-ano", "-p", "tcp"], timeout=10)
    want = {str(p) for p in ports}
    pids = []
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 5 and parts[0].upper() == "TCP" and parts[3].upper() == "LISTENING":
            if parts[1].rsplit(":", 1)[-1] in want:
                try:
                    pid = int(parts[4])
                except ValueError:
                    continue
                if pid not in pids and pid != os.getpid():
                    pids.append(pid)
    return pids


def stop_other_servers():
    for pid in listening_pids():
        tl = run(["tasklist", "/FI", "PID eq %d" % pid, "/FO", "CSV", "/NH"], timeout=10)
        if "python" not in tl.lower():
            log("preflight: port held by non-python pid=%d, leave alone" % pid)
            continue
        log("preflight: stopping previous console/serve (python pid=%d)" % pid)
        out = run(["taskkill", "/PID", str(pid), "/F"], timeout=10)
        log("preflight: taskkill -> " + " ".join(out.split())[:90])
    time.sleep(1.5)


def main():
    open(LOG, "w", encoding="utf-8").close()
    log("=== A9 console @ " + time.strftime("%Y-%m-%d %H:%M:%S") + " ===")
    global CAM_IP
    do_switch = not NOSWITCH and not LAN_MODE
    if do_switch:
        stop_other_servers()
        time.sleep(1.5)
    orig = current_ssid()
    if do_switch and orig == CAM_SSID:
        t1 = time.time()
        while time.time() - t1 < 10:
            ss = current_ssid()
            if ss and ss != CAM_SSID:
                orig = ss
                break
            time.sleep(1)
    log("original SSID: " + str(orig))

    if do_switch:
        log("waiting for hotspot " + CAM_SSID + " (up to 180s) ...")
        t0 = time.time()
        seen = False
        while time.time() - t0 < 180:
            if CAM_SSID in run(["netsh", "wlan", "show", "networks"]):
                seen = True
                break
            time.sleep(3)
        log("hotspot visible=%s after %.0fs" % (seen, time.time() - t0))
        if not seen:
            log("ABORT: hotspot not visible in scan")
            return
        guard = orig if (orig and orig != CAM_SSID) else "13"
        _restore_needed["orig"] = guard
        _restore_needed["on"] = True
        atexit.register(restore_network)
        _restore_needed["mode"] = profile_mode(guard)
        if _restore_needed["mode"]:
            set_profile_mode(guard, "manual")
        time.sleep(1)
        ok = join_camera()
        log("on camera subnet: " + str(ok) + " ips=" + ",".join(local_ips()))
        if not ok:
            log("ABORT: could not join camera hotspot")
            restore_network()
            return

    if LAN_MODE:
        guard = orig if (orig and orig not in (CAM_SSID, HOTSPOT_SSID)) else "13"
        _restore_needed["orig"] = guard
        _restore_needed["on"] = True
        atexit.register(restore_network)
        _restore_needed["mode"] = profile_mode(guard)
        if _restore_needed["mode"]:
            set_profile_mode(guard, "manual")
        ip_lan = None
        if current_ssid() == HOTSPOT_SSID and any(not i.startswith("192.168.9.") for i in local_ips()):
            ip_lan = local_ips()[0]
        else:
            ip_lan = join_lan_hotspot()
        if not ip_lan:
            log("ABORT: could not join phone hotspot " + HOTSPOT_SSID)
            restore_network()
            return
        log("waiting for camera on hotspot LAN (port 20190) ...")
        cam_ip = find_camera_on_lan(ip_lan, seconds=75)
        if not cam_ip:
            log("ABORT: camera not found on LAN subnet (port 20190); is it powered/joined?")
            restore_network()
            return
        CAM_IP = cam_ip
        try:
            with open(LAN_CAM_FILE, "w", encoding="utf-8") as f:
                f.write(cam_ip + "\n")
        except Exception:
            pass
        log(f"camera on LAN: {cam_ip}:{CAM_PORT} (PC {ip_lan})")

    threading.Thread(target=camera_worker, daemon=True).start()
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    ips = local_ips() or ["127.0.0.1"]
    log(f"console on port {PORT}: http://127.0.0.1:{PORT}/  LAN: " + ", ".join(f"http://{ip}:{PORT}/" for ip in ips))
    log("press Ctrl+C or close this window to stop")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        log("interrupted")
    finally:
        server.server_close()
        stop_record()
        restore_network()
        log("=== END ===")


if __name__ == "__main__":
    main()
