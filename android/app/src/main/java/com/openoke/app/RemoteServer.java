package com.openoke.app;

import android.content.res.AssetManager;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/**
 * Tiny HTTP server on the home network so phones can queue songs.
 *   GET /                 phone remote page (assets/remote.html)
 *   GET /api/state        now playing, queue, favourites, history, mixer
 *   GET /api/search?q=    YouTube search (shared cache + key saved on the TV)
 *   GET /api/add?id=&title=&thumb=
 *   GET /api/cmd?c=skip|pause|fav|remove&i=
 *   GET /api/mixer?name=&value=
 *   GET /api/volume?value=0..100 | ?step=1|-1
 * My Songs (songs stored on the box):
 *   PUT /api/lib/put?song=<id>&name=<file>   upload one file of a song (meta.json last = finished)
 *   GET /api/lib/list | /api/lib/storage | /api/lib/delete?song=
 *   GET /api/lib/play?song=[&queue=1]  |  /api/lib/cmd?c=pause|restart|stop|next|unqueue(i)|qtop(i)|vocals|lyrics|resync|nudge(ms)|autosync|bars&v=
 *   GET /lib/<id>/<file>     a song's files (thumbnails for the phone; supports Range)
 * Anyone on the same Wi-Fi can use it; it is not reachable from the internet.
 */
public class RemoteServer {
    public interface Host {
        void runJs(String js);   // run JavaScript in the TV page (on the UI thread)
        String pageState();      // latest state the TV page published
        String apiKey();
        Mixer mixer();
        SearchService searcher();
        Library library();
        int volume();                        // overall volume 0..100
        int setVolume(int pct, int step);    // set % (step 0) or move by steps; returns new %
    }

    private static final String TAG = "OpenOkeRemote";
    private final AssetManager assets;
    private final Host host;
    private ServerSocket server;
    private int port;

    public RemoteServer(AssetManager assets, Host host) { this.assets = assets; this.host = host; }

