package com.openoke.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioManager;
import android.os.Bundle;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;
import java.io.File;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Full-screen WebView hosting web/index.html, plus:
 *  - Mixer: the box's hardware mic volume / echo / reverb (Loostone service)
 *  - RemoteServer: phone remote on the home network, with a QR code to open it
 *  - SearchService: cached YouTube search + daily quota count
 *  - ScoreRecorder: singing score from the mics
 * The Popsical mic's Back key toggles the menu; long-press Back exits.
 */
public class MainActivity extends Activity implements RemoteServer.Host {
    private WebView web;
    private final Mixer mixer = new Mixer();
    private final ScoreRecorder scorer = new ScoreRecorder();
    private SearchService searcher;
    private Library library;
    private final StemPlayer stems = new StemPlayer(() -> runJs("OpenOke.libEnded && OpenOke.libEnded()"));
    private RemoteServer remote;
    private PitchBars bars;
    private NativeVideo video;
    private volatile String pageState = "{}";
    private String qrCache, qrCacheUrl;
    private SharedPreferences prefs;
    private AudioManager audio;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("openoke", Context.MODE_PRIVATE);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        searcher = new SearchService(prefs);
        library = new Library(this);
        // Microphone access is only used for the singing score (audio is analysed live, never saved).
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        mixer.bind(this);
        remote = new RemoteServer(getAssets(), this);
        remote.start();

        // Served from an https origin so YouTube embeds get a valid referrer (file:// gets error 152/153).
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/", new WebViewAssetLoader.AssetsPathHandler(this)).build();

