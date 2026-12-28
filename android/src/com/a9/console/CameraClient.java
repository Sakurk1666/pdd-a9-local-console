package com.a9.console;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** PPRPC camera client + service state shared with the HTTP console. */
final class CameraClient {
    static final String TAG = "A9Cam";
    static final String CAM_IP = "192.168.9.252";
    static final int CAM_PORT = 20190;
    static final long HEARTBEAT_MS = 500;
    static final long FRAME_TIMEOUT_MS = 45000;
    static final int AUDIO_RING = 65536;

    final Context appCtx;
    final File baseDir;
    final File snapDir;
    final File recDir;
    volatile Runnable stateListener;
    volatile boolean running = true;
    static volatile android.net.Network wifiNetwork;

    // ---- shared state for the web UI
    final Object lock = new Object();
    volatile boolean connected = false;
    volatile byte[] latestJpeg;
    volatile long seq = 0;
    volatile double fps = 0;
    volatile double kbps = 0;
    volatile int frameSize = 0;
    volatile String res = "";
    volatile String night = null;
    volatile boolean recording = false;
    volatile String recName = null;
    volatile long framesTotal = 0;
    volatile boolean audioOn = false;
    volatile double audioKbps = 0;
    volatile long audioChunks = 0;
    volatile long audioBytes = 0;
    volatile long audioLastTs = 0;

    // ---- audio ring buffer
    final Object audioLock = new Object();
    final byte[] audioRing = new byte[AUDIO_RING];
    long audioEnd = 0;
    final ArrayDeque<long[]> audioStats = new ArrayDeque<>();
    static final short[] ALAW = buildAlaw();

    // ---- recording
    final Object recLock = new Object();
    final Object convLock = new Object();
    OutputStream recOut;
    Uri recUri;

    // ---- frame stats
    final ArrayDeque<long[]> frameStats = new ArrayDeque<>();

    private volatile Session current;

    CameraClient(Context ctx) {
        appCtx = ctx.getApplicationContext();
        baseDir = appCtx.getFilesDir();
        snapDir = new File(baseDir, "snapshots");
        recDir = new File(baseDir, "recordings");
        Thread mig = new Thread(this::migrateOldFiles, "A9-migrate");
        mig.setDaemon(true);
        mig.start();
    }

