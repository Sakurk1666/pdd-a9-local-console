package com.a9.console;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Public storage for recordings and snapshots.
 *
 * Android 10+ blocks direct writes into Download/, so files are inserted through
 * MediaStore into Download/A9Console/ (visible in Files / Downloads and over USB).
 * Android 8-9 falls back to the public Download directory with WRITE_EXTERNAL_STORAGE.
 */
final class PublicStore {
    static final String ALBUM = "A9Console";
    static final String DISPLAY_DIR = "Download/" + ALBUM;
    static final String REL_PATH = Environment.DIRECTORY_DOWNLOADS + "/" + ALBUM + "/";

    private PublicStore() {}

    static final class Item {
        String name;
        long size;
        Uri uri;
        File file;
    }

    static boolean mediaStore() {
        return Build.VERSION.SDK_INT >= 29;
    }

    static File legacyDir() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), ALBUM);
    }

    /** Create a new pending file and return its Uri (content:// on Android 10+, file:// on older). */
    static Uri create(Context ctx, String name, String mime) throws IOException {
        if (mediaStore()) {
            Uri uri = insert(ctx, name, mime);
            if (uri == null) uri = insert(ctx, name, "application/octet-stream");
            if (uri == null) throw new IOException("MediaStore insert failed for " + name);
            return uri;
        }
        File dir = legacyDir();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        return Uri.fromFile(new File(dir, name));
    }

    private static Uri insert(Context ctx, String name, String mime) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, mime);
        v.put(MediaStore.Downloads.RELATIVE_PATH, REL_PATH);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        try {
            return ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        } catch (Exception e) {
            CameraClient.log("MediaStore insert failed: " + e);
            return null;
        }
    }

    static OutputStream openOut(Context ctx, Uri uri) throws IOException {
        if (uri == null) throw new IOException("null uri");
        if (!"file".equals(uri.getScheme())) {
            OutputStream os = ctx.getContentResolver().openOutputStream(uri, "w");
            if (os == null) throw new IOException("openOutputStream returned null");
            return os;
        }
        return new FileOutputStream(uri.getPath());
    }

    static InputStream openIn(Context ctx, Item it) throws IOException {
        if (it == null) throw new IOException("null item");
        if (it.uri != null && !"file".equals(it.uri.getScheme())) {
            InputStream is = ctx.getContentResolver().openInputStream(it.uri);
            if (is == null) throw new IOException("openInputStream returned null");
            return is;
        }
        File f = it.file != null ? it.file : new File(legacyDir(), it.name);
        return new FileInputStream(f);
    }

    /** Publish a pending file so it becomes visible to other apps. */
    static void finish(Context ctx, Uri uri) {
        if (uri == null || "file".equals(uri.getScheme())) return;
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.IS_PENDING, 0);
        try {
            ctx.getContentResolver().update(uri, v, null, null);
        } catch (Exception e) {
            CameraClient.log("MediaStore finish failed: " + e);
        }
    }

    static Item copyBytes(Context ctx, String name, byte[] data, String mime) throws IOException {
        Uri uri = create(ctx, name, mime);
        OutputStream os = openOut(ctx, uri);
        try {
            os.write(data);
        } finally {
            try { os.close(); } catch (IOException ignored) {}
        }
        finish(ctx, uri);
        Item it = new Item();
        it.name = name;
        it.size = data.length;
        it.uri = uri;
        if ("file".equals(uri.getScheme())) it.file = new File(uri.getPath());
        return it;
    }

    static Item copyFile(Context ctx, File src, String name, String mime) throws IOException {
        Uri uri = create(ctx, name, mime);
        try (InputStream is = new FileInputStream(src); OutputStream os = openOut(ctx, uri)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        finish(ctx, uri);
        Item it = new Item();
        it.name = name;
        it.size = src.length();
        it.uri = uri;
        if ("file".equals(uri.getScheme())) it.file = new File(uri.getPath());
        return it;
    }

    static Item find(Context ctx, String name) {
        if (name == null || name.isEmpty()) return null;
        if (!mediaStore()) {
            File f = new File(legacyDir(), name);
            if (!f.isFile()) return null;
            Item it = new Item();
            it.name = name;
            it.size = f.length();
            it.file = f;
            it.uri = Uri.fromFile(f);
            return it;
        }
        String[] proj = {MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE};
        String sel = MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
        try (Cursor c = ctx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel,
                new String[]{name, REL_PATH + "%"}, null)) {
            if (c != null && c.moveToFirst()) {
                Item it = new Item();
                it.name = name;
                it.size = c.isNull(2) ? 0 : c.getLong(2);
                long id = c.getLong(0);
                it.uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                return it;
            }
        } catch (Exception e) {
            CameraClient.log("MediaStore find failed: " + e);
        }
        return null;
    }

    static boolean delete(Context ctx, String name) {
        if (name == null || name.isEmpty()) return false;
        if (!mediaStore()) {
            return new File(legacyDir(), name).delete();
        }
        Item it = find(ctx, name);
        if (it == null || it.uri == null) return false;
        try {
            return ctx.getContentResolver().delete(it.uri, null, null) > 0;
        } catch (Exception e) {
            CameraClient.log("MediaStore delete failed: " + e);
            return false;
        }
    }

    static List<Item> list(Context ctx, String prefix, String suffix, int limit) {
        List<Item> out = new ArrayList<>();
        if (!mediaStore()) {
            File[] files = legacyDir().listFiles();
            if (files != null) {
                List<File> fs = new ArrayList<>();
                for (File f : files) if (f.isFile()) fs.add(f);
                fs.sort((a, b) -> b.getName().compareTo(a.getName()));
                for (File f : fs) {
                    if (out.size() >= limit) break;
                    if (prefix != null && !f.getName().startsWith(prefix)) continue;
                    if (suffix != null && !f.getName().endsWith(suffix)) continue;
                    Item it = new Item();
                    it.name = f.getName();
                    it.size = f.length();
                    it.file = f;
                    it.uri = Uri.fromFile(f);
                    out.add(it);
                }
            }
            return out;
        }
        String[] proj = {MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE};
        String sel = MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
        String sort = MediaStore.Downloads.DATE_ADDED + " DESC";
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel, new String[]{REL_PATH + "%"}, sort)) {
            if (c != null) {
                while (c.moveToNext() && out.size() < limit) {
                    String name = c.getString(1);
                    if (name == null) continue;
                    if (prefix != null && !name.startsWith(prefix)) continue;
                    if (suffix != null && !name.endsWith(suffix)) continue;
                    Item it = new Item();
                    it.name = name;
                    it.size = c.isNull(2) ? 0 : c.getLong(2);
                    long id = c.getLong(0);
                    it.uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                    out.add(it);
                }
            }
        } catch (Exception e) {
            CameraClient.log("MediaStore list failed: " + e);
        }
        return out;
    }
}
