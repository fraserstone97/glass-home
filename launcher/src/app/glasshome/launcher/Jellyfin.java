package app.glasshome.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Your own Jellyfin server as Wholphin's top shelf: your library shuffled, opened straight
 * in Wholphin. The server is found on the network by Jellyfin's own discovery
 * broadcast, and signed in with Quick Connect (a code approved in Jellyfin), so no password or key
 * is ever typed on the TV. Settings -> Jellyfin.
 */
final class Jellyfin {
    static final String WHOLPHIN = "com.github.damontecres.wholphin";
    /** Glassfin, an Apple TV-style Jellyfin app (a Wholphin fork): it takes Wholphin's place. */
    static final String GLASSFIN = "app.glasshome.glassfin";
    static final String K_SERVER = "server", K_NAME = "name", K_TOKEN = "token", K_USER = "user", K_ID = "id",
            K_SYNCED = "synced", K_TRIED = "tried", K_REJECTED = "rejected";
    /** How long a shelf is reused before it's fetched again. */
    static final long FRESH_MS = 3 * 60 * 1000L;

    private Jellyfin() {
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("jellyfin", Context.MODE_PRIVATE);
    }

    static boolean connected(Context c) {
        return !prefs(c).getString(K_TOKEN, "").isEmpty() && !prefs(c).getString(K_USER, "").isEmpty();
    }

    static String server(Context c) {
        return prefs(c).getString(K_SERVER, "");
    }

    static String name(Context c) {
        return prefs(c).getString(K_NAME, "");
    }

    static void disconnect(Context c) {
        // The last full download's time goes too: the next account's list is downloaded whole,
        // never taken as unchanged because two counts happened to match.
        prefs(c).edit().remove(K_TOKEN).remove(K_USER).remove(K_SYNCED).remove(K_TRIED).remove(K_REJECTED)
                .remove(K_INDEXED).apply();
        file(c).delete();
    }