    /** Move recordings (and copy snapshots) made by older versions into Download/A9Console. */
    private void migrateOldFiles() {
        try {
            for (PublicStore.Item it : PublicStore.list(appCtx, "rec-", null, 500)) {
                if (it.size <= 0) {
                    PublicStore.delete(appCtx, it.name);
                    log("removed empty public recording: " + it.name);
                }
            }
            File[] recs = recDir.listFiles();
            if (recs != null) {
                for (File f : recs) {
                    if (!f.isFile() || !f.getName().endsWith(".mjpg")) continue;
                    if (f.length() == 0) { f.delete(); continue; }
                    if (PublicStore.find(appCtx, f.getName()) == null) {
                        try {
                            PublicStore.copyFile(appCtx, f, f.getName(), "video/x-motion-jpeg");
                            log("migrated recording to " + PublicStore.DISPLAY_DIR + "/" + f.getName());
                        } catch (Exception e) {
                            log("migrate recording failed " + f.getName() + ": " + e);
                            continue;
                        }
                    }
                    f.delete();
                }
            }
            File[] snaps = snapDir.listFiles();
            if (snaps != null) {
                for (File f : snaps) {
                    if (!f.isFile() || !f.getName().endsWith(".jpg")) continue;
                    if (PublicStore.find(appCtx, f.getName()) == null) {
                        try {
                            PublicStore.copyFile(appCtx, f, f.getName(), "image/jpeg");
                        } catch (Exception e) {
                            log("migrate snapshot failed " + f.getName() + ": " + e);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            log("migrateOldFiles failed: " + t);
        }
    }

    static short[] buildAlaw() {
        short[] t = new short[256];
        for (int i = 0; i < 256; i++) {
            int a = i ^ 0x55;
            int v = (a & 0x0F) << 4;
            int seg = (a & 0x70) >> 4;
            if (seg == 0) v += 8;
            else if (seg == 1) v += 0x108;
            else v = (v + 0x108) << (seg - 1);
            t[i] = (short) ((a & 0x80) != 0 ? v : -v);
        }
        return t;
    }

    static void log(String s) {
        Log.i(TAG, s);
    }

    // ================= worker =================
    void start() {
        Thread t = new Thread(this::worker, "A9-camera");
        t.setDaemon(true);
        t.start();
    }

    private void worker() {
        while (running) {
            Session s = null;
            try {
                String[] cred = Pprpc.discover(CAM_IP, CAM_PORT);
                log("discovery ok did=" + cred[0]);
                s = new Session(cred[0], cred[1]);
                s.open();
                current = s;
                synchronized (lock) {
                    connected = true;
                    night = null;
                }
                log("camera session open");
                Runnable cb = stateListener;
                if (cb != null) cb.run();
                try {
                    String n = getNight();
                    if (n != null) night = n;
                } catch (Exception e) {
                    log("night get failed: " + e);
                }
                s.awaitClose();
            } catch (Throwable e) {
                log("camera session error: " + e);
            } finally {
                if (s != null) s.close();
                current = null;
                synchronized (lock) {
                    connected = false;
                    audioOn = false;
                    lock.notifyAll();
                }
                synchronized (audioLock) { audioLock.notifyAll(); }
                Runnable cb = stateListener;
                if (cb != null) cb.run();
            }
            if (running) sleepQuiet(2000);
        }
    }

    static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    // ================= state getters / controls =================
    private Session needSession() throws IOException {
        Session s = current;
        if (s == null || !s.isOpen()) throw new IOException("camera not connected");
        return s;
    }

    Pprpc.Packet sendControl(int cmd, byte[] payload, long timeoutMs) throws IOException {
        return needSession().sendControl(cmd, payload, timeoutMs);
    }

    String getNight() throws IOException {
        Pprpc.Packet r = sendControl(2636, new byte[0], 5000);
        byte[] pt = Pprpc.decryptRpcPayload(r, Pprpc.PREKEY);
        Long v = Pprpc.firstLong(Pprpc.fields(pt), 1);
        if (v == null) return null;
        if (v == 1) return "enabled";
        if (v == 2) return "disabled";
        if (v == 3) return "automatic";
        return String.valueOf(v);
    }

    Long camTimeEpoch() throws IOException {
        Pprpc.Packet r = sendControl(2632, new byte[0], 5000);
        byte[] pt = Pprpc.decryptRpcPayload(r, Pprpc.PREKEY);
        return Pprpc.firstLong(Pprpc.fields(pt), 3);
    }

    static final class CalibResult {
        boolean ok;
        String method;
        Long before, after;
        Double afterTs;
        final java.util.List<String> attempts = new java.util.ArrayList<>();
    }

    CalibResult calibrateClock() {
        CalibResult out = new CalibResult();
        long now = System.currentTimeMillis() / 1000L;
        try { out.before = camTimeEpoch(); } catch (Exception e) { out.before = null; }
        int[] cfgFields = {3, 3, 2, 1};
        long[] cfgVals = {now, now * 1000L, now, now};
        String[] labels = {"f3=seconds", "f3=ms", "f2=seconds", "f1=seconds"};
        for (int i = 0; i < cfgFields.length; i++) {
            String label = labels[i];
            try {
                sendControl(2631, Pprpc.pbVarint(cfgFields[i], cfgVals[i]), 5000);
            } catch (Exception e) {
                appendAttempt(out, label + ": send failed " + e);
                continue;
            }
            sleepQuiet(300);
            Long after;
            try {
                after = camTimeEpoch();
            } catch (Exception e) {
                appendAttempt(out, label + ": readback failed " + e);
                continue;
            }
            appendAttempt(out, label + ": camera now " + after);
            if (after == null) continue;
            if (Math.abs(after - now) <= 5) {
                out.ok = true; out.method = label; out.after = after; out.afterTs = (double) after;
                return out;
            }
            if (Math.abs(after - now * 1000L) <= 5000) {
                out.ok = true; out.method = label; out.after = after; out.afterTs = after / 1000.0;
                return out;
            }
        }
        return out;
    }

    private static void appendAttempt(CalibResult r, String s) {
        r.attempts.add(s);
    }

    String startRecord() {
        synchronized (recLock) {
            if (recording) return recName;
            try {
                String base = "rec-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                String name = base + ".mjpg";
                if (PublicStore.find(appCtx, name) != null) name = base + "-" + (System.currentTimeMillis() % 1000) + ".mjpg";
                recUri = PublicStore.create(appCtx, name, "video/x-motion-jpeg");
                recOut = new BufferedOutputStream(PublicStore.openOut(appCtx, recUri), 65536);
                recording = true;
                recName = name;
                log("recording start: " + PublicStore.DISPLAY_DIR + "/" + name);
                return name;
            } catch (Exception e) {
                log("startRecord failed: " + e);
                recOut = null;
                recUri = null;
                return null;
            }
        }
    }

    String stopRecord() {
        synchronized (recLock) {
            String name = recName;
            if (recOut != null) {
                try { recOut.close(); } catch (IOException ignored) {}
                recOut = null;
            }
            if (recUri != null) {
                PublicStore.finish(appCtx, recUri);
                recUri = null;
            }
            String savedName = name;
            if (savedName != null) {
                PublicStore.Item saved = PublicStore.find(appCtx, savedName);
                if (saved != null && saved.size <= 0) {
                    PublicStore.delete(appCtx, savedName);
                    log("empty recording removed: " + savedName);
                    savedName = null;
                }
            }
            if (recording) log("recording saved: " + PublicStore.DISPLAY_DIR + "/" + savedName);
            recording = false;
            recName = null;
            final String rawName = savedName;
            if (rawName != null) {
                Thread t = new Thread(() -> convertRecordingToMp4(rawName), "A9-mp4");
                t.setDaemon(true);
                t.start();
            }
            return savedName;
        }
    }

    /** Convert a raw .mjpg recording in public storage to a playable H.264 .mp4 and remove the raw file. */
    void convertRecordingToMp4(String rawName) {
        if (rawName == null || !rawName.endsWith(".mjpg")) return;
        synchronized (convLock) {
            String mp4Name = rawName.substring(0, rawName.length() - 5) + ".mp4";
            if (PublicStore.find(appCtx, mp4Name) != null) {
                PublicStore.delete(appCtx, rawName);
                return;
            }
            File tmpIn = new File(appCtx.getCacheDir(), "conv-" + rawName);
            File tmpOut = new File(appCtx.getCacheDir(), "conv-" + mp4Name);
            try {
                PublicStore.Item raw = PublicStore.find(appCtx, rawName);
                File inner = null;
                InputStream src = null;
                if (raw != null) {
                    src = PublicStore.openIn(appCtx, raw);
                } else {
                    inner = new File(recDir, rawName);
                    if (inner.isFile()) src = new FileInputStream(inner);
                }
                if (src == null) return;
                try (InputStream in = src; OutputStream out = new FileOutputStream(tmpIn)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                long t0 = System.currentTimeMillis();
                boolean ok = Mp4Converter.convert(tmpIn, tmpOut, 10);
                if (ok && tmpOut.length() > 1024) {
                    if (PublicStore.find(appCtx, mp4Name) == null) {
                        PublicStore.copyFile(appCtx, tmpOut, mp4Name, "video/mp4");
                    }
                    PublicStore.delete(appCtx, rawName);
                    if (inner != null) inner.delete();
                    log("converted " + rawName + " -> " + mp4Name + " (" + tmpOut.length() + " bytes, "
                            + (System.currentTimeMillis() - t0) + " ms)");
                } else {
                    log("convert failed " + rawName);
                }
            } catch (Throwable t) {
                log("convert error " + rawName + ": " + t);
            } finally {
                tmpIn.delete();
                tmpOut.delete();
            }
        }
    }

    void closeAll() {
        running = false;
        Session s = current;
        if (s != null) s.close();
        stopRecord();
    }

    // ================= audio =================
    void onAlaw(byte[] alaw) {
        long now = System.currentTimeMillis();
        byte[] pcm = new byte[alaw.length * 2];
        for (int i = 0; i < alaw.length; i++) {
            short v = ALAW[alaw[i] & 0xFF];
            pcm[2 * i] = (byte) (v & 0xFF);
            pcm[2 * i + 1] = (byte) ((v >> 8) & 0xFF);
        }
        synchronized (audioLock) {
            int n = pcm.length;
            if (n > AUDIO_RING) {
                audioEnd += n - AUDIO_RING;
                n = AUDIO_RING;
                pcm = Arrays.copyOfRange(pcm, pcm.length - AUDIO_RING, pcm.length);
            }
            for (int i = 0; i < n; i++) audioRing[(int) ((audioEnd + i) % AUDIO_RING)] = pcm[i];
            audioEnd += n;
            audioChunks++;
            audioBytes += n;
            audioLastTs = now;
            audioStats.addLast(new long[]{now, n});
            long cut = now - 2000;
            while (!audioStats.isEmpty() && audioStats.peekFirst()[0] < cut) audioStats.pollFirst();
            long total = 0;
            long first = now;
            for (long[] e : audioStats) { total += e[1]; if (e[0] < first) first = e[0]; }
            double span = Math.max(500.0, now - first);
            audioKbps = first == now ? 0 : Math.round(total * 8.0 / span);
            audioLock.notifyAll();
        }
    }

    void audioAddChunkCount(byte[] alaw) {} // placeholder (kept for clarity)

    void streamAudio(OutputStream out) throws IOException {
        long pos = -1;
        while (running) {
            byte[] chunk = null;
            synchronized (audioLock) {
                long base = Math.max(0, audioEnd - AUDIO_RING);
                long end = audioEnd;
                if (pos < 0) pos = Math.max(base, end - 1600);
                if (pos < base || pos > end) pos = Math.max(base, end - 1600);
                if (pos < end) {
                    int n = (int) Math.min(4096, end - pos);
                    chunk = new byte[n];
                    for (int i = 0; i < n; i++) chunk[i] = audioRing[(int) ((pos + i) % AUDIO_RING)];
                    pos += n;
                } else {
                    try { audioLock.wait(5000); } catch (InterruptedException e) { return; }
                }
            }
            if (chunk != null) {
                out.write(chunk);
                out.flush();
            }
        }
    }

    // ================= frames =================
    void onFrame(byte[] jpeg) {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            latestJpeg = jpeg;
            seq++;
            framesTotal++;
            frameSize = jpeg.length;
            String d = jpegDims(jpeg);
            if (d != null) res = d;
            frameStats.addLast(new long[]{now, jpeg.length});
            long cut = now - 2000;
            while (!frameStats.isEmpty() && frameStats.peekFirst()[0] < cut) frameStats.pollFirst();
            long bytes = 0, first = now;
            for (long[] e : frameStats) { bytes += e[1]; if (e[0] < first) first = e[0]; }
            double span = Math.max(500.0, now - first);
            if (frameStats.size() >= 2 && first != now) {
                fps = (frameStats.size() - 1) * 1000.0 / Math.max(1, now - first);
                kbps = bytes * 8.0 / span;
            }
            lock.notifyAll();
        }
        synchronized (recLock) {
            if (recOut != null) {
                try {
                    recOut.write(jpeg);
                    recOut.flush();
                } catch (IOException e) {
                    log("recording write failed: " + e);
                }
            }
        }
    }

    static String jpegDims(byte[] d) {
        try {
            int i = 2;
            while (i + 9 < d.length) {
                if ((d[i] & 0xFF) != 0xFF) { i++; continue; }
                int m = d[i + 1] & 0xFF;
                if (m == 0xC0 || m == 0xC1 || m == 0xC2) {
                    int h = ((d[i + 5] & 0xFF) << 8) | (d[i + 6] & 0xFF);
                    int w = ((d[i + 7] & 0xFF) << 8) | (d[i + 8] & 0xFF);
                    return w + "x" + h;
                }
                i++;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ================= one TCP session =================
    private final class Session {
        final String did, lsign;
        Socket sock;
        InputStream in;
        OutputStream out;
        byte[] buf = new byte[0];
        int nextSeq = 5;
        final Map<Long, Pending> pending = new HashMap<>();
        volatile boolean open = true;
        volatile boolean handshakeDone = false;
        volatile Throwable readError;
        byte[] sessionPrefix;
        Pprpc.Reassembler reasm;
        Thread reader;
        long latestAvSeq = -1;
        long nextHb = 0;
        long lastActivity = System.currentTimeMillis();
        long lastFrame = System.currentTimeMillis();
        volatile boolean videoSeen = false;
        volatile int syncReplies = 0;

        Session(String did, String lsign) { this.did = did; this.lsign = lsign; }

        boolean isOpen() { return open && handshakeDone; }

        void open() throws IOException {
            sock = new Socket();
            android.net.Network wn = wifiNetwork;
            if (wn != null) wn.bindSocket(sock);
            sock.connect(new InetSocketAddress(CAM_IP, CAM_PORT), 6000);
            sock.setSoTimeout(150);
            sock.setTcpNoDelay(true);
            in = new BufferedInputStream(sock.getInputStream());
            out = sock.getOutputStream();
            lastActivity = System.currentTimeMillis();
            reader = new Thread(this::readLoop, "A9-reader");
            reader.setDaemon(true);
            reader.start();

            // 1. LanAuth (seq 1, cmd 2650)
            byte[] auth = Pprpc.concat(
                    Pprpc.pbBytes(2, did.getBytes(StandardCharsets.UTF_8)),
                    Pprpc.pbBytes(3, lsign.getBytes(StandardCharsets.UTF_8)));
            Pprpc.Packet r = call(1, 2650, auth, 6000);
            byte[] pt = Pprpc.decryptRpcPayload(r, Pprpc.PREKEY);
            sessionPrefix = Pprpc.firstBytes(Pprpc.fields(pt), 1);
            if (sessionPrefix == null || sessionPrefix.length != 32) throw new IOException("bad session prefix");
            reasm = new Pprpc.Reassembler(sessionPrefix);

            // 2. SyncConn (seq 2, cmd 106)
            call(2, 106, Pprpc.pbVarint(1, 1), 6000);

            // The camera sends two unsolicited ConnHB (107) requests after SyncConn;
            // at least one must be answered before VideoPlay will be processed.
            long syncDeadline = System.currentTimeMillis() + 2200;
            try {
                while (syncReplies < 2 && System.currentTimeMillis() < syncDeadline) Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted during sync");
            }
            log("sync replies answered before VideoPlay: " + syncReplies);

            // 3. VideoPlay (seq 3, cmd 2610)
            call(3, 2610, Pprpc.pbVarint(2, 30), 6000);
            videoSeen = true;
            lastFrame = System.currentTimeMillis();

            // 4. AudioPlay (seq 4, cmd 2614) - optional
            try {
                Pprpc.Packet ar = call(4, 2614, new byte[0], 6000);
                byte[] ap = Pprpc.decryptRpcPayload(ar, Pprpc.PREKEY);
                List<Pprpc.Field> fs = Pprpc.fields(ap);
                Long fmt = Pprpc.firstLong(fs, 5), rate = Pprpc.firstLong(fs, 6);
                if (fmt != null && fmt == Pprpc.G711_ALAW_FORMAT && rate != null && rate == 8000) {
                    audioOn = true;
                    log("audio stream started (AudioPlay 2614)");
                } else {
                    log("audio unsupported fmt=" + fmt + " rate=" + rate);
                }
            } catch (Exception e) {
                log("audio start failed: " + e);
                audioOn = false;
            }

            long now = System.currentTimeMillis();
            lastActivity = now;
            nextHb = now + HEARTBEAT_MS;
            handshakeDone = true;
        }

        Pprpc.Packet call(int sequence, int cmd, byte[] payload, long timeoutMs) throws IOException {
            Pending p = new Pending();
            long key = key(cmd, sequence);
            synchronized (pending) { pending.put(key, p); }
            try {
                write(Pprpc.packRpc(sequence, cmd, payload, Pprpc.PREKEY, Pprpc.RPC_REQUEST, 0));
            } catch (IOException e) {
                synchronized (pending) { pending.remove(key); }
                throw e;
            }
            boolean done;
            try {
                done = p.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                done = false;
            }
            synchronized (pending) { pending.remove(key); }
            if (!done) {
                Throwable re = readError;
                if (re != null) throw new IOException("camera closed: " + re);
                throw new IOException("camera did not answer command " + cmd);
            }
            if (p.pkt == null) throw new IOException("camera closed: " + (p.error == null ? "?" : p.error));
            if (p.pkt.code != 0) throw new IOException("command " + cmd + " returned code " + p.pkt.code);
            return p.pkt;
        }

        Pprpc.Packet sendControl(int cmd, byte[] payload, long timeoutMs) throws IOException {
            if (!isOpen()) throw new IOException("camera not connected");
            int s;
            synchronized (this) { s = nextSeq++; }
            return call(s, cmd, payload, timeoutMs);
        }

        void write(byte[] data) throws IOException {
            synchronized (out) {
                out.write(data);
                out.flush();
            }
        }

        void readLoop() {
            byte[] tmp = new byte[65536];
            try {
                while (open && running) {
                    long now = System.currentTimeMillis();
                    if (handshakeDone && now >= nextHb) {
                        int s;
                        synchronized (this) { s = nextSeq++; }
                        ByteArrayOutputStream pl = new ByteArrayOutputStream();
                        pl.write(Pprpc.pbVarint(1, now));
                        if (latestAvSeq >= 0) pl.write(Pprpc.pbVarint(4, latestAvSeq));
                        write(Pprpc.packRpc(s, 107, pl.toByteArray(), Pprpc.PREKEY, Pprpc.RPC_REQUEST, 0));
                        nextHb = now + HEARTBEAT_MS;
                    }
                    int n = 0;
                    try {
                        n = in.read(tmp);
                    } catch (SocketTimeoutException te) {
                        n = 0;
                    }
                    if (n < 0) throw new IOException("camera closed the connection");
                    if (n > 0) {
                        byte[] merged = new byte[buf.length + n];
                        System.arraycopy(buf, 0, merged, 0, buf.length);
                        System.arraycopy(tmp, 0, merged, buf.length, n);
                        Pprpc.ParseResult pr = Pprpc.parseStream(merged);
                        buf = pr.remainder;
                        for (Pprpc.Packet p : pr.packets) handlePacket(p);
                    }
                    now = System.currentTimeMillis();
                    if (handshakeDone && videoSeen && now - lastFrame > FRAME_TIMEOUT_MS) {
                        throw new IOException("no video frame for " + FRAME_TIMEOUT_MS + " ms");
                    }
                    if (handshakeDone && now - lastActivity > FRAME_TIMEOUT_MS + 5000) {
                        throw new IOException("camera silent too long");
                    }
                }
            } catch (Throwable e) {
                readError = e;
                if (open) log("reader stopped: " + e);
            } finally {
                open = false;
                failAll(new IOException("camera stream stopped"));
                try { if (sock != null) sock.close(); } catch (IOException ignored) {}
            }
        }

        void handlePacket(Pprpc.Packet p) throws IOException {
            lastActivity = System.currentTimeMillis();
            if (p.isAv) {
                if (p.mediaFormat == Pprpc.G711_ALAW_FORMAT) {
                    byte[] pl = p.payload;
                    if (p.avEncType == 0 && p.channel == 0 && pl != null && pl.length >= 2
                            && pl[0] == 1 && pl[1] == 0) {
                        onAlaw(Arrays.copyOfRange(pl, 2, pl.length));
                    }
                    return;
                }
                if (p.seq > latestAvSeq) latestAvSeq = p.seq;
                if (p.mediaFormat == Pprpc.MJPEG_FORMAT) {
                    byte[] frame = reasm.push(p);
                    if (frame != null) {
                        lastFrame = System.currentTimeMillis();
                        onFrame(frame);
                    }
                }
                return;
            }
            if (p.rpcType == Pprpc.RPC_RESPONSE) {
                Pending pend;
                synchronized (pending) { pend = pending.get(key(p.cmd, p.seq)); }
                if (pend != null) {
                    pend.pkt = p;
                    pend.latch.countDown();
                }
                return;
            }
            if (p.cmd == 107) {
                // camera-initiated time sync request: answer immediately
                byte[] req = Pprpc.decryptRpcPayload(p, Pprpc.PREKEY);
                Long reqTs = Pprpc.firstLong(Pprpc.fields(req), 1);
                long now = System.currentTimeMillis();
                byte[] resp = Pprpc.concat(
                        Pprpc.pbVarint(1, reqTs == null ? 0 : reqTs),
                        Pprpc.pbVarint(2, -30),
                        Pprpc.pbVarint(3, now));
                write(Pprpc.packRpc((int) p.seq, 107, resp, Pprpc.PREKEY, Pprpc.RPC_RESPONSE, 0));
                syncReplies++;
            }
        }

        void awaitClose() {
            try { reader.join(); } catch (InterruptedException ignored) {}
            Throwable e = readError;
            if (e != null) throw new RuntimeException(e.toString());
        }

        void close() {
            open = false;
            try { if (sock != null) sock.close(); } catch (IOException ignored) {}
            failAll(new IOException("camera connection closed"));
        }

        void failAll(IOException err) {
            synchronized (pending) {
                for (Pending p : pending.values()) {
                    p.error = err;
                    p.latch.countDown();
                }
                pending.clear();
            }
        }
    }

    private static final class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile Pprpc.Packet pkt;
        volatile Throwable error;
    }

    private static long key(int cmd, long seq) {
        return (((long) cmd) << 40) | (seq & 0xFFFFFFFFFFL);
    }
}
