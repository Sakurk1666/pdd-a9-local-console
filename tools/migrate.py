#!/usr/bin/env python3
"""One-shot: move the A9 camera from its own setup AP onto the old-phone hotspot.

Steps (all automatic, Wi-Fi is restored to the original network at the end):
  0. Ask for the hotspot password (hidden input, never written to any log).
     Create/refresh a Windows WLAN profile for the hotspot and prove this PC
     can join it (LAN IP obtained). If not, abort BEFORE touching the camera.
  1. Join the camera's setup AP (LLM_Y0A9_1DE655, 192.168.9.252).
  2. UDP discovery -> did/lsign, LanAuth, then WifiSet(2602) with
     {f2: hotspot SSID, f3: password}. code 0 means accepted; camera leaves AP
     mode and joins the hotspot as a station.
  3. Join the hotspot, wait for the camera's DHCP lease, find it by scanning
     the subnet for TCP 20190, then discovery + LanAuth + one JPEG frame to
     migrate-check.jpg.
  4. Restore Wi-Fi to the original network (e.g. 13) and its connection mode.

Usage: python migrate.py
Result: migrate-log.txt, migrate-check.jpg, lan-camera.txt (camera's LAN IP).
"""
import getpass
import ipaddress
import os
import socket
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "research", "ino-a9-local-bridge", "ino_a9_bridge", "src"))

from wificam_bridge.camera import (  # noqa: E402
    CameraClient,
    CameraCredentials,
    pack_rpc,
    decrypt_rpc_payload,
)
from wificam_bridge.pprpc import RPCPacket, iter_tcp_packets  # noqa: E402

CAM_SSID = "LLM_Y0A9_1DE655"
AP_IP = "192.168.9.252"
CAM_PORT = 20190
PREKEY = b"A2r0i1m1a2M0a1x6toriQue"
HOTSPOT_SSID = "Xiaomi MI 8 SE_8643"
HOTSPOT_PASSWORD = "00000000"  # user-provided; only used in the WifiSet payload, never logged

LOG = os.path.join(HERE, "migrate-log.txt")
CHECK_JPG = os.path.join(HERE, "migrate-check.jpg")
LAN_FILE = os.path.join(HERE, "lan-camera.txt")
WIFI_SET_CMD = 2602


def log(s):
    line = time.strftime("%H:%M:%S ") + str(s)
    print(line, flush=True)
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def _decode_out(b):
    for enc in ("utf-8", "gbk"):
        try:
            return b.decode(enc)
        except UnicodeDecodeError:
            pass
    return b.decode("gbk", "replace")


def run(cmd, timeout=20):
    try:
        p = subprocess.run(cmd, capture_output=True, timeout=timeout)
        return _decode_out(p.stdout or b"") + _decode_out(p.stderr or b"")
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
    for line in run(["netsh", "wlan", "show", "interfaces"]).splitlines():
        if "SSID" in line and ":" in line and "BSSID" not in line:
            return line.split(":", 1)[1].strip()
    return None


def connect_wifi(ssid):
    out = run(["netsh", "wlan", "connect", "name=" + ssid, "ssid=" + ssid])
    log(f"netsh connect {ssid}: {' '.join(out.split())[:80]}")


def profile_mode(ssid):
    out = run(["netsh", "wlan", "show", "profile", "name=" + ssid])
    for line in out.splitlines():
        if "连接模式" in line or "Connection mode" in line:
            low = line.lower()
            return "auto" if ("自动" in line or "automatic" in low) else "manual"
    return None


def set_profile_mode(ssid, mode):
    out = run(["netsh", "wlan", "set", "profileparameter", "name=" + ssid, "connectionmode=" + mode])
    log(f"profile {ssid} connectionmode={mode}: {' '.join(out.split())[:60]}")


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
                if pid not in pids:
                    pids.append(pid)
    return pids


def stop_other_servers():
    for pid in listening_pids():
        tl = run(["tasklist", "/FI", "PID eq %d" % pid, "/FO", "CSV", "/NH"], timeout=10)
        if "python" not in tl.lower():
            continue
        log("preflight: stopping running console/serve (python pid=%d)" % pid)
        out = run(["taskkill", "/PID", str(pid), "/F"], timeout=10)
        log("preflight: taskkill -> " + " ".join(out.split())[:60])
    time.sleep(1.5)