    /**
     * Finds your Jellyfin server on the network ("who is JellyfinServer?" on UDP 7359), wherever its
     * address has moved to. Once signed in it only ever takes the same server back (by its id), so
     * another one on the network can't take its place. Off the main thread.
     */
    static boolean discover(Context c) {
        String want = prefs(c).getString(K_ID, "");
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.setSoTimeout(600);
            byte[] q = "who is JellyfinServer?".getBytes(StandardCharsets.UTF_8);
            s.send(new DatagramPacket(q, q.length, InetAddress.getByName("255.255.255.255"), 7359));
            byte[] buf = new byte[2048];
            String addr = null, name = null, id = null;
            long until = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < until) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (java.net.SocketTimeoutException t) {
                    continue;
                }
                JSONObject o = new JSONObject(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8));
                String a = o.optString("Address"), i = o.optString("Id");
                if (a.isEmpty() || !want.isEmpty() && !want.equals(i)) continue;
                addr = a;
                name = o.optString("Name");
                id = i;
                break;
            }
            if (addr == null) return false;
            prefs(c).edit().putString(K_SERVER, addr).putString(K_NAME, name).putString(K_ID, id).apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Library work off the main thread, on its own so a server that's away never holds up Home's
     * artwork, and at background priority so its downloads and parsing never take the processor
     * from drawing (a page opening, the carousel's dissolve).
     */
    static final java.util.concurrent.ExecutorService BACKGROUND = java.util.concurrent.Executors.newSingleThreadExecutor(
            job -> new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                job.run();
            }, "jellyfin"));
    static volatile long lookedAt;

    /** The server didn't answer: look for it again in the background (at most once a minute). */
    static void lookAgain(Context c) {
        long now = System.currentTimeMillis();
        if (now - lookedAt < 60_000L) return;
        lookedAt = now;
        Context app = c.getApplicationContext();
        BACKGROUND.execute(() -> discover(app));
    }

    static String deviceId(Context c) {
        SharedPreferences p = prefs(c);
        String id = p.getString("device", "");
        if (id.isEmpty()) {
            id = java.util.UUID.randomUUID().toString().replace("-", "");
            p.edit().putString("device", id).apply();
        }
        return id;
    }

    private static String authHeader(Context c) {
        String token = prefs(c).getString(K_TOKEN, "");
        return "MediaBrowser Client=\"Glass Home\", Device=\"TV\", DeviceId=\"" + deviceId(c) + "\", Version=\"1.0\""
                + (token.isEmpty() ? "" : ", Token=\"" + token + "\"");
    }

    /**
     * The server answered, and there's no such item (or no such id): a file that has moved comes
     * back under a new id, so the old one is gone for good.
     */
    static final class Gone extends IllegalStateException {
        Gone(int code) {
            super("Jellyfin HTTP " + code);
        }
    }

    private static JSONObject call(Context c, String method, String path, String body) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(server(c) + path).openConnection();
        con.setConnectTimeout(5000);
        con.setReadTimeout(8000);
        con.setRequestMethod(method);
        con.setRequestProperty("Authorization", authHeader(c));
        con.setRequestProperty("Accept", "application/json");
        if (body != null) {
            con.setDoOutput(true);
            con.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = con.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        try {
            int code = con.getResponseCode();
            if (code == 401) throw new SecurityException("Jellyfin sign-in no longer accepted");
            if (code == 404 || code == 400) throw new Gone(code);
            if (code / 100 != 2) throw new IllegalStateException("Jellyfin HTTP " + code);
            String s = new String(Suggestions.readAll(con.getInputStream()), StandardCharsets.UTF_8).trim();
            return s.startsWith("[") ? new JSONObject().put("Items", new JSONArray(s))
                    : s.isEmpty() ? new JSONObject() : new JSONObject(s);
        } finally {
            con.disconnect();
        }
    }

    // ---------------------------------------------------------------- Quick Connect

    /** Starts Quick Connect: returns {code, secret}, or null when the server has it switched off. */
    static String[] quickConnectStart(Context c) {
        try {
            JSONObject o = call(c, "POST", "/QuickConnect/Initiate", null);
            return new String[]{o.getString("Code"), o.getString("Secret")};
        } catch (Exception e) {
            return null;
        }
    }

    /** True once the code was approved and the TV is signed in; false while it's still waiting. */
    static boolean quickConnectPoll(Context c, String secret) {
        try {
            JSONObject o = call(c, "GET", "/QuickConnect/Connect?Secret=" + secret, null);
            if (!o.optBoolean("Authenticated", false)) return false;
            JSONObject a = call(c, "POST", "/Users/AuthenticateWithQuickConnect",
                    new JSONObject().put("Secret", secret).toString());
            prefs(c).edit().putString(K_TOKEN, a.getString("AccessToken"))
                    .putString(K_USER, a.getJSONObject("User").getString("Id")).putBoolean(K_REJECTED, false).apply();
            learnId(c);
            return true;
        } catch (Exception e) {
            // Never the exception's text: it can carry the server's address.
            android.util.Log.w("Jellyfin", "Quick Connect failed");
            return false;
        }
    }

    /** Remembers which server this is, so it's always found again (and never another). */
    static void learnId(Context c) {
        if (!prefs(c).getString(K_ID, "").isEmpty()) return;
        try {
            String id = call(c, "GET", "/System/Info/Public", null).optString("Id");
            if (!id.isEmpty()) prefs(c).edit().putString(K_ID, id).apply();
        } catch (Exception ignored) {
            // learnt next time
        }
    }

    // ---------------------------------------------------------------- search

    /**
     * Films and series in your library matching a search: {id, name, year, "movie" or "tv", TMDB id
     * (or "")}, laid out as the saved list's entries are. Off the main thread.
     */
    static List<String[]> search(Context c, String q) {
        List<String[]> out = new ArrayList<>();
        if (!connected(c) || q.trim().isEmpty()) return out;
        try {
            String u = prefs(c).getString(K_USER, "");
            JSONObject r = call(c, "GET", "/Users/" + u + "/Items?Recursive=true&IncludeItemTypes=Movie,Series&Limit=12"
                    + "&Fields=ProductionYear,ProviderIds&searchTerm=" + java.net.URLEncoder.encode(q.trim(), "UTF-8"), null);
            JSONArray a = r.optJSONArray("Items");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                JSONObject ids = o.optJSONObject("ProviderIds");
                out.add(new String[]{o.optString("Id"), o.optString("Name"), String.valueOf(o.optInt("ProductionYear", 0)),
                        "Series".equals(o.optString("Type")) ? "tv" : "movie", ids == null ? "" : text(ids, "Tmdb")});
            }
        } catch (SecurityException e) {
            prefs(c).edit().putBoolean(K_REJECTED, true).apply();
        } catch (Exception e) {
            // Asleep, away or moved: search the services alone this time, and look for it again.
            lookAgain(c);
        }
        return out;
    }

    // ---------------------------------------------------------------- what's in the library

    /**
     * Every film and series in the library, {id, name, year, "movie" or "tv", TMDB id}: a short
     * line a title, kept on the TV, so a title's page knows at once whether it's yours however it
     * was reached (a search for its name, an actor's, Related), with no wait for the server.
     */
    static File indexFile(Context c) {
        return new File(c.getFilesDir(), "jellyfin_index.json");
    }

    /**
     * The saved list as last read, and the file's time when it was. Guarded by a lock of its own,
     * held only to swap them, so neither a parse here nor one of the shelf's ever waits on the other.
     */
    private static List<String[]> owned = new ArrayList<>();
    private static long ownedStamp = -1;
    private static final Object OWNED_LOCK = new Object();
    /** When the list was last asked for, so a server that's away is asked at most once a minute. */
    static volatile long indexTried;
    /** When the whole list was last downloaded (its file's own time moves on each check that finds nothing new). */
    static final String K_INDEXED = "indexed";
    /** However quiet the library, the whole list is downloaded again at least this often. */
    static final long INDEX_MAX_MS = 6 * 60 * 60 * 1000L;

    /** The saved list (empty before it's first fetched), read from disk only when it has changed. */
    static List<String[]> owned(Context c) {
        File f = indexFile(c);
        if (!connected(c) || !f.exists()) return new ArrayList<>();
        long stamp = f.lastModified();  // before reading: a newer file swapped in meanwhile is read next time
        long seen;
        synchronized (OWNED_LOCK) {
            if (stamp == ownedStamp) return owned;
            seen = ownedStamp;
        }
        List<String[]> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(new String(Suggestions.readAll(new FileInputStream(f)), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONArray t = a.getJSONArray(i);
                out.add(new String[]{t.optString(0), t.optString(1), t.optString(2), t.optString(3), t.optString(4)});
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        synchronized (OWNED_LOCK) {
            // Kept only if nothing newer was swapped in while this was read.
            if (ownedStamp == seen) {
                owned = out;
                ownedStamp = stamp;
            }
        }
        return out;
    }

    /** Out of date, and not asked for in the last minute. */
    static boolean indexDue(Context c) {
        long now = System.currentTimeMillis();
        File f = indexFile(c);
        return connected(c) && now - indexTried > 60_000L && (!f.exists() || now - f.lastModified() > FRESH_MS);
    }

    /** Fetches the list again when anything has changed (off the main thread): true when it was. */
    static boolean fetchIndex(Context c) {
        return fetchIndex(c, false);
    }

    /**
     * Fetches the list again (off the main thread): true when it was. Two tiny questions come
     * first: how many films and series there are, and how many have been saved since the last
     * download (a title added, upgraded or moved to the other drive is saved anew, under its new
     * id). When the count is the saved list's, nothing is new and the last download is under six
     * hours old, the list stands and only its time moves on. A server that ignores the "saved
     * since" question answers with the whole count, so the list is downloaded, never left stale.
     * [force]: download it whatever the answers (an id the server no longer has).
     */
    static boolean fetchIndex(Context c, boolean force) {
        if (!connected(c)) return false;
        indexTried = System.currentTimeMillis();
        try {
            String u = prefs(c).getString(K_USER, "");
            String all = "/Users/" + u + "/Items?Recursive=true&IncludeItemTypes=Movie,Series";
            File f = indexFile(c);
            long last = prefs(c).getLong(K_INDEXED, 0), now = System.currentTimeMillis();
            if (!force && f.exists() && last > 0 && now - last < INDEX_MAX_MS && unchanged(c, all, last)) {
                long was = f.lastModified();
                if (f.setLastModified(now)) {
                    synchronized (OWNED_LOCK) {
                        if (ownedStamp == was) ownedStamp = f.lastModified();  // the same list: not read again
                    }
                }
                android.util.Log.i("Jellyfin", "library list unchanged");
                return false;
            }
            long started = System.currentTimeMillis();
            JSONArray a = call(c, "GET", all + "&Fields=ProductionYear,ProviderIds&EnableImages=false&EnableUserData=false",
                    null).optJSONArray("Items");
            JSONArray out = new JSONArray();
            List<String[]> list = new ArrayList<>();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                JSONObject ids = o.optJSONObject("ProviderIds");
                String[] t = {o.optString("Id"), o.optString("Name"), String.valueOf(o.optInt("ProductionYear", 0)),
                        "Series".equals(o.optString("Type")) ? "tv" : "movie", ids == null ? "" : text(ids, "Tmdb")};
                list.add(t);
                out.put(new JSONArray().put(t[0]).put(t[1]).put(t[2]).put(t[3]).put(t[4]));
            }
            Suggestions.save(f, out.toString());
            // The list just built is the one in use: the file isn't read and parsed a second time.
            long stamp = f.lastModified();
            synchronized (OWNED_LOCK) {
                owned = list;
                ownedStamp = stamp;
            }
            prefs(c).edit().putLong(K_INDEXED, started).apply();
            android.util.Log.i("Jellyfin", "library list fetched: " + list.size() + " titles in "
                    + (System.currentTimeMillis() - started) + " ms");
            return true;
        } catch (SecurityException e) {
            prefs(c).edit().putBoolean(K_REJECTED, true).apply();
        } catch (Exception e) {
            lookAgain(c);  // asleep, away or moved: the saved list stands meanwhile
        }
        return false;
    }

    /**
     * The library is as the saved list has it: as many titles, and none saved since the last
     * download (a minute's grace, as the server's clock and the TV's may differ a little). A server
     * that turns either question down answers no, and the list is downloaded.
     */
    private static boolean unchanged(Context c, String all, long last) throws Exception {
        try {
            return count(c, all) == owned(c).size() && count(c, all + "&MinDateLastSaved=" + iso(last - 60_000L)) == 0;
        } catch (Gone e) {
            return false;
        }
    }

    /**
     * How many titles a library question finds, without the titles themselves (one at most comes
     * back: a server that took no limit at all to mean every title would send the whole list).
     */
    private static int count(Context c, String path) throws Exception {
        return call(c, "GET", path + "&Limit=1&EnableImages=false&EnableUserData=false", null).optInt("TotalRecordCount", -1);
    }

    /** A time as Jellyfin reads it in a question: "2026-12-14T02:00:00Z". */
    static String iso(long ms) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.ROOT);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(ms));
    }

    /** A JSON string that may be missing or null: "" then. */
    static String text(JSONObject o, String k) {
        return o == null || o.isNull(k) ? "" : o.optString(k, "");
    }

    /**
     * Your copy of a title: by its TMDB id where both know it (whatever either calls it), else by
     * its name, kind and year (a year either side, as release dates differ).
     */
    static String find(List<String[]> all, String title, int year, boolean series, int tmdb) {
        String want = SearchBrain.norm(Suggestions.cleanTitle(title));
        for (String[] m : all) {
            if (series != "tv".equals(m[3])) continue;
            int theirs = Suggestions.parseInt(m[4]);
            if (tmdb > 0 && theirs > 0) {
                if (theirs == tmdb) return m[0];
                continue;
            }
            int y = Suggestions.parseInt(m[2]);
            if (!want.isEmpty() && SearchBrain.norm(Suggestions.cleanTitle(m[1])).equals(want) && (year <= 0 || y <= 0 || Math.abs(y - year) <= 1)) return m[0];
        }
        return null;
    }

    /** The list has a title under this id. */
    static boolean listed(List<String[]> all, String id) {
        for (String[] m : all) if (m[0].equals(id)) return true;
        return false;
    }

    static String poster(Context c, String id) {
        return server(c) + "/Items/" + id + "/Images/Primary?maxHeight=450&quality=90";
    }

    static void play(Context c, String id) {
        Suggestions.start(c, view(id, player(c)));
    }

    /** The apps that play your library: their cards get the library's Top Shelf. */
    static boolean isPlayer(String pkg) {
        return WHOLPHIN.equals(pkg) || GLASSFIN.equals(pkg);
    }

    /** The app your library opens in: Glassfin when it's installed, else Wholphin. */
    static String player(Context c) {
        return Suggestions.installed(c, GLASSFIN) ? GLASSFIN : WHOLPHIN;
    }

    /** True for a title from your library (the shelf saves them as wholphin:// links). */
    static boolean isLibraryLink(String link) {
        return link != null && (link.startsWith("wholphin://") || link.startsWith("glassfin://"));
    }

    /** A library title's id, from its link. */
    static String itemId(String link) {
        return android.net.Uri.parse(link).getQueryParameter("itemId");
    }

    /**
     * Asks Glassfin to come back here on Back (and when what it was asked to play ends), rather than
     * to its own Home: every link Glass Home sends it carries it. Wholphin's links don't.
     */
    static final String RETURN = "return";
    /** Glassfin's own action for starting playback straight away. */
    static final String PLAYBACK = "app.glasshome.glassfin.PLAYBACK";

    /** Opens a library title's page in [pkg], each app with its own link scheme. */
    static android.content.Intent view(String id, String pkg) {
        boolean glassfin = GLASSFIN.equals(pkg);
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse((glassfin ? "glassfin" : "wholphin") + "://view?itemId=" + id)).setPackage(pkg)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        return glassfin ? i.putExtra(RETURN, true) : i;
    }

    /**
     * Plays a film or an episode in Glassfin's player at once, from [posMs] (0: from the start, or
     * wherever Glassfin itself last left it). Always an episode's id for a series, never the
     * series': handed a series, Glassfin's player would start at its first episode. The glassfin:
     * link is needed as well as the action: Glassfin's door for it takes only that scheme.
     */
    static android.content.Intent playIntent(String id, long posMs) {
        return new android.content.Intent(PLAYBACK, android.net.Uri.parse("glassfin://play?itemId=" + android.net.Uri.encode(id)
                + (posMs > 0 ? "&position=" + posMs : "") + "&resume=true"))
                .setPackage(GLASSFIN).putExtra(RETURN, true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    // ---------------------------------------------------------------- your copy of a title

    /**
     * Your copy of one title as its page shows it: what its Play button plays and from where, and
     * the file's picture and subtitles for its badges. For a series, all of it is its next episode's.
     */
    static final class Copy {
        /** The film, or the series' next episode: what Play starts. Null when there's nothing to play. */
        String playId;
        /** Where you stopped (0 if you haven't started), and how long it runs. */
        long posMs, runMs;
        /** Watched to the end; a series (as the server has it, whatever the page was told). */
        boolean played, series;
        /** The episode's season (-1 when it has none) and number (-1 when it isn't known). */
        int season = -1, episode = -1;
        /** The picture's size, and its kind as Jellyfin names it ("DOVI", "HDR10", "SDR"...). */
        int width, height;
        String range = "";
        /** Text subtitles to turn on. */
        boolean textSubs;
        /** The server says there's no such title under this id (a moved file comes back under a new one). */
        boolean gone;
    }

    /**
     * Your copy of a title, asked of the server: a film itself; a series' next episode (Jellyfin's
     * Next Up, a part-watched one included), else its first episode that isn't a special. Null
     * when the server can't be asked (away, signed out). Off the main thread.
     */
    static Copy copyOf(Context c, String id, boolean series) {
        if (!connected(c) || id == null || id.isEmpty()) return null;
        Copy k = new Copy();
        try {
            String u = prefs(c).getString(K_USER, ""), item = java.net.URLEncoder.encode(id, "UTF-8");
            JSONObject o = series ? nextEpisode(c, u, item) : null;
            k.series = series && o != null;
            if (o == null) {
                // The title itself: a film; a series with nothing to play, or one the page took
                // for a film. Only an answer here of "no such item" makes it gone. Asked by the
                // server's current address for one item, not the older per-user one: a server
                // that has dropped the older address would answer "not found" for every title,
                // and every title would lose its button.
                JSONObject it = call(c, "GET", "/Items/" + item + "?userId=" + u, null);
                k.series = "Series".equals(text(it, "Type"));
                o = !k.series ? it : series ? null : nextEpisode(c, u, item);
                if (o == null) return k;
            }
            String play = text(o, "Id");
            k.playId = play.isEmpty() ? null : play;
            JSONObject ud = o.optJSONObject("UserData");
            k.posMs = ud == null ? 0 : Math.max(0, ud.optLong("PlaybackPositionTicks", 0) / 10_000);
            k.played = ud != null && ud.optBoolean("Played", false);
            k.runMs = Math.max(0, o.optLong("RunTimeTicks", 0) / 10_000);
            if (k.series) {
                k.season = o.isNull("ParentIndexNumber") ? -1 : o.optInt("ParentIndexNumber", -1);
                k.episode = o.isNull("IndexNumber") ? -1 : o.optInt("IndexNumber", -1);
            }
            // The streams of the file Glassfin plays (its first version), else the item's own list.
            JSONArray sources = o.optJSONArray("MediaSources");
            JSONObject source = sources != null && sources.length() > 0 ? sources.optJSONObject(0) : null;
            JSONArray streams = source != null ? source.optJSONArray("MediaStreams") : null;
            if (streams == null) streams = o.optJSONArray("MediaStreams");
            boolean video = false;
            for (int i = 0; streams != null && i < streams.length(); i++) {
                JSONObject s = streams.optJSONObject(i);
                if (s == null) continue;
                String type = text(s, "Type");
                if ("Video".equals(type) && !video) {
                    video = true;
                    k.width = s.optInt("Width", 0);
                    k.height = s.optInt("Height", 0);
                    k.range = text(s, "VideoRangeType");
                } else if ("Subtitle".equals(type) && s.optBoolean("IsTextSubtitleStream", false)) {
                    k.textSubs = true;
                }
            }
            return k;
        } catch (Gone e) {
            k.gone = true;
            return k;
        } catch (SecurityException e) {
            prefs(c).edit().putBoolean(K_REJECTED, true).apply();
        } catch (Exception e) {
            lookAgain(c);  // asleep, away or moved: the page's button opens the title instead
        }
        return null;
    }

    /**
     * A series' next episode, with its file's streams: Next Up (a part-watched one first), else
     * its first episode on the server that isn't a special. Null when there's none, or when the
     * id isn't a series' (the caller asks after the title itself).
     */
    private static JSONObject nextEpisode(Context c, String u, String item) throws Exception {
        String fields = "&Fields=MediaSources,MediaStreams";
        try {
            JSONObject o = episode(call(c, "GET", "/Shows/NextUp?userId=" + u + "&seriesId=" + item
                    + "&Limit=1&EnableResumable=true" + fields, null), false);
            if (o != null) return o;
            return episode(call(c, "GET", "/Shows/" + item + "/Episodes?userId=" + u + "&IsMissing=false&Limit=5" + fields,
                    null), true);
        } catch (Gone e) {
            return null;
        }
    }

    /** The first episode in an answer (skipping specials when [noSpecials]), or null. */
    private static JSONObject episode(JSONObject res, boolean noSpecials) {
        JSONArray a = res.optJSONArray("Items");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null || text(o, "Id").isEmpty()) continue;
            if (noSpecials && (o.isNull("ParentIndexNumber") || o.optInt("ParentIndexNumber", 0) < 1)) continue;
            return o;
        }
        return null;
    }

    // ---------------------------------------------------------------- the shelf

    static File file(Context c) {
        return new File(c.getFilesDir(), "jellyfin_shelf_5.json");
    }

    /** The saved shelf, at once; null when there's nothing yet. */
    static List<Suggestions.Item> shelf;
    static long shelfStamp = -1;
    /** The shelf's own lock (not the library list's): Home asks for it on the main thread. */
    private static final Object SHELF_LOCK = new Object();

    /** The saved shelf, read from disk only when it has changed (it's asked for mid-animation). */
    static List<Suggestions.Item> cached(Context c) {
        File f = file(c);
        if (!connected(c) || !f.exists()) return null;
        long stamp = f.lastModified();  // before reading, as owned() does
        long seen;
        synchronized (SHELF_LOCK) {
            if (stamp == shelfStamp && shelf != null) return new ArrayList<>(shelf);
            seen = shelfStamp;
        }
        List<Suggestions.Item> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(new String(Suggestions.readAll(new FileInputStream(f)), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) out.add(Suggestions.Item.fromJson(a.getJSONObject(i)));
        } catch (Exception e) {
            return null;
        }
        synchronized (SHELF_LOCK) {
            if (shelfStamp == seen) {
                shelf = out;
                shelfStamp = stamp;
            }
        }
        return new ArrayList<>(out);
    }

    static boolean stale(Context c) {
        File f = file(c);
        return !f.exists() || System.currentTimeMillis() - f.lastModified() > FRESH_MS;
    }

    /**
     * Fetches the shelf: films and series picked at random from your library, a new draw each
     * time it's fetched, one card per film or series. Off the main thread. A moved server is found
     * again.
     */
    static List<Suggestions.Item> refresh(Context c) {
        if (!connected(c)) return null;
        prefs(c).edit().putLong(K_TRIED, System.currentTimeMillis()).apply();
        // Older shelf formats, never read again.
        for (String old : new String[]{"jellyfin_shelf.json", "jellyfin_shelf_2.json", "jellyfin_shelf_3.json", "jellyfin_shelf_4.json"}) {
            new File(c.getFilesDir(), old).delete();
        }
        List<Suggestions.Item> out = new ArrayList<>();
        try {
            fill(c, out);
        } catch (SecurityException e) {
            // Signed out on the server (the device was removed there): kept, and Settings offers
            // to sign in again; the saved shelf stays meanwhile.
            prefs(c).edit().putBoolean(K_REJECTED, true).apply();
            // Fixed text: a message-less exception would make Log throw on this thread.
            android.util.Log.w("Jellyfin", "sign-in no longer accepted");
            return null;
        } catch (Exception e) {
            // Asleep, away, or at a new address: find it again and try once more. Nothing is
            // forgotten when it can't be reached; the saved shelf stays until it can.
            out.clear();
            if (!discover(c)) {
                android.util.Log.w("Jellyfin", "server not reachable");
                return null;
            }
            try {
                fill(c, out);
            } catch (Exception again) {
                android.util.Log.w("Jellyfin", "server not reachable");
                return null;
            }
        }
        prefs(c).edit().putLong(K_SYNCED, System.currentTimeMillis()).putBoolean(K_REJECTED, false).apply();
        learnId(c);
        try {
            JSONArray a = new JSONArray();
            for (Suggestions.Item it : out) a.put(it.toJson());
            Suggestions.save(file(c), a.toString());
        } catch (Exception ignored) {
            // shown this time, fetched again next time
        }
        if (indexDue(c)) fetchIndex(c);  // the list of what's yours, kept as fresh as the shelf
        return out;
    }

    /** Titles on Wholphin's shelf: as many as the other services show, not a page dot per film. */
    static final int SHELF = 8;

    private static void fill(Context c, List<Suggestions.Item> out) throws Exception {
        String u = prefs(c).getString(K_USER, "");
        String fields = "&Fields=Overview,Genres,ProductionYear,ParentBackdropItemId,ParentBackdropImageTags,BackdropImageTags,ImageTags"
                + "&EnableImageTypes=Backdrop,Logo";
        Set<String> seen = new HashSet<>();
        // Only titles with a backdrop to show behind them; a few more than are shown all the same.
        add(c, call(c, "GET", "/Users/" + u + "/Items?Recursive=true&SortBy=Random&ImageTypes=Backdrop&Limit=16"
                + "&IncludeItemTypes=Movie,Series" + fields, null),
                out, seen);
    }

    private static void add(Context c, JSONObject res, List<Suggestions.Item> out, Set<String> seen) {
        JSONArray a = res.optJSONArray("Items");
        List<Suggestions.Item> found = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            String id = o.optString("Id");
            boolean episode = "Episode".equals(o.optString("Type"));
            String show = episode ? o.optString("SeriesId") : id;
            if (!seen.add(show)) continue;  // one card per programme
            Suggestions.Item it = new Suggestions.Item();
            it.id = Math.abs(id.hashCode());
            it.type = episode || "Series".equals(o.optString("Type")) ? "tv" : "movie";
            it.title = episode ? o.optString("SeriesName") : o.optString("Name");
            String ep = episode ? "S" + o.optInt("ParentIndexNumber") + ", E" + o.optInt("IndexNumber") + ": "
                    + o.optString("Name") + ". " : "";
            it.overview = ep + o.optString("Overview");
            int y = o.optInt("ProductionYear", 0);
            it.year = y > 0 ? String.valueOf(y) : "";
            JSONArray g = o.optJSONArray("Genres");
            List<String> gs = new ArrayList<>();
            for (int k = 0; g != null && k < g.length() && k < 2; k++) gs.add(g.optString(k));
            it.genres = String.join(" · ", gs);
            // The film's or the series' own backdrop, at the screen's width.
            JSONArray own = o.optJSONArray("BackdropImageTags");
            String art = own != null && own.length() > 0 ? id : o.optString("ParentBackdropItemId", "");
            if (art.isEmpty()) continue;  // nothing to show behind it
            it.backdrop = server(c) + "/Items/" + art + "/Images/Backdrop?maxWidth=1920&quality=90";
            // Its title logo, as Glassfin's own hero shows it; the title in text when it has none.
            // The tag is in the address because the picture cache keys on it, and a logo can be changed.
            String logo = text(o.optJSONObject("ImageTags"), "Logo");
            it.logo = logo.isEmpty() ? "" : server(c) + "/Items/" + id + "/Images/Logo?maxWidth=500&tag=" + logo;
            it.link = "wholphin://view?itemId=" + id;
            found.add(it);
        }
        // Titles with a logo first (the order is random within each), so the shelf looks like
        // Glassfin's hero wherever the library allows.
        found.sort((x, y) -> Boolean.compare(x.logo.isEmpty(), y.logo.isEmpty()));
        for (Suggestions.Item it : found) {
            if (out.size() >= SHELF) break;
            out.add(it);
        }
    }
}