    public int start() {
        for (int p : new int[]{8080, 8081, 8090}) {
            try { server = new ServerSocket(p); port = p; break; } catch (Exception e) { Log.w(TAG, "port " + p + " busy"); }
        }
        if (server == null) return -1;
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    final Socket s = server.accept();
                    new Thread(() -> handle(s)).start();
                } catch (Exception e) { if (!server.isClosed()) Log.w(TAG, "accept", e); }
            }
        }, "openoke-remote");
        t.setDaemon(true);
        t.start();
        return port;
    }

    public void stop() { try { if (server != null) server.close(); } catch (Exception ignored) {} }

    public int port() { return port; }

    /** http://<LAN IP>:<port>/ or null if the box has no network. */
    public String url() {
        String ip = lanIp();
        return ip == null || port <= 0 ? null : "http://" + ip + ":" + port + "/";
    }

    private static String lanIp() {
        try {
            String fallback = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        String n = ni.getName();
                        if (n.startsWith("eth") || n.startsWith("wlan")) return a.getHostAddress();
                        if (fallback == null) fallback = a.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch (Exception e) { return null; }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            // read the request line and headers byte by byte, so an upload's body is left intact on the stream
            InputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            String line = readLine(in);
            if (line == null) { s.close(); return; }
            Map<String, String> headers = new HashMap<>();
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
                int c = h.indexOf(':');
                if (c > 0) headers.put(h.substring(0, c).trim().toLowerCase(), h.substring(c + 1).trim());
            }
            String[] parts = line.split(" ");
            String method = parts[0];
            String target = parts.length > 1 ? parts[1] : "/";
            String path = target, query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) { path = target.substring(0, qi); query = target.substring(qi + 1); }
            Map<String, String> q = parseQuery(query);
            OutputStream out = s.getOutputStream();
            if (path.startsWith("/lib/")) { serveLibFile(out, path, headers.get("range"), method); out.flush(); return; }
            switch (path) {
                case "/": case "/remote": case "/index.html":
                    send(out, 200, "text/html; charset=utf-8", readAsset("remote.html")); break;
                case "/api/state": {
                    JSONObject st = new JSONObject(host.pageState() == null ? "{}" : host.pageState());
                    st.put("mixer", new JSONObject(host.mixer().state()));
                    st.put("volume", host.volume());
                    st.put("hasKey", host.apiKey() != null && !host.apiKey().isEmpty());
                    st.put("quotaUsed", host.searcher().usedToday()).put("quotaLimit", SearchService.DAILY_LIMIT);
                    json(out, st.toString()); break;
                }
                case "/api/search": {
                    String term = q.get("q");
                    if (term != null && !term.trim().isEmpty()) host.runJs("OpenOke.noteSearch(" + JSONObject.quote(term.trim()) + ")");
                    json(out, host.searcher().search(term)); break;
                }
                case "/api/add": {
                    JSONObject v = new JSONObject();
                    v.put("id", q.get("id")); v.put("title", q.get("title")); v.put("thumb", q.get("thumb"));
                    v.put("by", q.containsKey("by") ? q.get("by") : "phone");
                    host.runJs("OpenOke.remoteAdd(" + v + ")");
                    json(out, "{\"ok\":true}"); break;
                }
                case "/api/cmd": {
                    String c = q.get("c"); if (c == null) c = "";
                    int i = 0; try { i = Integer.parseInt(q.get("i")); } catch (Exception ignored) {}
                    host.runJs("OpenOke.remoteCmd(" + JSONObject.quote(c) + "," + i + ")");
                    json(out, "{\"ok\":true}"); break;
                }
                case "/api/volume": {   // ?value=0..100 or ?step=+1/-1
                    int v = -1, step = 0;
                    try { v = Integer.parseInt(q.get("value")); } catch (Exception ignored) {}
                    try { step = Integer.parseInt(q.get("step")); } catch (Exception ignored) {}
                    int now = (v < 0 && step == 0) ? host.volume() : host.setVolume(Math.max(0, Math.min(100, v)), step);
                    json(out, "{\"volume\":" + now + "}"); break;
                }
                case "/api/mixer": {
                    int v = 0; try { v = Integer.parseInt(q.get("value")); } catch (Exception ignored) {}
                    host.mixer().apply(q.get("name") == null ? "" : q.get("name"), v);
                    host.runJs("OpenOke.refreshMixer && OpenOke.refreshMixer()");
                    json(out, host.mixer().state()); break;
                }
                case "/api/lib/put": {
                    if (!"PUT".equals(method) && !"POST".equals(method)) { send(out, 405, "text/plain", "use PUT".getBytes(StandardCharsets.UTF_8)); break; }
                    s.setSoTimeout(60000);
                    json(out, receiveUpload(in, q.get("song"), q.get("name"), headers.get("content-length")));
                    break;
                }
                case "/api/lib/list": json(out, host.library().listJson()); break;
                case "/api/lib/storage": json(out, host.library().storageJson()); break;
                case "/api/lib/delete": {
                    boolean ok = host.library().delete(q.get("song"));
                    host.runJs("OpenOke.libChanged && OpenOke.libChanged()");
                    json(out, "{\"ok\":" + ok + "}"); break;
                }
                case "/api/lib/play": {
                    String id = q.get("song");
                    boolean queue = "1".equals(q.get("queue"));   // queue=1: add to My Songs' up-next list instead of playing now
                    if (Library.validId(id)) host.runJs("OpenOke.libPlayId && OpenOke.libPlayId(" + JSONObject.quote(id) + (queue ? ",true" : "") + ")");
                    json(out, "{\"ok\":true}"); break;
                }
                case "/api/lib/cmd": {
                    String c = q.get("c"); if (c == null) c = "";
                    int v = 0; try { v = Integer.parseInt(q.get("v")); } catch (Exception ignored) {}
                    host.runJs("OpenOke.libCmd && OpenOke.libCmd(" + JSONObject.quote(c) + "," + v + ")");
                    json(out, "{\"ok\":true}"); break;
                }
                default: send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
        } catch (Exception e) {
            Log.w(TAG, "request failed", e);
        } finally { try { s.close(); } catch (Exception ignored) {} }
    }

    /** Reads one header line (up to CRLF) as ASCII/UTF-8; null at end of stream. */
    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Saves an uploaded song file (written to .part first, so a broken upload never looks finished). */
    private String receiveUpload(InputStream in, String id, String name, String lenHeader) throws Exception {
        if (!Library.validId(id) || !Library.validName(name)) return "{\"ok\":false,\"error\":\"bad song id or file name\"}";
        long len;
        try { len = Long.parseLong(lenHeader); } catch (Exception e) { return "{\"ok\":false,\"error\":\"Content-Length required\"}"; }
        File dir = host.library().uploadDir(id);
        if (dir == null) return "{\"ok\":false,\"error\":\"no storage available\"}";
        if (host.library().freeFor(dir) < len + 50L * 1048576) return "{\"ok\":false,\"error\":\"not enough space on the box\"}";
        File part = new File(dir, name + ".part"), dest = new File(dir, name);
        long got = 0;
        try (OutputStream fo = new FileOutputStream(part)) {
            byte[] buf = new byte[65536];
            while (got < len) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, len - got));
                if (n < 0) break;
                fo.write(buf, 0, n);
                got += n;
            }
        }
        if (got != len) { //noinspection ResultOfMethodCallIgnored
            part.delete(); return "{\"ok\":false,\"error\":\"upload cut off at " + got + " of " + len + " bytes\"}"; }
        //noinspection ResultOfMethodCallIgnored
        dest.delete();
        if (!part.renameTo(dest)) return "{\"ok\":false,\"error\":\"could not save the file\"}";
        Log.i(TAG, "saved " + id + "/" + name + " (" + len + " bytes)");
        if (name.equals("meta.json")) host.runJs("OpenOke.libChanged && OpenOke.libChanged()");
        return "{\"ok\":true,\"bytes\":" + len + "}";
    }

    /** GET /lib/<id>/<file>, with Range support so video can seek. */
    private void serveLibFile(OutputStream out, String path, String rangeHeader, String method) throws Exception {
        String[] seg = path.split("/");   // "", "lib", id, file
        File f = seg.length == 4 ? host.library().file(URLDecoder.decode(seg[2], "UTF-8"), URLDecoder.decode(seg[3], "UTF-8")) : null;
        if (f == null) { send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8)); return; }
        Library.Range r = Library.Range.parse(rangeHeader, f.length());
        if (r == null) {
            out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + f.length() + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            return;
        }
        String head = "HTTP/1.1 " + (r.partial ? "206 Partial Content" : "200 OK") + "\r\n"
                + "Content-Type: " + Library.mime(f.getName()) + "\r\nContent-Length: " + r.length()
                + "\r\nAccept-Ranges: bytes\r\n"
                + (r.partial ? "Content-Range: bytes " + r.start + "-" + r.end + "/" + r.total + "\r\n" : "")
                + "Cache-Control: max-age=3600\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        if ("HEAD".equals(method)) return;
        try (InputStream is = Library.openRange(f, r)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private byte[] readAsset(String name) {
        try { return readAll(assets.open(name)); } catch (Exception e) { return ("missing " + name).getBytes(StandardCharsets.UTF_8); }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        return bo.toByteArray();
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        for (String kv : q.split("&")) {
            if (kv.isEmpty()) continue;
            int e = kv.indexOf('=');
            try {
                String k = URLDecoder.decode(e < 0 ? kv : kv.substring(0, e), "UTF-8");
                String v = e < 0 ? "" : URLDecoder.decode(kv.substring(e + 1), "UTF-8");
                m.put(k, v);
            } catch (Exception ignored) {}
        }
        return m;
    }

    private static void json(OutputStream out, String body) throws Exception {
        send(out, 200, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, int code, String type, byte[] body) throws Exception {
        String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : code == 405 ? " Method Not Allowed" : " Not Found") + "\r\n"
                + "Content-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
    }
}