def wait_visible(ssid, seconds):
    t0 = time.time()
    while time.time() - t0 < seconds:
        if ssid in run(["netsh", "wlan", "show", "networks"]):
            return True
        time.sleep(3)
    return False


def wait_ip(want_ssid, timeout=40, require_prefix=None, forbid_prefix=("169.254.",)):
    """Wait until Wi-Fi is on want_ssid with an IPv4 address matching the rule."""
    t0 = time.time()
    last_ss, last_ip = None, None
    while time.time() - t0 < timeout:
        ss = current_ssid()
        ips = local_ips()
        ip = ips[0] if ips else None
        if (ss, ip) != (last_ss, last_ip):
            log(f"  now ssid={ss!r} ip={ip}")
            last_ss, last_ip = ss, ip
        if ss == want_ssid and ip:
            if all(not ip.startswith(p) for p in forbid_prefix):
                if require_prefix is None or ip.startswith(require_prefix):
                    return ip
        time.sleep(1)
    return None


def join_ssid(ssid, attempt=3, timeout=35, require_prefix=None, forbid_prefix=("169.254.",)):
    for i in range(1, attempt + 1):
        if i > 1:
            log(f"retry join {ssid} ({i}/{attempt}): disconnecting first")
            run(["netsh", "wlan", "disconnect"])
            time.sleep(2)
        connect_wifi(ssid)
        ip = wait_ip(ssid, timeout=timeout, require_prefix=require_prefix, forbid_prefix=forbid_prefix)
        if ip:
            return ip
    return None


# ------------------------------------------------------------ hotspot profile

def ensure_hotspot_profile(ssid, password):
    """Create a WPA2-PSK Windows profile for the phone hotspot (manual connect)."""
    from xml.sax.saxutils import escape
    xml = (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">\n'
        f'  <name>{escape(ssid)}</name>\n'
        '  <SSIDConfig><SSID>'
        f'<name>{escape(ssid)}</name>'
        '</SSID></SSIDConfig>\n'
        '  <connectionType>ESS</connectionType>\n'
        '  <connectionMode>manual</connectionMode>\n'
        '  <MSM><security><authEncryption>'
        '<authentication>WPA2PSK</authentication><encryption>AES</encryption>'
        '<useOneX>false</useOneX>'
        '</authEncryption><sharedKey><keyType>passPhrase</keyType>'
        '<protected>false</protected>'
        f'<keyMaterial>{escape(password)}</keyMaterial>'
        '</sharedKey></security></MSM>\n'
        '</WLANProfile>\n'
    )
    fd, path = tempfile.mkstemp(suffix=".xml", dir=HERE, text=False)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(xml.encode("utf-8"))
        out = run(["netsh", "wlan", "add", "profile", "filename=" + path, "user=current"])
        log("add hotspot profile: " + " ".join(out.split())[:80])
    finally:
        try:
            os.remove(path)
        except Exception:
            pass
    # make sure the profile exists (works for both per-user and all-user profiles)
    listed = run(["netsh", "wlan", "show", "profiles"])
    ok = ssid in listed
    if not ok:
        show = run(["netsh", "wlan", "show", "profile", "name=" + ssid])
        ok = ssid in show and ("配置文件" in show or "Profile" in show)
    log("hotspot profile present=%s" % ok)
    return ok


# ------------------------------------------------------------ camera helpers

def pb_bytes(field, data):
    def vi(n):
        out = bytearray()
        while True:
            b = n & 0x7F
            n >>= 7
            out.append(b | 0x80 if n else b)
            if not n:
                return bytes(out)
    return vi((field << 3) | 2) + vi(len(data)) + data


def read_varint(data, i):
    v, sh = 0, 0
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
    out, i = [], 0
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


def discovery(ip, attempts=6, timeout=2.5):
    pkt = pack_rpc(sequence=1, command_id=2600, plaintext=b"", prefix=PREKEY)
    last = None
    for a in range(1, attempts + 1):
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.settimeout(timeout)
        try:
            u.sendto(b"Qp" + pkt, (ip, CAM_PORT))
            data, _addr = u.recvfrom(65536)
        except Exception as e:
            last = e
            time.sleep(0.7)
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
        last = RuntimeError("unusable discovery reply")
        time.sleep(0.7)
    raise last or RuntimeError("discovery failed")


