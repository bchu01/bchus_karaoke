package com.openoke.app;

import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * YouTube search shared by the TV screen and phone remotes, with a quota saver:
 *  - results are cached for 7 days, so repeating a search costs nothing
 *  - counts today's real searches (each costs ~100 of the free 10,000 daily units;
 *    Google's day resets at midnight US Pacific time)
 */
public class SearchService {
    public static final int DAILY_LIMIT = 100;      // ~10,000 units / 100 per search
    private static final long TTL_MS = 7L * 24 * 3600 * 1000;
    private static final int MAX_ENTRIES = 300;
    private final SharedPreferences prefs;
    private JSONObject cache;                          // normalized query -> {t, items}

    public SearchService(SharedPreferences prefs) {
        this.prefs = prefs;
        try { cache = new JSONObject(prefs.getString("searchCache", "{}")); } catch (Exception e) { cache = new JSONObject(); }
    }

    private static String today() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("America/Los_Angeles"));
        return f.format(new Date());
    }

    public synchronized int usedToday() {
        return today().equals(prefs.getString("quotaDate", "")) ? prefs.getInt("quotaCount", 0) : 0;
    }

    private synchronized void countSearch() {
        String d = today();
        int n = d.equals(prefs.getString("quotaDate", "")) ? prefs.getInt("quotaCount", 0) : 0;
        prefs.edit().putString("quotaDate", d).putInt("quotaCount", n + 1).apply();
    }

    /** Returns JSON: {items:[{id,title,ch,thumb}], cached:bool, used:n, limit:n} or {error:"..."} */
    public String search(String query) {
        String key = prefs.getString("apiKey", "");
        if (query == null || query.trim().isEmpty()) return "{\"items\":[]}";
        String norm = query.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        try {
            synchronized (this) {
                JSONObject hit = cache.optJSONObject(norm);
                if (hit != null && System.currentTimeMillis() - hit.optLong("t") < TTL_MS) {
                    return new JSONObject().put("items", hit.getJSONArray("items")).put("cached", true)
                            .put("used", usedToday()).put("limit", DAILY_LIMIT).toString();
                }
            }
            if (key.isEmpty()) return "{\"error\":\"Add a YouTube API key in the Setup tab on the TV to search (pasting links works without one)\"}";
            String u = "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&videoEmbeddable=true&maxResults=20"
                    + "&q=" + URLEncoder.encode(query.trim(), "UTF-8") + "&key=" + URLEncoder.encode(key, "UTF-8");
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(10000);
            int code = c.getResponseCode();
            String body = new String(readAll(code >= 400 ? c.getErrorStream() : c.getInputStream()), StandardCharsets.UTF_8);
            JSONObject j = new JSONObject(body);
            if (j.has("error")) {
                String msg = j.getJSONObject("error").optString("message", "search failed");
                if (msg.toLowerCase(Locale.ROOT).contains("quota")) msg = "Today's free YouTube searches are used up. They reset around midnight US Pacific time; pasting YouTube links and searches you've done before still work.";
                return new JSONObject().put("error", msg).toString();
            }
            countSearch();
            JSONArray items = j.optJSONArray("items"), out = new JSONArray();
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i), sn = it.getJSONObject("snippet");
                out.put(new JSONObject()
                        .put("id", it.getJSONObject("id").optString("videoId"))
                        .put("title", sn.optString("title"))
                        .put("ch", sn.optString("channelTitle"))
                        .put("thumb", sn.getJSONObject("thumbnails").getJSONObject("medium").optString("url")));
            }
            synchronized (this) {
                cache.put(norm, new JSONObject().put("t", System.currentTimeMillis()).put("items", out));
                trim();
                prefs.edit().putString("searchCache", cache.toString()).apply();
            }
            return new JSONObject().put("items", out).put("cached", false).put("used", usedToday()).put("limit", DAILY_LIMIT).toString();
        } catch (Exception e) {
            return "{\"error\":" + JSONObject.quote("Search failed: " + e.getMessage()) + "}";
        }
    }

    /** Drop expired entries, then the oldest ones beyond MAX_ENTRIES. */
    private void trim() throws Exception {
        long now = System.currentTimeMillis();
        for (Iterator<String> it = cache.keys(); it.hasNext(); ) {
            if (now - cache.getJSONObject(it.next()).optLong("t") > TTL_MS) it.remove();
        }
        while (cache.length() > MAX_ENTRIES) {
            String oldest = null; long ot = Long.MAX_VALUE;
            for (Iterator<String> it = cache.keys(); it.hasNext(); ) {
                String k = it.next(); long t = cache.getJSONObject(k).optLong("t");
                if (t < ot) { ot = t; oldest = k; }
            }
            cache.remove(oldest);
        }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        return bo.toByteArray();
    }
}