        // lets the Mac inspect the page over adb (USB/Wi-Fi debugging must already be allowed on the TV)
        WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // My Songs videos are fetched by Android's own media player, which can't see the page's
        // internal https address, so they come from this app's local server (http://127.0.0.1).
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        web.addJavascriptInterface(new Bridge(), "OpenOkeNative");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String path = r.getUrl().getPath();
                if ("appassets.androidplatform.net".equals(r.getUrl().getHost()) && path != null && path.startsWith("/lib/"))
                    return libResponse(path, r.getRequestHeaders());
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });
        // the pitch bars sit on their own layer above the page (see PitchBars for why)
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        // My Songs video plays natively behind the page (see NativeVideo for why); the page is see-through there
        video = new NativeVideo(this);
        video.setVisibility(View.GONE);
        root.addView(video, new FrameLayout.LayoutParams(1, 1));
        web.setBackgroundColor(Color.TRANSPARENT);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        bars = new PitchBars(this, stems, scorer);
        bars.setVisibility(View.GONE);
        root.addView(bars, new FrameLayout.LayoutParams(1, 1));
        setContentView(root);
        web.loadUrl("https://appassets.androidplatform.net/index.html");
    }

    /** My Songs files for the TV page, with Range support so the video can seek. */
    private WebResourceResponse libResponse(String path, Map<String, String> reqHeaders) {
        String[] seg = path.split("/");   // "", "lib", id, file
        File f = seg.length == 4 ? library.file(seg[2], seg[3]) : null;
        if (f == null) return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), null);
        String range = null;
        if (reqHeaders != null) for (Map.Entry<String, String> h : reqHeaders.entrySet())
            if ("range".equalsIgnoreCase(h.getKey())) range = h.getValue();
        Library.Range r = Library.Range.parse(range, f.length());
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept-Ranges", "bytes");
        headers.put("Access-Control-Allow-Origin", "*");
        if (r == null) {
            headers.put("Content-Range", "bytes */" + f.length());
            return new WebResourceResponse(Library.mime(f.getName()), null, 416, "Range Not Satisfiable", headers, null);
        }
        headers.put("Content-Length", String.valueOf(r.length()));
        if (r.partial) headers.put("Content-Range", "bytes " + r.start + "-" + r.end + "/" + r.total);
        try {
            return new WebResourceResponse(Library.mime(f.getName()), null, r.partial ? 206 : 200,
                    r.partial ? "Partial Content" : "OK", headers, Library.openRange(f, r));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 500, "Error", new HashMap<>(), null);
        }
    }

    @Override protected void onDestroy() {
        stems.stop();
        bars.stop();
        video.close();
        remote.stop();
        scorer.stop();
        mixer.unbind(this);
        super.onDestroy();
    }

    // ---- RemoteServer.Host ----
    @Override public void runJs(final String js) { runOnUiThread(() -> web.evaluateJavascript(js, null)); }
    @Override public String pageState() { return pageState; }
    @Override public String apiKey() { return prefs.getString("apiKey", ""); }
    @Override public Mixer mixer() { return mixer; }
    @Override public SearchService searcher() { return searcher; }
    @Override public Library library() { return library; }

    /** The box's overall volume (Android media volume), 0..100. */
    @Override public int volume() {
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return Math.round(audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max);
    }
    /** Set it to pct (0..100); with step != 0, move that many volume steps instead. Returns the new %. */
    @Override public int setVolume(int pct, int step) {
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int idx = step != 0 ? audio.getStreamVolume(AudioManager.STREAM_MUSIC) + step : Math.round(pct * max / 100f);
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, idx)), 0);
        int now = volume();
        runJs("OpenOke.showVolume && OpenOke.showVolume(" + now + ")");
        return now;
    }

    /** Methods the web page can call as window.OpenOkeNative.* */
    private class Bridge {
        @JavascriptInterface public String mixerState() { return mixer.state(); }
        @JavascriptInterface public void mixerSet(String name, int value) { mixer.apply(name, value); }
        @JavascriptInterface public void setApiKey(String key) { prefs.edit().putString("apiKey", key == null ? "" : key.trim()).apply(); }
        @JavascriptInterface public void publishState(String json) { if (json != null) pageState = json; }
        @JavascriptInterface public void searchAsync(final String q, final int cb) {
            new Thread(() -> runJs("OpenOke.searchDone(" + cb + "," + searcher.search(q) + ")")).start();
        }
        @JavascriptInterface public int quotaUsed() { return searcher.usedToday(); }
        @JavascriptInterface public int quotaLimit() { return SearchService.DAILY_LIMIT; }
        @JavascriptInterface public void scoreStart() { scorer.start(); }
        @JavascriptInterface public String scoreStop() { return scorer.stop(); }
        @JavascriptInterface public void scorePause(boolean p) { scorer.setPaused(p); }
        @JavascriptInterface public String scoreLive() { return scorer.live(); }
        @JavascriptInterface public boolean getAutostart() { return prefs.getBoolean(BootReceiver.KEY, true); }
        @JavascriptInterface public void setAutostart(boolean on) { prefs.edit().putBoolean(BootReceiver.KEY, on).apply(); }
        // ---- My Songs ----
        @JavascriptInterface public String libList() { return library.listJson(); }
        @JavascriptInterface public String libBase() { return "http://127.0.0.1:" + remote.port(); }
        @JavascriptInterface public String libStorage() { return library.storageJson(); }
        @JavascriptInterface public boolean libDelete(String id) { if (id != null && id.equals(stems.songId())) stems.stop(); return library.delete(id); }
        @JavascriptInterface public String libLyrics(String id) {
            File f = library.file(id, "lyrics.lrc");
            try { return f == null ? "" : Library.readText(f); } catch (Exception e) { return ""; }
        }
        @JavascriptInterface public String libMelody(String id) {
            File f = library.file(id, "melody.json");
            try { return f == null ? "" : Library.readText(f); } catch (Exception e) { return ""; }
        }
        // ---- pitch bars: the page says where (screen pixels) and with which melody; drawing and grading are native ----
        @JavascriptInterface public void barsShow(final String melodyJson, final int x, final int y, final int w, final int h) {
            bars.setMelody(melodyJson);
            runOnUiThread(() -> { placeBars(x, y, w, h); bars.setVisibility(View.VISIBLE); bars.start(); });
        }
        @JavascriptInterface public void barsRect(final int x, final int y, final int w, final int h) { runOnUiThread(() -> placeBars(x, y, w, h)); }
        @JavascriptInterface public void barsHide() { runOnUiThread(() -> { bars.stop(); bars.setVisibility(View.GONE); }); }
        @JavascriptInterface public String barsResult() { return bars.result(); }
        // ---- native My Songs video ----
        @JavascriptInterface public boolean vidOpen(String id) {
            final File f = library.file(id, "video.mp4");
            if (f == null) return false;
            runOnUiThread(() -> video.open(f)); return true;
        }
        @JavascriptInterface public void vidStage(final int x, final int y, final int w, final int h) { runOnUiThread(() -> video.setStage(x, y, w, h)); }
        @JavascriptInterface public void vidClose() { runOnUiThread(video::close); }
        @JavascriptInterface public void vidPlay() { video.play(); }
        @JavascriptInterface public void vidPause() { video.pause(); }
        @JavascriptInterface public void vidSeek(int ms) { video.seek(ms); }
        @JavascriptInterface public boolean vidReady() { return video.ready(); }
        @JavascriptInterface public boolean vidPlaying() { return video.playing(); }
        @JavascriptInterface public int vidPos() { return video.positionMs(); }
        @JavascriptInterface public void barsFps(int fps) { bars.frameMs = 1000 / Math.max(10, Math.min(60, fps)); }
        @JavascriptInterface public boolean libPlay(String id) { File d = library.find(id); return d != null && stems.play(id, d); }
        @JavascriptInterface public void libPause(boolean p) { stems.setPaused(p); }
        @JavascriptInterface public void libStop() { stems.stop(); }
        @JavascriptInterface public void libSeek(int ms) { stems.seek(ms); }
        @JavascriptInterface public int libPos() { return (int) stems.positionMs(); }
        @JavascriptInterface public String libState() { return stems.stateJson(); }
        @JavascriptInterface public void libVocals(int pct) { stems.setVocals(pct / 100f); }
        @JavascriptInterface public void libMusic(int pct) { stems.setMusic(pct / 100f); }

        @JavascriptInterface public int getVolume() { return volume(); }
        @JavascriptInterface public int setVolume(int pct) { return MainActivity.this.setVolume(pct, 0); }
        @JavascriptInterface public int stepVolume(int step) { return MainActivity.this.setVolume(0, step); }
        @JavascriptInterface public String remoteUrl() { String u = remote.url(); return u == null ? "" : u; }
        @JavascriptInterface public String remoteQr() {
            String u = remote.url();
            if (u == null) return "";
            if (!u.equals(qrCacheUrl)) { qrCache = qrDataUrl(u); qrCacheUrl = u; }
            return qrCache;
        }
    }

    private void placeBars(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x; lp.topMargin = y;
        bars.setLayoutParams(lp);
        bars.getHolder().setFixedSize(Math.max(1, w / 2), Math.max(1, h / 2));   // half resolution, scaled up by the system
    }

    private static String qrDataUrl(String text) {
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 2);
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 360, 360, hints);
            int w = m.getWidth(), h = m.getHeight();
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) px[y * w + x] = m.get(x, y) ? Color.BLACK : Color.WHITE;
            Bitmap bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bo);
            return "data:image/png;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) { return ""; }
    }

    // The Popsical mic's Back key toggles the menu instead of quitting; long-press Back exits.
    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK && e.getRepeatCount() == 0) { e.startTracking(); return true; }
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) { runJs("OpenOke.togglePause()"); return true; }
        if (code == KeyEvent.KEYCODE_MEDIA_NEXT) { runJs("OpenOke.playNext()"); return true; }
        // volume keys (remote, keyboard): change the volume and show our own on-screen bar
        if (code == KeyEvent.KEYCODE_VOLUME_UP) { setVolume(0, 1); return true; }
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) { setVolume(0, -1); return true; }
        return super.onKeyDown(code, e);
    }
    @Override public boolean onKeyLongPress(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) { finish(); return true; }
        return super.onKeyLongPress(code, e);
    }
    @Override public boolean onKeyUp(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK && e.isTracking() && !e.isCanceled()) { runJs("OpenOke.toggleSide()"); return true; }
        return super.onKeyUp(code, e);
    }
}
