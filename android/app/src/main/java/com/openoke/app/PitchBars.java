package com.openoke.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The My Songs pitch bars, drawn natively on their own layer above the WebView.
 *
 * Drawn inside the page, anything big moving over the video made Chrome 52 recomposite the whole
 * 1080p screen every frame on this chip (46 fps -> 19 fps). A SurfaceView is blended by the system
 * instead, so the page and video keep their frame rate.
 *
 * The song's melody (melody.json, worked out on the Mac from the AI-separated vocals) scrolls right
 * to left past a "now" line at 20% of the width. The dot is the note the mics hear (any octave counts).
 * Grading happens here too: for every mic reading during a melody note, was the singer within a
 * semitone of it? The reading lags what the singer hears by about LAT seconds, so it's compared with
 * the melody LAT seconds earlier.
 */
public class PitchBars extends SurfaceView implements SurfaceHolder.Callback, Runnable {
    private static final float LAT = 0.15f, SECS = 6f, NOW_X = 0.2f, SLACK = 0.08f;
    private static final int TRAIL = 160;

    private final StemPlayer stems;
    private final ScoreRecorder scorer;
    private volatile boolean surfaceOk, wanted;
    private Thread thread;

    // melody (replaced as a whole by setMelody)
    private float[] nt = new float[0], nd = new float[0];
    private int[] nm = new int[0], seen = new int[0], hit = new int[0];
    private float lo = 48, hi = 72;
    private int idx, frames, hits;
    private long lastSeq = -1;
    private float lastPos = -1;
    // recent mic readings, in music time
    private final float[] trT = new float[TRAIL], trY = new float[TRAIL];
    private final boolean[] trOk = new boolean[TRAIL];
    private int trN, trHead;
    private float dotY = -1; private boolean dotOk; private long dotAt;

    volatile int frameMs = 33;   // ~30 fps: smooth enough, and leaves the chip's graphics time for the video
    private final Paint p = new Paint();
    private final RectF r = new RectF();

    public PitchBars(Context ctx, StemPlayer stems, ScoreRecorder scorer) {
        super(ctx);
        this.stems = stems; this.scorer = scorer;
        setZOrderMediaOverlay(true);                 // above the WebView, below nothing else of ours
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        getHolder().addCallback(this);
        p.setAntiAlias(false);
    }

    /** melody.json content; resets the grading. */
    public synchronized void setMelody(String json) {
        try {
            JSONArray a = new JSONObject(json).getJSONArray("notes");
            int n = a.length();
            nt = new float[n]; nd = new float[n]; nm = new int[n]; seen = new int[n]; hit = new int[n];
            int[] sorted = new int[n];
            for (int i = 0; i < n; i++) {
                JSONArray x = a.getJSONArray(i);
                nt[i] = (float) x.getDouble(0); nd[i] = (float) x.getDouble(1); nm[i] = x.getInt(2); sorted[i] = nm[i];
            }
            java.util.Arrays.sort(sorted);
            if (n > 0) {
                lo = sorted[(int) (n * 0.03)] - 2; hi = sorted[Math.min(n - 1, (int) (n * 0.97))] + 2;
                if (hi - lo < 12) { float mid = (hi + lo) / 2; lo = mid - 6; hi = mid + 6; }
            }
        } catch (Exception e) { nt = new float[0]; nd = new float[0]; nm = new int[0]; seen = new int[0]; hit = new int[0]; }
        idx = 0; frames = hits = 0; lastSeq = -1; lastPos = -1; trN = 0; trHead = 0; dotY = -1;
    }

    /** {"frames":n,"hits":n}: mic readings during melody notes, and how many were on pitch. */
    public synchronized String result() { return "{\"frames\":" + frames + ",\"hits\":" + hits + "}"; }

    public void start() { wanted = true; maybeRun(); }
    public void stop() { wanted = false; stopThread(); }

    @Override public void surfaceCreated(SurfaceHolder h) { surfaceOk = true; maybeRun(); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) { surfaceOk = false; stopThread(); }

    private synchronized void maybeRun() {
        if (!wanted || !surfaceOk || thread != null) return;
        thread = new Thread(this, "openoke-bars");
        thread.start();
    }
    private void stopThread() {
        Thread t;
        synchronized (this) { t = thread; thread = null; }
        if (t != null) { t.interrupt(); try { t.join(500); } catch (InterruptedException ignored) {} }
    }

    @Override public void run() {
        SurfaceHolder h = getHolder();
        while (wanted && surfaceOk && Thread.currentThread() == thread) {
            long t0 = System.nanoTime();
            Canvas c = null;
            try {
                c = h.lockCanvas();
                if (c != null) { synchronized (this) { tick(); paint(c); } }
            } catch (Exception ignored) {
            } finally { if (c != null) try { h.unlockCanvasAndPost(c); } catch (Exception ignored) {} }
            long left = frameMs - (System.nanoTime() - t0) / 1_000_000;
            if (left > 0) try { Thread.sleep(left); } catch (InterruptedException e) { return; }
        }
    }

