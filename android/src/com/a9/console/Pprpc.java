package com.a9.console;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** PPRPC wire format, protobuf helpers and AES helpers (ported from the Python bridge). */
final class Pprpc {
    static final byte[] PREKEY = "A2r0i1m1a2M0a1x6toriQue".getBytes(StandardCharsets.UTF_8);
    static final int RPC_REQUEST = 0;
    static final int RPC_RESPONSE = 1;
    static final int AES_256_CBC = 3;
    static final int MJPEG_FORMAT = 4;
    static final int G711_ALAW_FORMAT = 21;

    private Pprpc() {}

    // ---------------- protobuf ----------------
    static final class Field {
        final int no;
        final long num;
        final byte[] bytes;
        Field(int no, long num, byte[] bytes) { this.no = no; this.num = num; this.bytes = bytes; }
        boolean isBytes() { return bytes != null; }
    }

    static byte[] varint(long v) {
        byte[] tmp = new byte[10];
        int n = 0;
        while ((v & ~0x7FL) != 0) {
            tmp[n++] = (byte) (((int) v & 0x7F) | 0x80);
            v >>>= 7;
        }
        tmp[n++] = (byte) v;
        return Arrays.copyOf(tmp, n);
    }

    static void writeVarint(ByteArrayOutputStream out, long v) {
        out.write(varint(v), 0, varint(v).length);
    }

