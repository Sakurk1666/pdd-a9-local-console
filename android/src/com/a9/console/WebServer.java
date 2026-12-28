package com.a9.console;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/** Small HTTP/1.1 server exposing the same endpoints as console.py. */
final class WebServer {
    static final int PORT = 8080;
    /**
     * Demo access password only. CHANGE THIS before exposing the console to a public network
     * (set your own password, rebuild with: python android/build.py).
     */
    static final String PASSWORD = "12345678";
    final String authToken = new String(Pprpc.md5Hex(("a9:" + PASSWORD).getBytes(StandardCharsets.UTF_8)), StandardCharsets.US_ASCII);
    final CameraClient client;
    final Context ctx;
    byte[] pageBytes;
    volatile ServerSocket server;

    WebServer(CameraClient client, Context ctx) {
        this.client = client;
        this.ctx = ctx;
    }

    void start() {
        try (InputStream is = ctx.getAssets().open("page.html")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = is.read(tmp)) > 0) bos.write(tmp, 0, n);
            pageBytes = bos.toByteArray();
        } catch (IOException e) {
            pageBytes = "<h1>A9 console: page.html missing</h1>".getBytes(StandardCharsets.UTF_8);
            CameraClient.log("load page failed: " + e);
        }
        Thread t = new Thread(() -> {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", PORT), 50);
                server = ss;
                CameraClient.log("HTTP server on " + PORT);
                while (client.running) {
                    final Socket s;
                    try {
                        s = ss.accept();
                    } catch (IOException e) {
                        if (!client.running) break;
                        CameraClient.log("accept failed: " + e);
                        continue;
                    }
                    Thread h = new Thread(() -> handle(s), "A9-http");
                    h.setDaemon(true);
                    h.start();
                }
            } catch (IOException e) {
                CameraClient.log("server failed: " + e);
            }
        }, "A9-http-accept");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        client.running = false;
        ServerSocket ss = server;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) {}
        }
    }

    // ---------------- request handling ----------------
    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            String line = readLine(in);
            if (line == null || line.isEmpty()) { sock.close(); return; }
            String[] parts = line.split(" ");
            if (parts.length < 2) { sock.close(); return; }
            String method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];
            Map<String, String> headers = new HashMap<>();
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int i = h.indexOf(':');
                if (i > 0) headers.put(h.substring(0, i).trim().toLowerCase(Locale.US), h.substring(i + 1).trim());
            }
            String cl = headers.get("content-length");
            ByteArrayOutputStream bodyBuf = new ByteArrayOutputStream();
            if (cl != null) {
                try {
                    int n = Integer.parseInt(cl.trim());
                    for (int i = 0; i < n; i++) {
                        int b = in.read();
                        if (b < 0) break;
                        if (bodyBuf.size() < 4096) bodyBuf.write(b);
                    }
                } catch (Exception ignored) {}
            }
            String path = target, query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) { path = target.substring(0, qi); query = target.substring(qi + 1); }
            Map<String, String> qs = parseQuery(query);
            String cookie = headers.get("cookie");
            boolean authed = cookie != null && cookie.contains("a9auth=" + authToken);
            boolean publicPath = path.equals("/login") || path.equals("/api/login")
                    || path.equals("/icon.svg") || path.equals("/manifest.webmanifest");
            if (!authed && !publicPath) {
                if (method.equals("GET") && !path.startsWith("/api/") && !path.equals("/stream.mjpeg")
                        && !path.equals("/audio.pcm") && !path.startsWith("/snapshots/")
                        && !path.startsWith("/rec/") && !path.equals("/snapshot.jpg")) {
                    redirect(out, "/login", null);
                } else {
                    sendJson(out, 401, "{\"ok\":false,\"error\":\"unauthorized\"}");
                }
                out.flush();
                return;
            }
            if (method.equals("GET")) doGet(path, qs, out);
            else if (method.equals("POST")) doPost(path, qs, bodyBuf.toString("UTF-8"), out);
            else sendJson(out, 405, "{\"ok\":false,\"error\":\"method not allowed\"}");
            try { out.flush(); } catch (IOException ignored) {}
        } catch (Throwable e) {
            // client went away or malformed request
        } finally {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
            if (bos.size() > 16384) break;
        }
        if (c < 0 && bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    static Map<String, String> parseQuery(String q) {
        Map<String, String> out = new HashMap<>();
        if (q == null || q.isEmpty()) return out;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            try {
                if (i >= 0) out.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
                else out.put(URLDecoder.decode(kv, "UTF-8"), "");
            } catch (Exception ignored) {}
        }
        return out;
    }

    // ---------------- GET ----------------
    private void doGet(String path, Map<String, String> qs, OutputStream out) throws IOException {
        if (path.equals("/login")) {
            send(out, 200, "text/html; charset=utf-8", loginPage(qs.containsKey("e")).getBytes(StandardCharsets.UTF_8), null);
        } else if (path.equals("/")) {
            send(out, 200, "text/html; charset=utf-8", pageBytes, null);
        } else if (path.equals("/snapshot.jpg")) {
            byte[] jpeg = client.latestJpeg;
            if (jpeg == null) sendJson(out, 503, "{\"ok\":false,\"error\":\"no frame yet\"}");
            else send(out, 200, "image/jpeg", jpeg, null);
        } else if (path.startsWith("/snapshots/")) {
            String name = baseName(path.substring("/snapshots/".length()));
            File fp = new File(client.snapDir, name);
            if (name.isEmpty() || !fp.isFile()) sendJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
            else send(out, 200, "image/jpeg", readFile(fp), null);
        } else if (path.equals("/stream.mjpeg")) {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                    + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            long last = -1;
            try {
                while (client.running) {
                    byte[] jpeg;
                    synchronized (client.lock) {
                        while (client.running && client.seq == last) {
                            try { client.lock.wait(15000); } catch (InterruptedException e) { return; }
                        }
                        if (!client.running) break;
                        if (client.seq == last) continue;
                        last = client.seq;
                        jpeg = client.latestJpeg;
                    }
                    if (jpeg == null) continue;
                    out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpeg.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(jpeg);
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        } else if (path.equals("/audio.pcm")) {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/L16;rate=8000;channels=1\r\n"
                    + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            try {
                client.streamAudio(out);
            } catch (IOException ignored) {
            }
        } else if (path.equals("/api/convert")) {
            String name = baseName(qs.getOrDefault("name", ""));
            if (!name.startsWith("rec-") || !name.endsWith(".mjpg")) {
                sendJson(out, 400, "{\"ok\":false,\"error\":\"bad name\"}");
            } else {
                client.convertRecordingToMp4(name);
                String mp4 = name.substring(0, name.length() - 5) + ".mp4";
                PublicStore.Item it = PublicStore.find(ctx, mp4);
                sendJson(out, 200, "{\"ok\":" + (it != null) + ",\"name\":\"" + esc(mp4) + "\",\"size\":" + (it == null ? 0 : it.size) + "}");
            }
        } else if (path.equals("/api/status")) {
            sendJson(out, 200, statusJson());
        } else if (path.equals("/api/snapshots")) {
            sendJson(out, 200, fileListJson(client.snapDir, null, 24, "items"));
        } else if (path.equals("/api/recordings")) {
            sendJson(out, 200, recordingsJson());
        } else if (path.startsWith("/rec/")) {
            String name = baseName(path.substring("/rec/".length()));
            boolean isMp4 = name.endsWith(".mp4");
            boolean valid = !name.isEmpty() && (isMp4 || name.endsWith(".mjpg")) && name.indexOf('/') < 0 && name.indexOf('\\') < 0;
            String mime = isMp4 ? "video/mp4" : "video/x-motion-jpeg";
            Map<String, String> extra = new HashMap<>();
            extra.put("Content-Disposition", "attachment; filename=\"" + name + "\"");
            PublicStore.Item item = valid ? PublicStore.find(ctx, name) : null;
            if (item != null && item.size > 0) {
                try (InputStream is = PublicStore.openIn(ctx, item)) {
                    sendStream(out, 200, mime, item.size, is, extra);
                }
            } else {
                File fp = new File(client.recDir, name);
                if (!valid || !fp.isFile()) {
                    sendJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
                } else {
                    send(out, 200, mime, readFile(fp), extra);
                }
            }
        } else if (path.equals("/api/camtime")) {
            try {
                Long ts = client.camTimeEpoch();
                if (ts == null) {
                    sendJson(out, 200, "{\"ok\":false,\"epoch\":null,\"text\":null}");
                } else {
                    String text = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ts * 1000L));
                    sendJson(out, 200, "{\"ok\":true,\"epoch\":" + ts + ",\"text\":\"" + esc(text) + "\"}");
                }
            } catch (Exception e) {
                sendJson(out, 200, "{\"ok\":false,\"error\":\"" + esc(e.toString()) + "\"}");
            }
        } else if (path.equals("/manifest.webmanifest")) {
            String m = "{\"name\":\"A9 本地摄像头\",\"short_name\":\"A9 摄像头\",\"start_url\":\"/\","
                    + "\"display\":\"standalone\",\"background_color\":\"#0b0d10\",\"theme_color\":\"#0b0d10\","
                    + "\"icons\":[{\"src\":\"/icon.svg\",\"sizes\":\"any\",\"type\":\"image/svg+xml\",\"purpose\":\"any\"}]}";
            send(out, 200, "application/manifest+json; charset=utf-8", m.getBytes(StandardCharsets.UTF_8), null);
        } else if (path.equals("/icon.svg")) {
            String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 192 192\">"
                    + "<rect width=\"192\" height=\"192\" rx=\"42\" fill=\"#11151b\"/>"
                    + "<rect x=\"34\" y=\"58\" width=\"96\" height=\"76\" rx=\"14\" fill=\"none\" stroke=\"#e9edf2\" stroke-width=\"10\"/>"
                    + "<circle cx=\"82\" cy=\"96\" r=\"20\" fill=\"none\" stroke=\"#3b82f6\" stroke-width=\"10\"/>"
                    + "<path d=\"M130 78l24-14v64l-24-14z\" fill=\"#e9edf2\"/></svg>";
            send(out, 200, "image/svg+xml", svg.getBytes(StandardCharsets.UTF_8), null);
        } else {
            sendJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
        }
    }

    private String statusJson() {
        String lan = lanIp();
        String recNameVal = client.recName;
        StringBuilder sb = new StringBuilder();
        sb.append("{\"connected\":").append(client.connected);
        sb.append(",\"fps\":").append(num(client.fps, 1));
        sb.append(",\"kbps\":").append(num(client.kbps, 0));
        sb.append(",\"size\":").append(client.frameSize);
        sb.append(",\"res\":\"").append(esc(client.res == null ? "" : client.res)).append("\"");
        sb.append(",\"seq\":").append(client.seq);
        sb.append(",\"night\":").append(client.night == null ? "null" : "\"" + esc(client.night) + "\"");
        sb.append(",\"recording\":").append(client.recording);
        sb.append(",\"rec_name\":").append(recNameVal == null ? "null" : "\"" + esc(recNameVal) + "\"");
        sb.append(",\"frames_total\":").append(client.framesTotal);
        boolean live = client.audioLastTs > 0 && System.currentTimeMillis() - client.audioLastTs < 3000;
        sb.append(",\"audio_on\":").append(client.audioOn);
        sb.append(",\"audio_live\":").append(live);
        sb.append(",\"audio_chunks\":").append(client.audioChunks);
        sb.append(",\"audio_kbps\":").append(num(client.audioKbps, 0));
        sb.append(",\"lan_ip\":\"").append(esc(lan == null ? "" : lan)).append("\"");
        sb.append(",\"port\":").append(PORT);
        sb.append(",\"recordings_dir\":\"").append(PublicStore.DISPLAY_DIR).append("\"}");
        return sb.toString();
    }

    private static String num(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) v = 0;
        return String.format(Locale.US, "%." + decimals + "f", v);
    }

    private String recordingsJson() {
        List<PublicStore.Item> mp4s = PublicStore.list(ctx, "rec-", ".mp4", 1000);
        List<PublicStore.Item> raw = PublicStore.list(ctx, "rec-", ".mjpg", 1000);
        Set<String> haveMp4 = new HashSet<>();
        for (PublicStore.Item it : mp4s) haveMp4.add(it.name.substring(0, it.name.length() - 4));
        List<PublicStore.Item> list = new ArrayList<>(mp4s);
        for (PublicStore.Item it : raw) {
            String base = it.name.substring(0, it.name.length() - 5);
            if (!haveMp4.contains(base)) list.add(it);
        }
        if (list.isEmpty()) {
            // Before migration finishes (or if MediaStore is unavailable) fall back to app-private files.
            List<File> files = new ArrayList<>();
            File[] arr = client.recDir.listFiles();
            if (arr != null) for (File f : arr) if (f.isFile() && f.length() > 0 && f.getName().endsWith(".mjpg")) files.add(f);
            Collections.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"dir\":\"" + esc(PublicStore.DISPLAY_DIR) + "\",\"items\":[");
            int n = 0;
            for (File f : files) {
                if (n++ > 0) sb.append(',');
                sb.append("{\"name\":\"").append(esc(f.getName())).append("\",\"size\":").append(f.length()).append('}');
                if (n >= 1000) break;
            }
            sb.append("]}");
            return sb.toString();
        }
        Collections.sort(list, (a, b) -> b.name.compareTo(a.name));
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"dir\":\"" + esc(PublicStore.DISPLAY_DIR) + "\",\"items\":[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(esc(list.get(i).name)).append("\",\"size\":").append(list.get(i).size).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String fileListJson(File dir, String suffix, int limit, String key) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"").append(key).append("\":[");
        File[] files = dir != null ? dir.listFiles() : null;
        if (files != null) {
            List<File> list = new ArrayList<>(Arrays.asList(files));
            Collections.sort(list, (a, b) -> b.getName().compareTo(a.getName()));
            int n = 0;
            for (File f : list) {
                if (!f.isFile()) continue;
                if (suffix != null && !f.getName().endsWith(suffix)) continue;
                if (n++ > 0) sb.append(',');
                sb.append("{\"name\":\"").append(esc(f.getName())).append("\",\"size\":").append(f.length()).append('}');
                if (n >= limit) break;
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    // ---------------- POST ----------------
    private void doPost(String path, Map<String, String> qs, String body, OutputStream out) throws IOException {
        try {
            if (path.equals("/api/login")) {
                String pw = qs.get("pw");
                if (pw == null && body != null) pw = parseQuery(body).get("pw");
                if (PASSWORD.equals(pw)) {
                    redirect(out, "/", "a9auth=" + authToken + "; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax");
                } else {
                    redirect(out, "/login?e=1", null);
                }
            } else if (path.equals("/api/shot")) {
                byte[] jpeg = client.latestJpeg;
                if (jpeg == null) { sendJson(out, 503, "{\"ok\":false,\"error\":\"还没有画面\"}"); return; }
                client.snapDir.mkdirs();
                String name = "shot-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".jpg";
                writeFile(new File(client.snapDir, name), jpeg);
                try {
                    if (PublicStore.find(ctx, name) == null) PublicStore.copyBytes(ctx, name, jpeg, "image/jpeg");
                } catch (Exception e) {
                    CameraClient.log("export snapshot failed: " + e);
                }
                sendJson(out, 200, "{\"ok\":true,\"name\":\"" + esc(name) + "\"}");
            } else if (path.equals("/api/record")) {
                String action = qs.getOrDefault("action", "");
                if (action.equals("start")) {
                    String name = client.startRecord();
                    if (name == null) sendJson(out, 500, "{\"ok\":false,\"error\":\"无法创建录像文件\"}");
                    else sendJson(out, 200, "{\"ok\":true,\"name\":\"" + esc(name) + "\"}");
                } else if (action.equals("stop")) {
                    String name = client.stopRecord();
                    sendJson(out, 200, "{\"ok\":true,\"name\":" + (name == null ? "null" : "\"" + esc(name) + "\"") + "}");
                } else {
                    sendJson(out, 400, "{\"ok\":false,\"error\":\"bad action\"}");
                }
            } else if (path.equals("/api/night")) {
                String mode = qs.getOrDefault("mode", "");
                int val;
                if (mode.equals("enabled")) val = 1;
                else if (mode.equals("disabled")) val = 2;
                else if (mode.equals("automatic")) val = 3;
                else { sendJson(out, 400, "{\"ok\":false,\"error\":\"bad mode\"}"); return; }
                client.sendControl(2635, Pprpc.pbVarint(2, val), 6000);
                client.night = mode;
                sendJson(out, 200, "{\"ok\":true,\"night\":\"" + mode + "\"}");
            } else if (path.equals("/api/time")) {
                CameraClient.CalibResult r = client.calibrateClock();
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":").append(r.ok);
                sb.append(",\"method\":").append(r.method == null ? "null" : "\"" + esc(r.method) + "\"");
                sb.append(",\"before\":").append(r.before == null ? "null" : r.before);
                sb.append(",\"after\":").append(r.after == null ? "null" : r.after);
                sb.append(",\"after_ts\":").append(r.afterTs == null ? "null" : num(r.afterTs, 3));
                sb.append(",\"attempts\":[");
                for (int i = 0; i < r.attempts.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append('"').append(esc(r.attempts.get(i))).append('"');
                }
                sb.append("]}");
                CameraClient.log("clock calibration: " + sb);
                sendJson(out, 200, sb.toString());
            } else {
                sendJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
            }
        } catch (Exception e) {
            sendJson(out, 503, "{\"ok\":false,\"error\":\"" + esc(e.toString()) + "\"}");
        }
    }

    // ---------------- helpers ----------------
    static String baseName(String name) {
        int i = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        return i >= 0 ? name.substring(i + 1) : name;
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    static void redirect(OutputStream out, String location, String setCookie) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 302 Found\r\nLocation: ").append(location).append("\r\n");
        if (setCookie != null) h.append("Set-Cookie: ").append(setCookie).append("\r\n");
        h.append("Content-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    static String loginPage(boolean error) {
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>A9 控制台 · 访问验证</title><style>"
                + "html,body{height:100%;margin:0;background:#0b0d10;color:#e9edf2;font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif}"
                + "body{display:flex;align-items:center;justify-content:center;padding:20px}"
                + "form{width:100%;max-width:360px;background:#121821;border:1px solid #243141;border-radius:16px;padding:26px 22px}"
                + "h1{font-size:19px;margin:0 0 6px}p{font-size:13px;color:#8fa0b3;margin:0 0 18px;line-height:1.6}"
                + "input{width:100%;box-sizing:border-box;padding:12px 14px;border-radius:10px;border:1px solid #2c3d52;background:#0b1119;color:#fff;font-size:16px;outline:none}"
                + "input:focus{border-color:#3b82f6}button{width:100%;margin-top:14px;padding:12px;border:0;border-radius:10px;background:#3b82f6;color:#fff;font-size:15px;font-weight:600}"
                + ".err{color:#ff8b8b;font-size:13px;margin:10px 0 0}</style></head><body><form method=\"post\" action=\"/api/login\">"
                + "<h1>A9 控制台</h1><p>请输入访问密码后继续。此页面只在本机热点内提供，不连接外网。</p>"
                + "<input type=\"password\" name=\"pw\" placeholder=\"访问密码\" autofocus autocomplete=\"current-password\">"
                + (error ? "<div class=\"err\">密码不对，请重试</div>" : "")
                + "<button type=\"submit\">进入</button></form></body></html>";
    }

    static void sendJson(OutputStream out, int code, String json) throws IOException {
        send(out, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8), null);
    }

    static void sendStream(OutputStream out, int code, String ctype, long length, InputStream in, Map<String, String> extra) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(code == 200 ? " OK\r\n" : " ERR\r\n");
        h.append("Content-Type: ").append(ctype).append("\r\n");
        h.append("Content-Length: ").append(length).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        if (extra != null) for (Map.Entry<String, String> e : extra.entrySet()) h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    static void send(OutputStream out, int code, String ctype, byte[] body, Map<String, String> extra) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(code == 200 ? " OK\r\n" : " ERR\r\n");
        h.append("Content-Type: ").append(ctype).append("\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        if (extra != null) for (Map.Entry<String, String> e : extra.entrySet()) h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    static byte[] readFile(File f) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] tmp = new byte[16384];
            int n;
            while ((n = fis.read(tmp)) > 0) bos.write(tmp, 0, n);
        }
        return bos.toByteArray();
    }

    static void writeFile(File f, byte[] data) throws IOException {
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
            fos.write(data);
        }
    }

    static String lanIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("192.168.9.")) return ip;
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")) {
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }
}