    private int noteAt(float t) {
        int n = nt.length;
        if (n == 0) return -1;
        while (idx > 0 && nt[idx] > t) idx--;
        while (idx < n - 1 && nt[idx] + nd[idx] < t - SLACK) idx++;
        return (nt[idx] - SLACK <= t && t <= nt[idx] + nd[idx] + SLACK) ? idx : -1;
    }

    /** Takes a new mic reading if there is one (only while the music is moving). */
    private void tick() {
        float pos = stems.positionMs() / 1000f;
        boolean moving = lastPos >= 0 && pos != lastPos;
        lastPos = pos;
        long seq = scorer.liveSeq();
        if (seq == lastSeq) return;
        lastSeq = seq;
        if (!moving || !scorer.isRunning()) { dotY = -1; return; }
        float t = pos - LAT;
        double u = scorer.liveMidi();
        int i = noteAt(t);
        float y = -1; boolean ok = false;
        if (u > 0) {
            float ref = i >= 0 ? nm[i] : (trN > 0 ? trY[(trHead - 1 + TRAIL) % TRAIL] : (lo + hi) / 2);
            y = (float) (u + 12 * Math.round((ref - u) / 12.0));       // same note in the octave nearest the target
            ok = i >= 0 && Math.abs(y - nm[i]) <= 1;
            trT[trHead] = pos; trY[trHead] = y; trOk[trHead] = ok;      // drawn at music time = where the singer was
            trHead = (trHead + 1) % TRAIL; if (trN < TRAIL) trN++;
        }
        if (i >= 0) { seen[i]++; frames++; if (ok) { hit[i]++; hits++; } }
        dotY = y; dotOk = ok; dotAt = System.currentTimeMillis();
    }

    private void paint(Canvas c) {
        int W = c.getWidth(), H = c.getHeight();
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        p.setColor(0x73000000); c.drawRect(0, 0, W, H, p);
        float t = stems.positionMs() / 1000f, pps = W / SECS, x0 = W * NOW_X, pad = H * 0.04f;
        float rowH = (H - 2 * pad) / (hi - lo + 1), barH = Math.max(4, rowH * 0.95f);
        p.setColor(0x12ffffff);
        for (int m = (int) Math.ceil(lo); m <= hi; m++) if (m % 12 == 0) { float y = y(m, H, pad, rowH); c.drawRect(0, y, W, y + 1, p); }
        float tMin = t - x0 / pps, tMax = t + (W - x0) / pps;
        for (int i = 0; i < nt.length; i++) {
            if (nt[i] + nd[i] < tMin) continue;
            if (nt[i] > tMax) break;
            boolean past = nt[i] + nd[i] < t - LAT, active = !past && nt[i] <= t;
            int col = past ? (seen[i] > 0 && hit[i] * 2 >= seen[i] ? 0xffffd34f : 0x40ffffff)
                    : active ? (dotY > 0 && dotOk ? 0xffff4f8b : 0xc0ff4f8b) : 0xe6b8a2ff;
            p.setColor(col);
            float x = x0 + (nt[i] - t) * pps, y = y(nm[i], H, pad, rowH);
            c.drawRect(x, y - barH / 2, x + Math.max(2, nd[i] * pps - 1), y + barH / 2, p);
        }
        p.setColor(0x8cffffff); c.drawRect(x0 - 1, 0, x0 + 1, H, p);
        for (int k = 0; k < trN; k++) {
            int j = (trHead - 1 - k + TRAIL) % TRAIL;
            float x = x0 + (trT[j] - t) * pps;
            if (x < -4) break;
            p.setColor(trOk[j] ? 0xf078ffa0 : 0x99ffffff);
            float y = y(trY[j], H, pad, rowH);
            c.drawRect(x - 1.5f, y - 1.5f, x + 1.5f, y + 1.5f, p);
        }
        if (dotY > 0 && System.currentTimeMillis() - dotAt < 300) {
            float rad = Math.max(5, barH * 0.6f), y = y(dotY, H, pad, rowH);
            p.setAntiAlias(true); p.setColor(dotOk ? 0xff78ffa0 : 0xffffffff);
            r.set(x0 - rad, y - rad, x0 + rad, y + rad); c.drawOval(r, p); p.setAntiAlias(false);
        }
        if (frames >= 20) {   // live melody score, top right
            int pct = Math.min(100, Math.round(hits / (float) frames / 0.7f * 100));
            p.setAntiAlias(true); p.setColor(0xffffffff); p.setTextSize(H * 0.13f); p.setTextAlign(Paint.Align.RIGHT);
            c.drawText("Melody " + pct + "%", W - H * 0.06f, H * 0.17f, p); p.setAntiAlias(false);
        }
    }

    private float y(float m, int H, float pad, float rowH) { return H - pad - (m - lo + 0.5f) * rowH; }
}
