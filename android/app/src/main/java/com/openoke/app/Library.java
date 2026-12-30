package com.openoke.app;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * "My Songs": songs stored on the box itself (or a USB drive plugged into it), so they play
 * without the internet, YouTube or the Mac. Each song is a folder:
 *
 *   songs/<id>/meta.json   title, artist, duration... (written last; a song without it isn't finished)
 *              music.m4a   the backing track (vocals removed by AI on the Mac)
 *              vocals.m4a  the vocals on their own, so they can be faded in and out
 *              video.mp4   optional picture (no sound)
 *              lyrics.lrc  optional time-synced lyrics
 *              melody.json optional sung melody (notes worked out from the vocals) for the pitch bars
 *              thumb.jpg   optional cover picture
 *
 * Folders live in the app's own storage area on every drive Android offers: internal storage and
 * any USB drive. New songs go to whichever has the most free space.
 */
public class Library {
    private static final String TAG = "OpenOkeLibrary";
    private final Context ctx;

    public Library(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    public static boolean validId(String s) { return s != null && s.matches("[A-Za-z0-9_-]{1,80}"); }
    public static boolean validName(String s) { return s != null && s.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,59}"); }

    /** The songs folder on each usable drive (internal first). */
    public File[] roots() {
        File[] dirs = ctx.getExternalFilesDirs(null);
        java.util.List<File> out = new java.util.ArrayList<>();
        for (File d : dirs) {
            if (d == null) continue;
            try { if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(d))) continue; } catch (Exception ignored) {}
            File s = new File(d, "songs");
            if (s.isDirectory() || s.mkdirs()) out.add(s);
        }
        return out.toArray(new File[0]);
    }

    private static boolean removable(File f) {
        try { return Environment.isExternalStorageRemovable(f); } catch (Exception e) { return false; }
    }

    private static long freeBytes(File f) {
        try { StatFs st = new StatFs(f.getPath()); return st.getAvailableBytes(); } catch (Exception e) { return 0; }
    }

    private static long totalBytes(File f) {
        try { StatFs st = new StatFs(f.getPath()); return st.getTotalBytes(); } catch (Exception e) { return 0; }
    }

    /** The folder of a finished or in-progress song, or null. */
    public File find(String id) {
        if (!validId(id)) return null;
        for (File r : roots()) { File d = new File(r, id); if (d.isDirectory()) return d; }
        return null;
    }

    /** A file inside a song folder, or null if it doesn't exist / the names aren't safe. */
    public File file(String id, String name) {
        if (!validName(name)) return null;
        File d = find(id);
        if (d == null) return null;
        File f = new File(d, name);
        return f.isFile() ? f : null;
    }

    /** Where an upload for this song should go: its existing folder, or a new one on the emptiest drive. */
    public File uploadDir(String id) {
        File d = find(id);
        if (d != null) return d;
        File best = null;
        for (File r : roots()) if (best == null || freeBytes(r) > freeBytes(best)) best = r;
        if (best == null) return null;
        d = new File(best, id);
        return d.isDirectory() || d.mkdirs() ? d : null;
    }

    public long freeFor(File dir) { return freeBytes(dir); }

    public boolean delete(String id) {
        File d = find(id);
        if (d == null) return false;
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) //noinspection ResultOfMethodCallIgnored
            f.delete();
        return d.delete();
    }

    /** All finished songs, newest first, as a JSON array for the TV and phone. */
    public String listJson() {
        JSONArray arr = new JSONArray();
        java.util.List<JSONObject> items = new java.util.ArrayList<>();
        for (File r : roots()) {
            File[] dirs = r.listFiles();
            if (dirs == null) continue;
            boolean usb = removable(r);
            for (File d : dirs) {
                File meta = new File(d, "meta.json");
                if (!meta.isFile() || !validId(d.getName())) continue;
                try {
                    JSONObject o = new JSONObject(readText(meta));
                    o.put("id", d.getName());
                    o.put("usb", usb);
                    o.put("hasVideo", new File(d, "video.mp4").isFile());
                    o.put("hasVocals", new File(d, "vocals.m4a").isFile());
                    o.put("hasLyrics", new File(d, "lyrics.lrc").isFile());
                    o.put("hasMelody", new File(d, "melody.json").isFile());
                    o.put("hasThumb", new File(d, "thumb.jpg").isFile());
                    long size = 0; File[] fs = d.listFiles(); if (fs != null) for (File f : fs) size += f.length();
                    o.put("mb", Math.round(size / 1048576.0));
                    if (!o.has("added")) o.put("added", meta.lastModified());
                    items.add(o);
                } catch (Exception e) { Log.w(TAG, "bad song folder " + d, e); }
            }
        }
        java.util.Collections.sort(items, (a, b) -> Long.compare(b.optLong("added"), a.optLong("added")));
        for (JSONObject o : items) arr.put(o);
        return arr.toString();
    }

    /** Free / total space on each drive, for the TV and phone. */
    public String storageJson() {
        JSONArray arr = new JSONArray();
        try {
            for (File r : roots()) {
                arr.put(new JSONObject().put("name", removable(r) ? "USB drive" : "Box storage")
                        .put("freeMb", freeBytes(r) / 1048576).put("totalMb", totalBytes(r) / 1048576));
            }
        } catch (Exception ignored) {}
        return arr.toString();
    }

    public static String readText(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 2_000_000)];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            return new String(b, 0, n, StandardCharsets.UTF_8);
        }
    }

    public static String mime(String name) {
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".m4a")) return "audio/mp4";
        if (name.endsWith(".jpg")) return "image/jpeg";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".lrc")) return "text/plain";
        return "application/octet-stream";
    }

    /** A byte range of a file, for video seeking (HTTP Range requests). */
    public static final class Range {
        public final long start, end, total;   // end inclusive
        public final boolean partial;
        Range(long s, long e, long t, boolean p) { start = s; end = e; total = t; partial = p; }
        public long length() { return end - start + 1; }

        /** Parses "bytes=a-b" (or no header = the whole file). Returns null if unsatisfiable. */
        public static Range parse(String header, long total) {
            if (header == null || !header.startsWith("bytes=")) return new Range(0, total - 1, total, false);
            try {
                String spec = header.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                long s, e;
                if (dash == 0) { long n = Long.parseLong(spec.substring(1)); s = Math.max(0, total - n); e = total - 1; }
                else {
                    s = Long.parseLong(spec.substring(0, dash));
                    String rest = spec.substring(dash + 1);
                    e = rest.isEmpty() ? total - 1 : Math.min(total - 1, Long.parseLong(rest));
                }
                if (s >= total || s > e) return null;
                return new Range(s, e, total, true);
            } catch (Exception ex) { return new Range(0, total - 1, total, false); }
        }
    }

    /** An InputStream over just [start, end] of a file. */
    public static InputStream openRange(File f, Range r) throws Exception {
        final RandomAccessFile raf = new RandomAccessFile(f, "r");
        raf.seek(r.start);
        final long[] left = {r.length()};
        return new InputStream() {
            @Override public int read() throws java.io.IOException {
                if (left[0] <= 0) return -1;
                int b = raf.read(); if (b >= 0) left[0]--; return b;
            }
            @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
                if (left[0] <= 0) return -1;
                int n = raf.read(b, off, (int) Math.min(len, left[0]));
                if (n > 0) left[0] -= n;
                return n;
            }
            @Override public int available() { return (int) Math.min(Integer.MAX_VALUE, left[0]); }
            @Override public void close() throws java.io.IOException { raf.close(); }
        };
    }
}
