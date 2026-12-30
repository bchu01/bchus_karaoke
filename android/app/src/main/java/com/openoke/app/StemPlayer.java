package com.openoke.app;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;
import org.json.JSONObject;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Plays a My Songs track: the backing music and the separated vocals, decoded side by side and
 * mixed sample-for-sample, so the vocals can be faded from off to full with no drift.
 * The audio is the clock: the TV page keeps the (silent) video in step with positionMs().
 */
public class StemPlayer {
    private static final String TAG = "OpenOkeStems";
    private static final int FRAMES = 1024;

    public interface Listener { void onEnded(); }

    private final Listener listener;
    private Thread thread;
    private volatile boolean running, paused;
    private volatile long seekReqMs = -1;
    private volatile float vocals = 0f, music = 1f;
    private volatile String songId = "";
    private volatile long durationMs;
    private volatile long baseFrames;          // position of the first frame written since the last seek
    private volatile long written;             // frames written since the last seek
    private volatile int rate = 44100;
    private volatile AudioTrack track;
    private final AudioTimestamp ts = new AudioTimestamp();

    public StemPlayer(Listener l) { listener = l; }

    /** Starts playing the song in dir from the beginning. Returns false if it can't be opened. */
    public synchronized boolean play(String id, File dir) {
        stop();
        final Dec m, v;
        try {
            m = new Dec(new File(dir, "music.m4a"));
            File vf = new File(dir, "vocals.m4a");
            v = vf.isFile() ? new Dec(vf) : null;
        } catch (Exception e) { Log.w(TAG, "can't open " + dir, e); return false; }
        songId = id;
        durationMs = m.durationUs / 1000;
        rate = m.rate;
        paused = false; seekReqMs = -1; baseFrames = 0; written = 0;
        running = true;
        thread = new Thread(() -> loop(m, v), "openoke-stems");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        return true;
    }

    public synchronized void stop() {
        running = false;
        AudioTrack t = track;
        if (t != null) try { t.pause(); t.flush(); } catch (Exception ignored) {}
        if (thread != null) { try { thread.join(1500); } catch (InterruptedException ignored) {} thread = null; }
        songId = "";
    }

    public void setPaused(boolean p) {
        paused = p;
        AudioTrack t = track;
        if (t != null) try { if (p) t.pause(); else t.play(); } catch (Exception ignored) {}
    }
    public boolean paused() { return paused; }
    public boolean active() { return running; }
    public String songId() { return songId; }
    public void seek(long ms) { seekReqMs = Math.max(0, Math.min(ms, durationMs)); }
    public void setVocals(float g) { vocals = Math.max(0, Math.min(1, g)); }
    public void setMusic(float g) { music = Math.max(0, Math.min(1, g)); }
    public long durationMs() { return durationMs; }

    /** Where the listener actually is in the song, in ms (accounts for the output delay). */
    public long positionMs() {
        AudioTrack t = track;
        if (t == null) return baseFrames * 1000L / rate;
        long played;
        try {
            if (!paused && t.getTimestamp(ts)) {
                long now = System.nanoTime();
                played = ts.framePosition + (now - ts.nanoTime) * rate / 1_000_000_000L;
            } else played = t.getPlaybackHeadPosition() & 0xffffffffL;
        } catch (Exception e) { played = 0; }
        played = Math.max(0, Math.min(played, written));
        return (baseFrames + played) * 1000L / rate;
    }

    public String stateJson() {
        try {
            return new JSONObject().put("id", songId).put("active", running).put("paused", paused)
                    .put("pos", positionMs()).put("dur", durationMs).put("vocals", Math.round(vocals * 100)).toString();
        } catch (Exception e) { return "{}"; }
    }