    static byte[] pbVarint(int field, long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, ((long) field) << 3);
        writeVarint(out, value);
        return out.toByteArray();
    }

    static byte[] pbBytes(int field, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, (((long) field) << 3) | 2);
        writeVarint(out, value.length);
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int off = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, off, p.length); off += p.length; }
        return out;
    }

    /** Decode varint; throws IOException("truncated") when out of data and "varint too long" otherwise. */
    static long readVarint(byte[] d, int[] pos, int maxBytes) throws IOException {
        long v = 0;
        int p = pos[0];
        for (int i = 0; i < maxBytes; i++) {
            if (p >= d.length) throw new IOException("truncated");
            int b = d[p++] & 0xFF;
            v |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) { pos[0] = p; return v; }
        }
        throw new IOException("varint too large");
    }

    static long readVarint(byte[] d, int[] pos) throws IOException {
        return readVarint(d, pos, 10);
    }

    /** Parse protobuf fields (wire types 0 and 2 only, stops at anything else like the Python code). */
    static List<Field> fields(byte[] data) {
        List<Field> out = new ArrayList<>();
        int[] p = {0};
        try {
            while (p[0] < data.length) {
                long tag = readVarint(data, p);
                int no = (int) (tag >> 3);
                int wt = (int) (tag & 7);
                if (wt == 0) {
                    out.add(new Field(no, readVarint(data, p), null));
                } else if (wt == 2) {
                    long len = readVarint(data, p);
                    if (len < 0 || p[0] + len > data.length) break;
                    byte[] v = Arrays.copyOfRange(data, p[0], p[0] + (int) len);
                    p[0] += (int) len;
                    out.add(new Field(no, 0, v));
                } else {
                    break;
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    static byte[] firstBytes(List<Field> fs, int no) {
        for (Field f : fs) if (f.no == no && f.bytes != null) return f.bytes;
        return null;
    }

    static Long firstLong(List<Field> fs, int no) {
        for (Field f : fs) if (f.no == no && f.bytes == null) return f.num;
        return null;
    }

    // ---------------- crypto ----------------
    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    static byte[] md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return hex(md.digest(data)).getBytes(StandardCharsets.US_ASCII);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static byte[] deriveRpcKey(byte[] prefix, long sequence, int commandId, int rpcType) {
        String suffix = ",ID:" + commandId + "-SEQ:" + sequence + "-RPC:" + rpcType;
        return md5Hex(concat(prefix, suffix.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] deriveAvKey(byte[] prefix, long sequence, long timestamp, long channel) {
        String suffix = ",AVSeq:" + sequence + "-TT:" + timestamp + "-AVChannel:" + channel;
        return md5Hex(concat(prefix, suffix.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] crypt(int mode, byte[] data, byte[] key, int ivOffset, String padding) throws IOException {
        try {
            Cipher c = Cipher.getInstance(padding);
            c.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(key, ivOffset, 16));
            return c.doFinal(data);
        } catch (Exception e) {
            throw new IOException("AES failed: " + e, e);
        }
    }

    static byte[] aesEncryptPadded(byte[] data, byte[] key) throws IOException {
        return crypt(Cipher.ENCRYPT_MODE, data, key, 0, "AES/CBC/PKCS5Padding");
    }

    static byte[] aesDecryptPadded(byte[] data, byte[] key) throws IOException {
        return crypt(Cipher.DECRYPT_MODE, data, key, 0, "AES/CBC/PKCS5Padding");
    }

    static byte[] aesDecryptUnpadded(byte[] data, byte[] key) throws IOException {
        return crypt(Cipher.DECRYPT_MODE, data, key, 16, "AES/CBC/NoPadding");
    }

    // ---------------- packets ----------------
    static final class Packet {
        int type, flag;
        // RPC
        boolean isAv;
        long seq;
        int cmd;
        int encType;
        int rpcType;
        int code;
        byte[] payload;
        // AV
        boolean keyFrame;
        int mediaFormat;
        int avEncType;
        long channel;
        long timestamp;
        long encLength;
    }

    static byte[] packRpc(int sequence, int commandId, byte[] plaintext, byte[] prefix, int rpcType, int responseCode) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarint(body, sequence);
        writeVarint(body, commandId);
        body.write(((AES_256_CBC << 2) | rpcType) & 0xFF);
        if (rpcType == RPC_RESPONSE) writeVarint(body, responseCode);
        if (plaintext != null && plaintext.length > 0) {
            byte[] key = deriveRpcKey(prefix, sequence, commandId, rpcType);
            byte[] ct = aesEncryptPadded(plaintext, key);
            body.write(ct, 0, ct.length);
        }
        byte[] b = body.toByteArray();
        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        pkt.write(0x48);
        writeVarint(pkt, b.length);
        pkt.write(b, 0, b.length);
        return pkt.toByteArray();
    }

    static byte[] decryptRpcPayload(Packet p, byte[] prefix) throws IOException {
        if (p.payload == null || p.payload.length == 0) return new byte[0];
        if (p.encType != AES_256_CBC) throw new IOException("unsupported RPC encryption " + p.encType);
        byte[] key = deriveRpcKey(prefix, p.seq, p.cmd, p.rpcType);
        return aesDecryptPadded(p.payload, key);
    }

    static final class ParseResult {
        final List<Packet> packets;
        final byte[] remainder;
        ParseResult(List<Packet> packets, byte[] remainder) { this.packets = packets; this.remainder = remainder; }
    }

    /** Parse all complete packets in a TCP stream buffer. */
    static ParseResult parseStream(byte[] data) throws IOException {
        List<Packet> out = new ArrayList<>();
        int off = 0;
        while (off < data.length) {
            int start = off;
            if (data.length - off < 2) break;
            int tf = data[off] & 0xFF;
            int type = tf >> 4, flag = tf & 0x0F;
            if (type < 3 || type > 8 || (flag != 8 && flag != 9 && flag != 10)) {
                throw new IOException("unsupported packet header 0x" + Integer.toHexString(tf));
            }
            off++;
            int[] p = {off};
            long len;
            try {
                len = readVarint(data, p, 4);
            } catch (IOException e) {
                if (e.getMessage().equals("truncated")) { off = start; break; }
                throw e;
            }
            off = p[0];
            if (len < 0 || len > 20_000_000L) throw new IOException("bad packet length " + len);
            int end = off + (int) len;
            if (end > data.length) { off = start; break; }
            out.add(parseBody(type, flag, data, off, (int) len));
            off = end;
        }
        return new ParseResult(out, Arrays.copyOfRange(data, off, data.length));
    }

    private static Packet parseBody(int type, int flag, byte[] d, int off, int len) throws IOException {
        Packet p = new Packet();
        p.type = type;
        p.flag = flag;
        int end = off + len;
        int[] pos = {off};
        if (type == 4 || type == 5) {
            p.seq = readVarint(d, pos, 4);
            p.cmd = (int) readVarint(d, pos, 4);
            if (pos[0] >= end) throw new IOException("RPC missing flags");
            int fl = d[pos[0]++] & 0xFF;
            p.encType = fl >> 2;
            p.rpcType = fl & 3;
            if (p.rpcType != 0 && p.rpcType != 1) throw new IOException("bad RPC type " + p.rpcType);
            if (p.rpcType == 1) p.code = (int) readVarint(d, pos, 4);
            p.payload = Arrays.copyOfRange(d, pos[0], end);
        } else if (type == 6) {
            p.isAv = true;
            if (pos[0] + 2 > end) throw new IOException("AV missing header");
            int fmt = d[pos[0]++] & 0xFF;
            p.keyFrame = (fmt >> 7) != 0;
            p.mediaFormat = fmt & 0x7F;
            p.avEncType = d[pos[0]++] & 0xFF;
            p.channel = readVarint(d, pos, 4);
            p.seq = readVarint(d, pos, 4);
            p.timestamp = readVarint(d, pos, 9);
            p.encLength = readVarint(d, pos, 4);
            p.payload = Arrays.copyOfRange(d, pos[0], end);
        } else {
            p.payload = Arrays.copyOfRange(d, off, end);
        }
        return p;
    }

    // ---------------- discovery ----------------
    /** UDP discovery (cmd 2600) -> [did, lsign]. */
    static String[] discover(String camIp, int port) throws IOException {
        byte[] rpc = packRpc(1, 2600, new byte[0], PREKEY, RPC_REQUEST, 0);
        byte[] dat = concat("Qp".getBytes(StandardCharsets.US_ASCII), rpc);
        Exception last = null;
        for (int attempt = 1; attempt <= 8; attempt++) {
            java.net.DatagramSocket ds = null;
            try {
                ds = new java.net.DatagramSocket(0);
                android.net.Network wn = CameraClient.wifiNetwork;
                if (wn != null) wn.bindSocket(ds);
                ds.setSoTimeout(2500);
                ds.send(new java.net.DatagramPacket(dat, dat.length, java.net.InetAddress.getByName(camIp), port));
                byte[] rx = new byte[65536];
                java.net.DatagramPacket rp = new java.net.DatagramPacket(rx, rx.length);
                ds.receive(rp);
                byte[] raw = Arrays.copyOf(rp.getData(), rp.getLength());
                if (raw.length >= 2 && raw[0] == 'Q' && raw[1] == 'p') raw = Arrays.copyOfRange(raw, 2, raw.length);
                ParseResult pr = parseStream(raw);
                for (Packet p : pr.packets) {
                    if (!p.isAv && p.cmd == 2600 && p.rpcType == RPC_RESPONSE) {
                        byte[] pt = decryptRpcPayload(p, PREKEY);
                        List<Field> fs = fields(pt);
                        byte[] did = firstBytes(fs, 1), lsign = firstBytes(fs, 8);
                        if (did != null && lsign != null) {
                            return new String[]{new String(did, StandardCharsets.UTF_8), new String(lsign, StandardCharsets.UTF_8)};
                        }
                    }
                }
                last = new IOException("unusable discovery reply");
            } catch (Exception e) {
                last = e;
            } finally {
                if (ds != null) ds.close();
            }
            try { Thread.sleep(700); } catch (InterruptedException ignored) {}
        }
        throw new IOException("discovery failed: " + (last == null ? "?" : last.toString()));
    }

    // ---------------- MJPEG reassembler ----------------
    static final class Reassembler {
        private static final int MAX_FRAME = 2_000_000;
        private static final class Buf {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            int size;
            long metaSeq = -1, metaTs, metaChannel, metaEnc;
            boolean hasMeta;
        }
        private final byte[] prefix;
        private final java.util.HashMap<Long, Buf> fragments = new java.util.HashMap<>();
        private final java.util.HashMap<Long, Integer> expected = new java.util.HashMap<>();

        Reassembler(byte[] sessionPrefix) { this.prefix = sessionPrefix; }

        private void drop(long seq) {
            fragments.remove(seq);
            expected.remove(seq);
        }

        byte[] push(Packet p) throws IOException {
            if (p.mediaFormat != MJPEG_FORMAT || p.payload == null || p.payload.length < 3) return null;
            int marker = p.payload[0] & 0xFF, idx = p.payload[1] & 0xFF, reserved = p.payload[2] & 0xFF;
            if (marker != 1 || reserved != 0) { drop(p.seq); return null; }
            long seq = p.seq;
            if (idx == 1) {
                drop(seq);
                expected.put(seq, 1);
            }
            Integer exp = expected.get(seq);
            if (exp == null) return null;
            if (idx != 0xFF && idx != exp) { drop(seq); return null; }
            Buf b = fragments.get(seq);
            if (b == null) { b = new Buf(); fragments.put(seq, b); }
            int flen = p.payload.length - 3;
            b.out.write(p.payload, 3, flen);
            b.size += flen;
            if (b.size > MAX_FRAME) { drop(seq); return null; }
            if (p.encLength > 0 && !b.hasMeta) {
                b.hasMeta = true;
                b.metaSeq = p.seq; b.metaTs = p.timestamp; b.metaChannel = p.channel; b.metaEnc = p.encLength;
            }
            if (idx != 0xFF) {
                expected.put(seq, exp + 1);
                return null;
            }
            fragments.remove(seq);
            expected.remove(seq);
            if (!b.hasMeta) return null;
            byte[] assembled = b.out.toByteArray();
            long enc = b.metaEnc;
            if (enc <= 0 || enc > assembled.length || (enc % 16) != 0) return null;
            byte[] key = deriveAvKey(prefix, b.metaSeq, b.metaTs, b.metaChannel);
            byte[] head = aesDecryptUnpadded(Arrays.copyOfRange(assembled, 0, (int) enc), key);
            byte[] frame = new byte[head.length + assembled.length - (int) enc];
            System.arraycopy(head, 0, frame, 0, head.length);
            System.arraycopy(assembled, (int) enc, frame, head.length, assembled.length - (int) enc);
            if (frame.length < 4 || (frame[0] & 0xFF) != 0xFF || (frame[1] & 0xFF) != 0xD8) return null;
            int eoi = -1;
            for (int i = 2; i + 1 < frame.length; i++) {
                if ((frame[i] & 0xFF) == 0xFF && (frame[i + 1] & 0xFF) == 0xD9) { eoi = i; break; }
            }
            if (eoi < 0) return null;
            return Arrays.copyOf(frame, eoi + 2);
        }
    }
}