def scan_20190(ip_own, timeout=0.35):
    net = ipaddress.ip_interface(ip_own + "/24").network
    own = str(ipaddress.ip_address(ip_own))
    candidates = [str(h) for h in net.hosts() if str(h) != own]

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

    open_hosts = []
    with ThreadPoolExecutor(max_workers=96) as ex:
        for r in ex.map(probe, candidates):
            if r:
                open_hosts.append(r)
    return open_hosts


def jpeg_dims(data):
    try:
        i = 2
        while i < len(data):
            if data[i] != 0xFF:
                i += 1
                continue
            m = data[i + 1]
            if m in (0xC0, 0xC1, 0xC2):
                h, w = int.from_bytes(data[i + 5:i + 7], "big"), int.from_bytes(data[i + 7:i + 9], "big")
                return w, h
            if m in (0xD8, 0xD9):
                i += 2
                continue
            i += 2 + int.from_bytes(data[i + 2:i + 4], "big")
    except Exception:
        pass
    return 0, 0


def main():
    open(LOG, "w", encoding="utf-8").close()
    log("=== A9 migrate to phone hotspot @ " + time.strftime("%Y-%m-%d %H:%M:%S") + " ===")
    stop_other_servers()

    orig = current_ssid()
    log("original SSID: " + str(orig))
    guard = orig if (orig and orig not in (CAM_SSID, HOTSPOT_SSID)) else "13"
    orig_mode = profile_mode(guard)
    restored = {"done": False}

    def restore():
        if restored["done"]:
            return
        restored["done"] = True
        log("restoring Wi-Fi to " + guard)
        run(["netsh", "wlan", "disconnect"])
        time.sleep(1)
        connect_wifi(guard)
        t0 = time.time()
        while time.time() - t0 < 25:
            ss = current_ssid()
            if ss == guard and any(not ip.startswith("192.168.9.") for ip in local_ips()):
                break
            time.sleep(1)
        if orig_mode:
            set_profile_mode(guard, orig_mode)
        log(f"restored ssid={current_ssid()} ips={local_ips()}")

    # hotspot password: reuse the already-saved Windows profile when present
    # (created by an earlier run), otherwise ask with a hidden prompt.
    existing_profile = HOTSPOT_SSID in run(["netsh", "wlan", "show", "profiles"])
    password = None
    if existing_profile:
        log("hotspot profile already saved in Windows; skipping password prompt")
        password = HOTSPOT_PASSWORD
    else:
        try:
            password = getpass.getpass(f"Input password for phone hotspot [{HOTSPOT_SSID}]: ")
        except Exception as e:
            log("ABORT: could not read password: %s" % e)
            return
        if not password:
            log("ABORT: empty password")
            return

    try:
        if orig_mode:
            set_profile_mode(guard, "manual")

        # ---- Phase 0: prove the PC can join the phone hotspot
        log("--- phase 0: join phone hotspot (camera untouched) ---")
        if not existing_profile and not ensure_hotspot_profile(HOTSPOT_SSID, password):
            log("ABORT: could not add Windows profile for hotspot")
            return
        orig_ip = local_ips()[0] if local_ips() else None
        forbid = ("192.168.9.", "169.254.") + ((orig_ip,) if orig_ip else ())
        ip0 = None
        if current_ssid() == HOTSPOT_SSID and local_ips():
            ip0 = local_ips()[0]
        else:
            ip0 = join_ssid(HOTSPOT_SSID, attempt=2, timeout=35,
                            forbid_prefix=forbid)
        if not ip0:
            log("ABORT: PC could not obtain a LAN IP from hotspot (is security set to WPA2?)")
            return
        log(f"PC on hotspot: ip={ip0} ssid={current_ssid()}")

        # ---- Phase 1: join camera AP
        log("--- phase 1: join camera setup AP ---")
        ip_ap = None
        if current_ssid() == CAM_SSID and any(i.startswith("192.168.9.") for i in local_ips()):
            ip_ap = local_ips()[0]
        else:
            deadline = time.time() + 150
            round_no = 0
            while time.time() < deadline and not ip_ap:
                round_no += 1
                log(f"trying camera hotspot {CAM_SSID} (round {round_no}) ...")
                run(["netsh", "wlan", "disconnect"])
                time.sleep(2)
                connect_wifi(CAM_SSID)
                ip_ap = wait_ip(CAM_SSID, timeout=22, require_prefix="192.168.9.")
        if not ip_ap:
            log("ABORT: could not join camera hotspot (wake camera: hold MODE ~5s then rerun)")
            return
        log("on camera AP: ip=" + ip_ap)

        # ---- Phase 2: LanAuth + WifiSet
        log("--- phase 2: WifiSet(2602) -> camera joins " + HOTSPOT_SSID + " ---")
        did, lsign = discovery(AP_IP, attempts=8)
        log(f"discovery: did={did} lsign={lsign[:4]}...")
        creds = CameraCredentials(bootstrap_prefix=PREKEY, user=did, lan_password=lsign)
        client = CameraClient(AP_IP, creds, port=CAM_PORT, connect_timeout=6.0, frame_timeout=10.0)
        client.connect()
        log("LanAuth OK")
        payload = pb_bytes(2, HOTSPOT_SSID.encode("utf-8")) + pb_bytes(3, password.encode("utf-8"))
        code = 0
        try:
            resp = client.send_control(WIFI_SET_CMD, payload, timeout=6.0)
            code = getattr(resp, "response_code", None)
            log(f"WifiSet response code={code}")
        except Exception as e:
            # camera leaves AP mode right away, so a missing reply usually means accepted
            log(f"WifiSet sent; no reply ({type(e).__name__}), camera likely switching now")
            code = None
        try:
            client.close()
        except Exception:
            pass
        if code not in (None, 0):
            log("ABORT: camera rejected WifiSet")
            return

        # ---- Phase 3: join hotspot, find camera, verify frame
        log("--- phase 3: join hotspot + find camera + verify frame ---")
        time.sleep(3)
        ip_lan = join_ssid(HOTSPOT_SSID, attempt=3, timeout=40,
                           forbid_prefix=("192.168.9.", "169.254."))
        if not ip_lan:
            log("ABORT: PC could not rejoin hotspot after WifiSet")
            return
        log(f"PC on hotspot: ip={ip_lan}")

        found = None
        deadline = time.time() + 100
        while time.time() < deadline:
            hosts = scan_20190(ip_lan)
            if hosts:
                log(f"scan: port 20190 open on {hosts}")
                found = hosts[0]
                break
            log("scan: camera not seen yet on hotspot subnet, retry in 5s")
            time.sleep(5)
        if not found:
            log("ABORT: camera did not appear on hotspot (wrong password / WPA3? hold MODE 15s to recover AP)")
            return

        did2, lsign2 = discovery(found, attempts=8)
        log(f"discovery on LAN {found}: did={did2} lsign={lsign2[:4]}...")
        creds2 = CameraCredentials(bootstrap_prefix=PREKEY, user=did2, lan_password=lsign2)
        client2 = CameraClient(found, creds2, port=CAM_PORT, connect_timeout=6.0, frame_timeout=12.0)
        client2.connect()
        log(f"LanAuth OK on LAN {found}")
        got = 0
        w = h = 0
        for frame in client2.frames():
            w, h = jpeg_dims(frame)
            with open(CHECK_JPG, "wb") as f:
                f.write(frame)
            got = 1
            log(f"frame: {len(frame)} bytes {w}x{h} -> {CHECK_JPG}")
            break
        client2.close()
        if not got:
            log("ABORT: connected but no video frame received")
            return
        with open(LAN_FILE, "w", encoding="utf-8") as f:
            f.write(found + "\n")
        log(f"SUCCESS: camera is on hotspot LAN at {found}:{CAM_PORT}; saved {LAN_FILE}")
    except Exception as e:
        log(f"ERROR: {type(e).__name__}: {e}")
    finally:
        restore()
        log("=== END ===")


if __name__ == "__main__":
    main()
