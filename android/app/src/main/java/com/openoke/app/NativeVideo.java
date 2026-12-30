package com.openoke.app;

import android.content.Context;
import android.media.MediaPlayer;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import java.io.File;

/**
 * Plays a My Songs video on a native surface behind the (transparent) WebView.
 *
 * Profiling on the box: with the video inside the page, Chrome 52 copied every video frame into a GL texture and
 * recomposited the whole 1080p page on the Mali-450 (page 36 fps; 59 fps with the video hidden). Here the box's
 * media player draws straight to its own surface, which the system shows without the page redrawing.
 *
 * Same player underneath as before (Android MediaPlayer), so the sync rules still apply: seeks land on the next
 * keyframe and speed changes aren't supported. All calls are made on the UI thread except the cheap reads.
 */
public class NativeVideo extends SurfaceView implements SurfaceHolder.Callback {
    private static final String TAG = "OpenOkeVideo";
    private MediaPlayer mp;
    private volatile boolean prepared, surfaceOk, wantPlay;
    private File pending;
    private int vw, vh, rx, ry, rw, rh;

    public NativeVideo(Context ctx) {
        super(ctx);
        getHolder().addCallback(this);
    }

    /** Where the stage is on screen (pixels); the video is fitted inside it keeping its shape. */
    public void setStage(int x, int y, int w, int h) { rx = x; ry = y; rw = w; rh = h; layoutVideo(); }

    public void open(File f) {
        close();
        pending = f; wantPlay = true;
        setVisibility(VISIBLE);
        if (surfaceOk) start();
    }

    private void start() {
        File f = pending;
        if (f == null) return;
        pending = null;
        try {
            MediaPlayer m = new MediaPlayer();
            m.setDisplay(getHolder());
            m.setDataSource(f.getAbsolutePath());
            m.setVolume(0, 0);
            m.setOnPreparedListener(p -> { prepared = true; vw = p.getVideoWidth(); vh = p.getVideoHeight(); layoutVideo(); if (wantPlay) p.start(); });
            m.setOnVideoSizeChangedListener((p, w, h) -> { vw = w; vh = h; layoutVideo(); });
            m.setOnErrorListener((p, what, extra) -> { Log.w(TAG, "video error " + what + "/" + extra); return true; });
            mp = m;
            m.prepareAsync();
        } catch (Exception e) { Log.w(TAG, "can't open video", e); }
    }

    public void close() {
        prepared = false; pending = null; wantPlay = false;
        MediaPlayer m = mp; mp = null;
        if (m != null) try { m.release(); } catch (Exception ignored) {}
        setVisibility(GONE);
    }

    public void play() { wantPlay = true; MediaPlayer m = mp; if (m != null && prepared && !m.isPlaying()) try { m.start(); } catch (Exception ignored) {} }
    public void pause() { wantPlay = false; MediaPlayer m = mp; if (m != null && prepared && m.isPlaying()) try { m.pause(); } catch (Exception ignored) {} }
    public void seek(int ms) { MediaPlayer m = mp; if (m != null && prepared) try { m.seekTo(Math.max(0, ms)); } catch (Exception ignored) {} }

    /** Reads for the page's sync loop (called from the JS bridge thread). */
    public boolean ready() { return prepared && mp != null; }
    public boolean playing() { MediaPlayer m = mp; try { return m != null && prepared && m.isPlaying(); } catch (Exception e) { return false; } }
    public int positionMs() { MediaPlayer m = mp; try { return m != null && prepared ? m.getCurrentPosition() : 0; } catch (Exception e) { return 0; } }

    private void layoutVideo() {
        if (rw <= 0 || rh <= 0) return;
        int w = rw, h = rh;
        if (vw > 0 && vh > 0) {                                  // letterbox, like the page's <video> did
            if ((long) vw * rh > (long) vh * rw) h = Math.round(rw * (float) vh / vw);
            else w = Math.round(rh * (float) vw / vh);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = rx + (rw - w) / 2; lp.topMargin = ry + (rh - h) / 2;
        setLayoutParams(lp);
    }

    @Override public void surfaceCreated(SurfaceHolder h) { surfaceOk = true; MediaPlayer m = mp; if (m != null) m.setDisplay(h); else start(); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) { surfaceOk = false; MediaPlayer m = mp; if (m != null) try { m.setDisplay(null); } catch (Exception ignored) {} }
}
