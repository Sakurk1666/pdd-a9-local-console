package com.a9.console;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Converts the camera's raw concatenated-JPEG recording into a normal H.264 MP4
 * using the phone's hardware encoder (MediaCodec) and MediaMuxer.
 */
final class Mp4Converter {
    private Mp4Converter() {}

    private static final class Sink {
        final MediaCodec enc;
        final MediaMuxer muxer;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int track = -1;
        boolean started = false;
        boolean done = false;

        Sink(MediaCodec enc, MediaMuxer muxer) {
            this.enc = enc;
            this.muxer = muxer;
        }

        void drain(boolean waitForEos) {
            int idle = 0;
            while (!done) {
                int idx = enc.dequeueOutputBuffer(info, waitForEos ? 10000 : 0);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!waitForEos) break;
                    if (++idle > 600) break; // ~6 s safety net
                    continue;
                }
                idle = 0;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!started) {
                        track = muxer.addTrack(enc.getOutputFormat());
                        muxer.start();
                        started = true;
                    }
                    continue;
                }
                if (idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
                if (idx < 0) break;
                ByteBuffer out = enc.getOutputBuffer(idx);
                if (out != null) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && started) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        muxer.writeSampleData(track, out, info);
                    }
                }
                enc.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    done = true;
                    break;
                }
                if (!waitForEos) {
                    // keep draining what is already ready
                }
            }
        }
    }

    static boolean convert(File jpegSeq, File outMp4, int fps) {
        byte[] data;
        try {
            data = readAll(jpegSeq);
        } catch (IOException e) {
            CameraClient.log("mp4: read failed " + e);
            return false;
        }
        int firstSoi = findSoi(data, 0);
        if (firstSoi < 0) { CameraClient.log("mp4: no jpeg found"); return false; }
        int firstEoi = findEoi(data, firstSoi + 2);
        if (firstEoi < 0) { CameraClient.log("mp4: truncated jpeg"); return false; }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, firstSoi, firstEoi + 2 - firstSoi, bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0 || (w & 1) != 0 || (h & 1) != 0) {
            CameraClient.log("mp4: bad dimensions " + w + "x" + h);
            return false;
        }

        MediaCodec enc = null;
        MediaMuxer muxer = null;
        Sink sink = null;
        boolean ok = false;
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 1_200_000);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            enc = MediaCodec.createEncoderByType("video/avc");
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            muxer = new MediaMuxer(outMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            sink = new Sink(enc, muxer);

            int[] argb = new int[w * h];
            int frameDurUs = Math.max(1, 1_000_000 / Math.max(1, fps));
            long ptsUs = 0;
            int frames = 0;
            int pos = 0;
            while (true) {
                int soi = findSoi(data, pos);
                if (soi < 0) break;
                int eoi = findEoi(data, soi + 2);
                if (eoi < 0) break;
                int len = eoi + 2 - soi;
                pos = eoi + 2;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap bmp = BitmapFactory.decodeByteArray(data, soi, len, opts);
                if (bmp == null) continue;
                if (bmp.getWidth() != w || bmp.getHeight() != h) { bmp.recycle(); continue; }
                bmp.getPixels(argb, 0, w, 0, 0, w, h);
                bmp.recycle();

                int inIdx = -1;
                for (int tries = 0; tries < 200 && inIdx < 0; tries++) {
                    inIdx = enc.dequeueInputBuffer(10000);
                    if (inIdx < 0) sink.drain(false);
                }
                if (inIdx < 0) throw new IOException("encoder gave no input buffer");
                Image img = enc.getInputImage(inIdx);
                if (img == null) throw new IOException("getInputImage returned null");
                fillImage(img, argb, w, h);
                enc.queueInputBuffer(inIdx, 0, w * h * 3 / 2, ptsUs, 0);
                if ((frames % 5) == 0) sink.drain(false);
                ptsUs += frameDurUs;
                frames++;
            }
            if (frames == 0) throw new IOException("no frames");
            int inIdx = -1;
            for (int tries = 0; tries < 200 && inIdx < 0; tries++) {
                inIdx = enc.dequeueInputBuffer(10000);
                if (inIdx < 0) sink.drain(false);
            }
            if (inIdx < 0) throw new IOException("encoder gave no input buffer for EOS");
            enc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            sink.drain(true);
            if (!sink.started) throw new IOException("muxer never started");
            CameraClient.log("mp4: encoded " + frames + " frames " + w + "x" + h + " -> " + outMp4.length() + " bytes");
            ok = outMp4.length() > 1024;
        } catch (Throwable t) {
            CameraClient.log("mp4: convert failed: " + t);
        } finally {
            try { if (enc != null) enc.stop(); } catch (Throwable ignored) {}
            try { if (enc != null) enc.release(); } catch (Throwable ignored) {}
            try { if (muxer != null) muxer.stop(); } catch (Throwable ignored) {}
            try { if (muxer != null) muxer.release(); } catch (Throwable ignored) {}
            if (!ok) outMp4.delete();
        }
        return ok;
    }

    private static void fillImage(Image img, int[] argb, int w, int h) throws IOException {
        Image.Plane[] planes = img.getPlanes();
        if (planes == null || planes.length < 3) throw new IOException("unexpected image planes");
        byte[] y = new byte[w * h];
        byte[] u = new byte[(w / 2) * (h / 2)];
        byte[] v = new byte[(w / 2) * (h / 2)];
        int cw = w / 2;
        for (int j = 0; j < h; j++) {
            int row = j * w;
            for (int i = 0; i < w; i++) {
                int c = argb[row + i];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                y[row + i] = (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
                if ((j & 1) == 0 && (i & 1) == 0) {
                    int ci = (j >> 1) * cw + (i >> 1);
                    u[ci] = (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                    v[ci] = (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                }
            }
        }
        putPlane(planes[0], y, w, h);
        putPlane(planes[1], u, cw, h / 2);
        putPlane(planes[2], v, cw, h / 2);
    }

    private static void putPlane(Image.Plane p, byte[] src, int w, int h) throws IOException {
        ByteBuffer buf = p.getBuffer();
        int rowStride = p.getRowStride();
        int pixStride = p.getPixelStride();
        if (pixStride == 1) {
            for (int r = 0; r < h; r++) {
                int off = r * rowStride;
                if (off + w > buf.capacity()) throw new IOException("plane buffer too small");
                buf.position(off);
                buf.put(src, r * w, w);
            }
        } else {
            for (int r = 0; r < h; r++) {
                int off = r * rowStride;
                int base = r * w;
                for (int c = 0; c < w; c++) {
                    int idx = off + c * pixStride;
                    if (idx >= buf.capacity()) throw new IOException("plane buffer too small");
                    buf.put(idx, src[base + c]);
                }
            }
        }
    }

    private static int findSoi(byte[] d, int from) {
        for (int i = Math.max(0, from); i + 1 < d.length; i++) {
            if ((d[i] & 0xFF) == 0xFF && (d[i + 1] & 0xFF) == 0xD8) return i;
        }
        return -1;
    }

    private static int findEoi(byte[] d, int from) {
        for (int i = Math.max(0, from); i + 1 < d.length; i++) {
            if ((d[i] & 0xFF) == 0xFF && (d[i + 1] & 0xFF) == 0xD9) return i;
        }
        return -1;
    }

    private static byte[] readAll(File f) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), 64 * 1024 * 1024));
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