    private void loop(Dec m, Dec v) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, FRAMES * 4 * 4), AudioTrack.MODE_STREAM);
        track = t;
        short[] mb = new short[FRAMES * 2], vb = new short[FRAMES * 2], out = new short[FRAMES * 2];
        float[] g = { vocals, music };   // current (smoothed) vocal and music gains
        boolean ended = false;
        try {
            t.play();
            while (running) {
                long sr = seekReqMs;
                if (sr >= 0) {
                    seekReqMs = -1;
                    long us = sr * 1000;
                    m.seekUs(us); if (v != null) v.seekUs(us);
                    long at = m.sampleTimeUs();
                    t.pause(); t.flush();
                    baseFrames = (at >= 0 ? at : us) * rate / 1_000_000L;
                    written = 0;
                    if (!paused) t.play();
                    ended = false;
                }
                if (paused || ended) { Thread.sleep(15); continue; }
                int n = m.read(mb, FRAMES);
                if (n == 0) {
                    // let the last of the buffer play out, then tell the page
                    long until = System.currentTimeMillis() + 3000;
                    while (running && seekReqMs < 0 && (t.getPlaybackHeadPosition() & 0xffffffffL) < written
                            && System.currentTimeMillis() < until) Thread.sleep(20);
                    if (seekReqMs >= 0) continue;
                    ended = true;
                    if (running) listener.onEnded();
                    continue;
                }
                int nv = v != null ? v.read(vb, n) : 0;
                mix(mb, vb, out, n, nv, g, vocals, music);
                int off = 0;
                while (off < n * 2 && running && seekReqMs < 0) {
                    // non-blocking, so pause / seek / stop are never stuck behind a full buffer
                    int w = paused ? 0 : t.write(out, off, n * 2 - off, AudioTrack.WRITE_NON_BLOCKING);
                    if (w <= 0) {
                        // the track is full (>= 4096 frames queued): wait about half the time the
                        // rest of this chunk takes to drain, 5..10 ms, instead of polling every 5 ms
                        long ms = (n * 2 - off) * 250L / rate;   // shorts left / 2 ch, halved, in ms
                        Thread.sleep(Math.max(5, Math.min(10, ms)));
                        continue;
                    }
                    off += w;
                }
                written += off / 2;
            }
        } catch (Exception e) {
            Log.w(TAG, "playback failed", e);
        } finally {
            track = null;
            try { t.stop(); } catch (Exception ignored) {}
            t.release();
            m.release(); if (v != null) v.release();
            running = false;
        }
    }

    /** Once both fades are within this of their targets they snap to them (keeps output within 1 LSB). */
    private static final float SNAP = 1e-6f;

    /**
     * out = music * gm + vocals * gv for n stereo frames (vocals only for the first nv), with the gains
     * g = {gv, gm} easing toward tv / tm by 0.2% a frame so fades never click. Matches the old
     * per-sample loop bit for bit while fading and to within 1 LSB once the fades have settled,
     * where it skips the per-frame ramp (and the whole mix when it's just music at full volume).
     */
    private static void mix(short[] mb, short[] vb, short[] out, int n, int nv, float[] g, float tv, float tm) {
        float gv = g[0], gm = g[1];
        if (nv > n) nv = n;
        if (nv < 0) nv = 0;
        int ns = n * 2, nvs = nv * 2;
        if (Math.abs(tv - gv) < SNAP && Math.abs(tm - gm) < SNAP) {
            gv = tv; gm = tm;
            if (gv == 0f) nvs = 0;
            if (gm == 1f && nvs == 0) {
                System.arraycopy(mb, 0, out, 0, ns);
            } else {
                int k = 0;
                for (; k < nvs; k++) out[k] = sat(mb[k] * gm + vb[k] * gv);
                for (; k < ns; k++) out[k] = sat(mb[k] * gm + 0f);
            }
        } else {
            int i = 0;
            for (; i < nv; i++) {
                gv += (tv - gv) * 0.002f;
                gm += (tm - gm) * 0.002f;
                int k = 2 * i;
                out[k] = sat(mb[k] * gm + vb[k] * gv);
                out[k + 1] = sat(mb[k + 1] * gm + vb[k + 1] * gv);
            }
            for (; i < n; i++) {
                gv += (tv - gv) * 0.002f;
                gm += (tm - gm) * 0.002f;
                int k = 2 * i;
                out[k] = sat(mb[k] * gm + 0f);
                out[k + 1] = sat(mb[k + 1] * gm + 0f);
            }
        }
        g[0] = gv; g[1] = gm;
    }

    /** Same as (short) clamp(Math.round(s)): floor(s + 0.5) done exactly in double, no library call. */
    private static short sat(float s) {
        double x = s + 32768.5d;
        if (x < 1d) return -32768;
        if (x >= 65535d) return 32767;
        return (short) ((int) x - 32768);   // x >= 1, so the cast's truncation is floor
    }

    /** One AAC file decoded to interleaved 16-bit stereo. */
    private static final class Dec {
        final MediaExtractor ex = new MediaExtractor();
        final MediaCodec codec;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        final long durationUs;
        final int rate;
        int channels;
        boolean inEos, outEos;
        short[] buf = new short[8192];
        int pos, len;   // in shorts

        Dec(File f) throws Exception {
            ex.setDataSource(f.getPath());
            int track = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; break; }
            }
            if (track < 0) throw new IllegalArgumentException("no audio in " + f);
            ex.selectTrack(track);
            MediaFormat fmt = ex.getTrackFormat(track);
            durationUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;
            rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();
        }

        long sampleTimeUs() { return ex.getSampleTime(); }

        void seekUs(long us) {
            ex.seekTo(us, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            codec.flush();
            inEos = outEos = false;
            pos = len = 0;
        }

        /** Reads up to frames stereo frames into dst; returns how many (0 = end of song). */
        int read(short[] dst, int frames) {
            int got = 0;
            while (got < frames) {
                if (pos >= len) { if (!fill()) break; continue; }
                int ch = Math.max(1, channels);
                int avail = (len - pos) / ch;
                int take = Math.min(avail, frames - got);
                if (ch == 2) System.arraycopy(buf, pos, dst, 2 * got, 2 * take);   // already interleaved stereo
                else for (int i = 0; i < take; i++) {
                    int src = pos + i * ch;
                    short l = buf[src], r = ch >= 2 ? buf[src + 1] : l;
                    dst[2 * (got + i)] = l; dst[2 * (got + i) + 1] = r;
                }
                pos += take * ch;
                got += take;
            }
            return got;
        }

        private boolean fill() {
            while (!outEos) {
                if (!inEos) {
                    int ii = codec.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(ii);
                        int n = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (n < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                        else { codec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                int oi = codec.dequeueOutputBuffer(info, 5000);
                if (oi >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(oi);
                    int ns = info.size / 2;
                    if (ob != null && ns > 0) {
                        if (buf.length < ns) buf = new short[ns];
                        ob.position(info.offset); ob.limit(info.offset + info.size);
                        ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(buf, 0, ns);
                    }
                    codec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
                    if (ns > 0) { pos = 0; len = ns; return true; }
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    channels = codec.getOutputFormat().getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
            }
            return false;
        }

        void release() {
            try { codec.stop(); } catch (Exception ignored) {}
            codec.release();
            ex.release();
        }
    }
}
