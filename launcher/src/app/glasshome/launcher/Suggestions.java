package app.glasshome.launcher;

import android.app.SearchManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Top-shelf suggestions: what's trending in the UK on the user's streaming services (recent and
 * well rated), from JustWatch. Results and artwork are cached on disk; everything here runs off the UI thread.
 */
final class Suggestions {

    static final String PREFS = "suggestions";
    static final String K_TOKEN = "tmdb_token", K_TYPES = "types",
            K_PROVIDERS = "providers", K_LANGS = "languages", K_ADVANCE = "advance_sec", K_VERSION = "version",
            K_SOURCE = "source", K_SHELF = "shelf";
    /** What the top shelf shows: recommendations or nothing. */
    static final String SHELF_RECS = "recs", SHELF_NONE = "none";
    /** Recommendation sources: JustWatch needs no key (unofficial API); TMDB needs a token. */
    static final String SRC_JUSTWATCH = "justwatch", SRC_TMDB = "tmdb";
    static final long MAX_AGE_MS = 2L * 60 * 60 * 1000;  // recommendations rotate every 2 hours
    /**
     * POOL titles are fetched per service, wide enough that a small service has more than the same
     * dozen to offer; up to PER_SOURCE of them are picked each refresh, from the STRETCH trending
     * most that haven't been shown lately (Seen).
     * The mix holds at most MAX_ITEMS: the Apple TV app's carousel never shows more than 8 dots.
     */
    static final int PER_SOURCE = 3, POOL = 60, STRETCH = 20, MAX_ITEMS = 8, YEARS = 5;
    /** Recommendations must be rated at least this on IMDb, by at least this many people. */
    static final double MIN_SCORE = 6.8;
    static final int MIN_VOTES = 1500, MIN_VOTES_FILM = 10000;

    /** A streaming service available in the UK: TMDB provider id, display name, Android TV package. */
    static final class Provider {
        final int id;
        final String name, usual, jwShort, jwTech;

        Provider(int id, String name, String pkg, String jwShort, String jwTech) {
            this.id = id;
            this.name = name;
            this.usual = pkg;
            this.jwShort = jwShort;
            this.jwTech = jwTech;
        }

        /** Its app on this TV (Fire TV has other names for some). */
        String pkg() {
            return FireTv.real(usual);
        }
    }

    static final List<Provider> PROVIDERS = Arrays.asList(
            new Provider(38, "BBC iPlayer", "bbc.iplayer.android", "bbc", "bbc"),
            new Provider(41, "ITVX", "air.ITVMobilePlayer", "itv", "itv"),
            new Provider(103, "Channel 4", "com.channel4.ondemand", "al4", "all4"),
            new Provider(8, "Netflix", "com.netflix.ninja", "nfx", "netflix"),
            new Provider(9, "Prime Video", "com.amazon.amazonvideo.livingroom", "amp", "amazonprime"),
            new Provider(337, "Disney+", "com.disney.disneyplus", "dnp", "disneyplus"),
            new Provider(350, "Apple TV", "com.apple.atve.androidtv.appletv", "atp", "appletvplus"),
            new Provider(39, "NOW", "com.bskyb.nowtv.beta", "ntv", "nowtv"),
            new Provider(1899, "HBO Max", "com.wbd.stream", "mxx", "max"),
            new Provider(531, "Paramount+", "com.cbs.ca", "pmp", "paramountplus"));  // the UK app, not the US one (com.cbs.ott)

    /**
     * The services that are free to watch (iPlayer, ITVX, Channel 4): their shelves take free and
     * with-ads titles. Every other service's shelf takes only what its subscription includes, so a
     * paid add-on's free first episode (Slow Horses on Prime Video) never makes it Prime's title.
     */
    static final Set<Integer> FREE_TO_WATCH = new HashSet<>(Arrays.asList(38, 41, 103));

    /** Original-language filters offered in settings (TMDB ISO 639-1 codes). */
    static final String[] LANG_CODES = {"en", "fr", "es", "de", "it", "da", "sv", "ko", "ja"};
    static final String[] LANG_NAMES = {"English", "French", "Spanish", "German", "Italian", "Danish", "Swedish", "Korean", "Japanese"};

    static final JSONArray NOT_UK_AUDIENCE = new JSONArray(java.util.Arrays.asList("IN", "PK", "BD", "LK", "NP"));

    static final class Item {
        int id, providerId;
        String type, title, overview, backdrop, logo, year, genres;
        /** Exact title page on the service (JustWatch), opened directly in the app when it supports it. */
        String link = "";
        double rating;
        /** JustWatch's first few backdrops; the sharpest becomes the backdrop (not saved). */
        final List<String> alts = new ArrayList<>();
        /** The title on TMDB, for its full-size artwork (not saved). */
        int tmdbId;

        JSONObject toJson() throws Exception {
            return new JSONObject().put("id", id).put("providerId", providerId).put("type", type)
                    .put("title", title).put("overview", overview).put("backdrop", backdrop)
                    .put("logo", logo == null ? "" : logo).put("year", year).put("genres", genres).put("rating", rating)
                    .put("link", link);
        }

        static Item fromJson(JSONObject o) {
            Item i = new Item();
            i.id = o.optInt("id");
            i.providerId = o.optInt("providerId");
            i.type = o.optString("type");
            i.title = o.optString("title");
            i.overview = o.optString("overview");
            i.backdrop = o.optString("backdrop");
            i.logo = o.optString("logo");
            if (i.logo.isEmpty()) i.logo = null;
            i.year = o.optString("year");
            i.genres = o.optString("genres");
            i.rating = o.optDouble("rating", 0);
            i.link = o.optString("link");
            return i;
        }

        Provider provider() {
            for (Provider p : PROVIDERS) if (p.id == providerId) return p;
            return null;
        }
    }

    // ------------------------------------------------------------------ settings

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** What the top shelf shows. */
    static String shelf(Context c) {
        return Profiles.homePrefs(c).getString(K_SHELF, SHELF_RECS);
    }

    static void setShelf(Context c, String value) {
        Profiles.homePrefs(c).edit().putString(K_SHELF, value).apply();
        changed(c);
    }

    static boolean showRecs(Context c) {
        return !shelf(c).equals(SHELF_NONE);
    }

    static String source(Context c) {
        return prefs(c).getString(K_SOURCE, SRC_JUSTWATCH);
    }

    /** Whether the chosen source is usable right now (JustWatch always; TMDB once a token is set). */
    static boolean ready(Context c) {
        return !source(c).equals(SRC_TMDB) || hasToken(c);
    }

    static boolean hasToken(Context c) {
        return !prefs(c).getString(K_TOKEN, "").trim().isEmpty();
    }

    /** "both", "movie" or "tv". */
    static String types(Context c) {
        return prefs(c).getString(K_TYPES, "both");
    }

    static Set<String> providers(Context c) {
        // Until chosen in Settings: the services this TV has installed, so nothing shows as "Get".
        Set<String> def = new HashSet<>();
        for (Provider p : PROVIDERS) if (installed(c, p.pkg())) def.add(String.valueOf(p.id));
        return new HashSet<>(prefs(c).getStringSet(K_PROVIDERS, def));
    }

    static Set<String> languages(Context c) {
        return new HashSet<>(prefs(c).getStringSet(K_LANGS, new HashSet<>()));
    }

    static int advanceSeconds(Context c) {
        return prefs(c).getInt(K_ADVANCE, 8);
    }

    /** Bumped on every settings change so the home screen knows to refetch. */
    static void changed(Context c) {
        SharedPreferences p = prefs(c);
        p.edit().putInt(K_VERSION, p.getInt(K_VERSION, 0) + 1).apply();
        cacheFile(c).delete();
    }

    static int version(Context c) {
        return prefs(c).getInt(K_VERSION, 0);
    }

    // ------------------------------------------------------------------ data

    /** One cache per top-shelf choice (recommendations, or nothing). */
    static File cacheFile(Context c) {
        return new File(c.getFilesDir(), "suggestions_" + shelf(c) + "_uk14.json");  // bump when the service list or the picking changes (14: titles rest once shown; 11-13: logos without channel taglines)
    }

    /** Cached list, or null when missing/stale. */
    static List<Item> cached(Context c, boolean allowStale) {
        File f = cacheFile(c);
        if (!f.exists()) return null;
        long maxAge = MAX_AGE_MS;
        if (!allowStale && System.currentTimeMillis() - f.lastModified() > maxAge) return null;
        try {
            JSONArray a = new JSONArray(new String(readAll(new FileInputStream(f)), StandardCharsets.UTF_8));
            List<Item> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) out.add(Item.fromJson(a.getJSONObject(i)));
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Writes a saved list whole, then swaps it in: a reader at the same moment (Home reloading the
     * carousel) gets the old list or the new one, never a half-written file read as "nothing".
     */
    static void save(File f, String json) throws java.io.IOException {
        File tmp = new File(f.getPath() + ".part");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new java.io.IOException("couldn't save " + f.getName());
    }

    /** Fetches fresh suggestions from the chosen source (blocking; call off the UI thread). */
    static List<Item> fetch(Context c) throws Exception {
        pruneImages(c);  // here too, so it happens with the shelf off or failing as well
        List<Item> out = new ArrayList<>();
        Exception err = null;
        if (showRecs(c) && ready(c)) {
            try {
                out = fetchRecs(c);
            } catch (Exception e) {
                err = e;
            }
        }
        if (out.isEmpty() && err != null) throw err;
        JSONArray a = new JSONArray();
        for (Item it : out) a.put(it.toJson());
        save(cacheFile(c), a.toString());
        return out;
    }

    /** Recommendations from the chosen source, interleaved across services. */
    static List<Item> fetchRecs(Context c) throws Exception {
        List<List<Item>> sources = source(c).equals(SRC_TMDB) ? fetchTmdb(c) : fetchJustWatch(c);
        // Rotate: a random pick from each service's popular pool, so the carousel changes through
        // the day, with the titles already shown resting (Seen) so it changes through the month too.
        java.util.Random rnd = new java.util.Random();
        java.util.Collections.shuffle(sources, rnd);
        Map<String, Seen.Entry> seen;
        synchronized (Seen.class) {
            seen = new java.util.HashMap<>(Seen.all(c));
        }
        long now = System.currentTimeMillis();
        List<List<String>> titles = new ArrayList<>();
        for (List<Item> src : sources) {
            shuffleTrendingFirst(src, rnd);
            List<String> names = new ArrayList<>();
            Map<String, Item> byName = new java.util.HashMap<>();
            for (Item it : src) if (byName.put(it.title, it) == null) names.add(it.title);
            names = Seen.order(names, seen, now);
            src.clear();
            for (String n : names) src.add(byName.get(n));
            titles.add(names);
        }
        List<Item> out = new ArrayList<>();
        for (int[] p : Seen.mix(titles, seen, now, PER_SOURCE, MAX_ITEMS, (s, i) -> sharp(c, sources.get(s).get(i)))) {
            out.add(sources.get(p[0]).get(p[1]));
        }
        saveByService(c, sources);
        return out;
    }

    /** Shuffled a stretch at a time: what's trending most still tends to come before the rest. */
    static <T> void shuffleTrendingFirst(List<T> l, java.util.Random rnd) {
        for (int i = 0; i < l.size(); i += STRETCH) {
            java.util.Collections.shuffle(l.subList(i, Math.min(i + STRETCH, l.size())), rnd);
        }
    }

    /**
     * The title as people say it: without the country or year JustWatch adds to tell versions
     * apart ("Have I Got News for You (UK)", "The Office (US)", "Dune (2021)").
     */
    static String cleanTitle(String t) {
        return t.replaceAll("\\s*\\((UK|US|GB|AU|NZ|IE|CA|[0-9]{4})\\)\\s*$", "").trim();
    }

    /** Per service, kept for the app's own top shelf: up to this many sharp titles each. */
    static final int PER_SERVICE = 8;

    /** Each service's popular titles (series and films interleaved), for when its app is focused. */
    static void saveByService(Context c, List<List<Item>> sources) {
        Map<Integer, List<List<Item>>> by = new LinkedHashMap<>();
        for (List<Item> src : sources) {
            if (src.isEmpty()) continue;
            List<List<Item>> l = by.get(src.get(0).providerId);
            if (l == null) by.put(src.get(0).providerId, l = new ArrayList<>());
            l.add(src);
        }
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<Integer, List<List<Item>>> e : by.entrySet()) {
                JSONArray a = new JSONArray();
                Set<String> seen = new HashSet<>();
                for (int i = 0; i < POOL && a.length() < PER_SERVICE; i++) {
                    for (List<Item> src : e.getValue()) {
                        if (i < src.size() && a.length() < PER_SERVICE) {
                            Item it = src.get(i);
                            if (seen.add(it.title.toLowerCase()) && sharp(c, it)) a.put(it.toJson());
                        }
                    }
                }
                o.put(String.valueOf(e.getKey()), a);
            }
            // A chosen service that brought nothing back this time (its request failed on its
            // own) keeps the shelf it had, rather than losing it until the next refresh.
            Set<String> chosen = providers(c);
            for (Map.Entry<Integer, List<Item>> e : byService(c).entrySet()) {
                String id = String.valueOf(e.getKey());
                if (o.has(id) || !chosen.contains(id)) continue;
                JSONArray a = new JSONArray();
                for (Item it : e.getValue()) a.put(it.toJson());
                o.put(id, a);
            }
            save(serviceFile(c), o.toString());
        } catch (Exception ignored) {
            // the mixed carousel still works without it
        }
        pruneImages(c);
    }

    static File serviceFile(Context c) {
        return new File(c.getFilesDir(), "suggestions_by_service_6.json");
    }

    /** The titles for the app with this package (its own top shelf, from today's lead), or an empty list. */
    static List<Item> forService(Context c, String pkg) {
        Provider p = null;
        for (Provider q : PROVIDERS) if (q.pkg().equals(pkg)) p = q;
        List<Item> l = p == null ? null : byService(c).get(p.id);
        return l == null ? new ArrayList<>() : turned(new ArrayList<>(l));
    }

    /**
     * How far along the shelves start. A shelf is only re-drawn when it's refreshed (every two
     * hours, and only while the TV is on and online), so on its own the same title could open it
     * for days: instead the lead moves on every day and every time the TV goes off (Home turns
     * it as the screen goes off), and starts somewhere new each time Home does.
     */
    static volatile int turn = new java.util.Random().nextInt(1 << 16);

    /** A shelf from today's lead (turn), its order otherwise kept, so series and films still alternate. */
    static List<Item> turned(List<Item> l) {
        if (l.size() < 2) return l;
        long now = System.currentTimeMillis();
        long day = (now + java.util.TimeZone.getDefault().getOffset(now)) / 86_400_000L;
        java.util.Collections.rotate(l, -(int) ((turn + day) % l.size()));
        return l;
    }

    /** The last refresh of the shelves and how it went (dumpsys, for checking they do refresh). */
    static volatile String lastRefresh = "none since Home started";

    static Map<Integer, List<Item>> byService = new java.util.HashMap<>();
    static long byServiceStamp = -1;

    /**
     * Every service's shelf, read from disk only when the saved file has changed: settling on a
     * dock app happens mid-animation, and parsing the file there cost a frame.
     */
    static synchronized Map<Integer, List<Item>> byService(Context c) {
        File f = serviceFile(c);
        long stamp = f.exists() ? f.lastModified() : 0;
        if (stamp == byServiceStamp) return byService;
        Map<Integer, List<Item>> m = new java.util.HashMap<>();
        try {
            JSONObject o = new JSONObject(new String(readAll(new FileInputStream(f)), StandardCharsets.UTF_8));
            for (java.util.Iterator<String> k = o.keys(); k.hasNext(); ) {
                String id = k.next();
                JSONArray a = o.optJSONArray(id);
                List<Item> l = new ArrayList<>();
                for (int i = 0; a != null && i < a.length(); i++) l.add(Item.fromJson(a.getJSONObject(i)));
                m.put(parseInt(id), l);
            }
        } catch (Exception ignored) {
            // nothing saved yet
        }
        byService = m;
        byServiceStamp = stamp;
        return m;
    }

    /**
     * Artwork older than three days (and its sharpness score) leaves the disk cache, so it can't
     * fill the TV's storage. Lists saved under an older cache name go too.
     */
    static void pruneImages(Context c) {
        File[] files = new File(c.getCacheDir(), "tmdb").listFiles();
        long cut = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000;
        for (int i = 0; files != null && i < files.length; i++) {
            if (files[i].lastModified() < cut) files[i].delete();
        }
        // Each title's choice of TMDB artwork is asked again daily, so a logo added since shows.
        if (System.currentTimeMillis() - artAsked > 24 * 60 * 60 * 1000L) {
            ART.clear();
            artAsked = System.currentTimeMillis();
        }
        for (String old : new String[]{"suggestions_" + SHELF_RECS + "_uk13.json", "suggestions_" + SHELF_NONE + "_uk13.json",
                "suggestions_by_service_5.json"}) {
            new File(c.getFilesDir(), old).delete();
        }
    }

    static final String JW_QUERY = "query P($country: Country!, $language: Language!, $first: Int!, $filter: TitleFilter, $sort: PopularTitlesSorting!) {"
            + " popularTitles(country: $country, filter: $filter, first: $first, sortBy: $sort, sortRandomSeed: 0) {"
            + " edges { node { id objectType content(country: $country, language: $language) {"
            + " title originalReleaseYear shortDescription genres { shortName } backdrops { backdropUrl } scoring { imdbScore imdbVotes }"
            + " externalIds { tmdbId } }"
            + " offers(country: $country, platform: WEB) { monetizationType standardWebURL package { technicalName } } } } } }";

    /** What's popular in the UK per service, from JustWatch's public GraphQL endpoint (no key). */
    static List<List<Item>> fetchJustWatch(Context c) throws Exception {
        String t = types(c);
        List<String> kinds = t.equals("both") ? Arrays.asList("tv", "movie") : Arrays.asList(t);
        Set<String> provs = providers(c);
        List<List<Item>> sources = new ArrayList<>();
        Exception err = null;
        for (Provider p : PROVIDERS) {
            if (!provs.contains(String.valueOf(p.id))) continue;
            boolean free = FREE_TO_WATCH.contains(p.id);
            for (String kind : kinds) {
                // One service failing to answer (a timeout, a bad reply) costs only its own shelf.
                try {
                    sources.add(fetchJustWatch(p, kind, free));
                } catch (Exception e) {
                    err = e;
                }
            }
        }
        if (sources.isEmpty() && err != null) throw err;
        return sources;
    }

    /** One service's popular series or films. */
    static List<Item> fetchJustWatch(Provider p, String kind, boolean free) throws Exception {
        // What's worth watching now: trending this week, from the last few years, rated
        // 6.8+ on IMDb by enough people to mean it, and nothing made for children.
        int thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);
        JSONArray money = new JSONArray().put("FLATRATE");
        if (free) money.put("FREE").put("ADS");
        JSONObject filter = new JSONObject()
                .put("packages", new JSONArray().put(p.jwShort))
                .put("objectTypes", new JSONArray().put(kind.equals("tv") ? "SHOW" : "MOVIE"))
                .put("monetizationTypes", money)
                .put("releaseYear", new JSONObject().put("min", thisYear - YEARS))
                .put("imdbScore", new JSONObject().put("min", MIN_SCORE))
                .put("excludeGenres", new JSONArray().put("fml").put("ani"))
                // Popular with UK audiences overall, not with one community: South Asian
                // productions trend in the UK charts but aren't what this home wants.
                .put("excludeProductionCountries", NOT_UK_AUDIENCE);
        JSONObject vars = new JSONObject().put("country", "GB").put("language", "en")
                .put("first", POOL).put("filter", filter).put("sort", "TRENDING");
        JSONObject body = new JSONObject().put("query", JW_QUERY).put("variables", vars);
        JSONObject res = post("https://apis.justwatch.com/graphql", body.toString());
        JSONArray edges = res.getJSONObject("data").getJSONObject("popularTitles").getJSONArray("edges");
        List<Item> list = new ArrayList<>();
        for (int i = 0; i < edges.length() && list.size() < POOL; i++) {
            JSONObject n = edges.getJSONObject(i).getJSONObject("node");
            JSONObject ct = n.getJSONObject("content");
            JSONArray bds = ct.optJSONArray("backdrops");
            if (bds == null || bds.length() == 0) continue;
            JSONObject score = ct.optJSONObject("scoring");
            // Too obscure to judge; films need a wider audience than new British series.
            if (score == null || score.optInt("imdbVotes", 0) < (kind.equals("tv") ? MIN_VOTES : MIN_VOTES_FILM)) continue;
            // The service's own link to the title: for a subscription, the subscription's, never a
            // free sample episode's. A title the subscription doesn't include isn't this service's.
            String link = "";
            boolean sampleOnly = false;
            JSONArray offers = n.optJSONArray("offers");
            for (int k = 0; offers != null && k < offers.length(); k++) {
                JSONObject o = offers.getJSONObject(k);
                if (!p.jwTech.equals(o.getJSONObject("package").optString("technicalName"))) continue;
                sampleOnly = !free && !"FLATRATE".equals(o.optString("monetizationType"));
                if (!sampleOnly) {
                    link = o.optString("standardWebURL");
                    break;
                }
            }
            if (sampleOnly) continue;
            Item it = new Item();
            it.id = Math.abs(n.optString("id").hashCode());
            it.type = kind;
            it.providerId = p.id;
            it.title = cleanTitle(ct.optString("title"));
            it.overview = ct.optString("shortDescription");
            for (int b = 0; b < Math.min(3, bds.length()); b++) {
                it.alts.add("https://images.justwatch.com" + bds.getJSONObject(b).getString("backdropUrl")
                        .replace("{profile}", "s1920").replace("{format}", "jpg"));
            }
            it.backdrop = it.alts.get(0);
            JSONObject ext = ct.optJSONObject("externalIds");
            it.tmdbId = ext == null ? 0 : parseInt(ext.optString("tmdbId"));
            it.logo = "";
            int y = ct.optInt("originalReleaseYear", 0);
            it.year = y > 0 ? String.valueOf(y) : "";
            it.rating = score.optDouble("imdbScore", 0);
            it.genres = jwGenres(ct.optJSONArray("genres"));
            it.link = link;
            list.add(it);
        }
        return list;
    }

    /** JustWatch's genre codes, named as Apple's pages name them. */
    static final Map<String, String> JW_GENRE_NAMES = new LinkedHashMap<>();

    static {
        String[][] table = {{"act", "Action"}, {"ani", "Animation"}, {"cmy", "Comedy"}, {"crm", "Crime"},
                {"doc", "Documentary"}, {"drm", "Drama"}, {"fml", "Family"}, {"fnt", "Fantasy"}, {"hst", "History"},
                {"hrr", "Horror"}, {"msc", "Music"}, {"trl", "Thriller"}, {"rma", "Romance"}, {"scf", "Sci-Fi"},
                {"spt", "Sport"}, {"war", "War"}, {"wsn", "Western"}, {"rly", "Reality"}};
        for (String[] r : table) JW_GENRE_NAMES.put(r[0], r[1]);
    }

    /** The first two genres JustWatch lists: "Crime · Drama". */
    static String jwGenres(JSONArray g) {
        List<String> out = new ArrayList<>();
        for (int i = 0; g != null && i < g.length() && out.size() < 2; i++) {
            String n = JW_GENRE_NAMES.get(g.optJSONObject(i).optString("shortName"));
            if (n != null) out.add(n);
        }
        return String.join(" \u00b7 ", out);
    }

    /** A GET that answers JSON (IMDb's as-you-type suggestions). */
    static JSONObject fetch(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(8000);
        con.setRequestProperty("Accept", "application/json");
        con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android TV)");
        try {
            int code = con.getResponseCode();
            if (code != 200) throw new IllegalStateException("HTTP " + code);
            return new JSONObject(new String(readAll(con.getInputStream()), StandardCharsets.UTF_8));
        } finally {
            con.disconnect();
        }
    }

    static JSONObject post(String url, String json) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(12000);
        con.setDoOutput(true);
        con.setRequestMethod("POST");
        con.setRequestProperty("Content-Type", "application/json");
        con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android TV)");
        try {
            try (OutputStream os = con.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            int code = con.getResponseCode();
            if (code != 200) throw new IllegalStateException("HTTP " + code);
            return new JSONObject(new String(readAll(con.getInputStream()), StandardCharsets.UTF_8));
        } finally {
            con.disconnect();
        }
    }

    static List<List<Item>> fetchTmdb(Context c) throws Exception {
        Map<Integer, String> movieGenres = genres(c, "movie"), tvGenres = genres(c, "tv");
        String t = types(c);
        List<String> kinds = t.equals("both") ? Arrays.asList("tv", "movie") : Arrays.asList(t);
        Set<String> provs = providers(c), langs = languages(c);

        // One popular list per (service, kind), then interleave so every service gets a turn.
        List<List<Item>> sources = new ArrayList<>();
        for (Provider p : PROVIDERS) {
            if (!provs.contains(String.valueOf(p.id))) continue;
            for (String kind : kinds) {
                StringBuilder q = new StringBuilder("/discover/").append(kind)
                        .append("?watch_region=GB&with_watch_monetization_types=flatrate&sort_by=popularity.desc")
                        .append("&language=en-GB&include_adult=false&with_watch_providers=").append(p.id);
                if (!langs.isEmpty()) q.append("&with_original_language=").append(URLEncoder.encode(String.join("|", langs), "UTF-8"));
                JSONArray results = get(c, q.toString()).optJSONArray("results");
                List<Item> list = new ArrayList<>();
                for (int i = 0; results != null && i < results.length() && list.size() < POOL; i++) {
                    JSONObject r = results.getJSONObject(i);
                    String backdrop = r.optString("backdrop_path", "");
                    if (backdrop.isEmpty() || backdrop.equals("null")) continue;
                    Item it = new Item();
                    it.id = r.getInt("id");
                    it.type = kind;
                    it.providerId = p.id;
                    it.title = r.optString(kind.equals("tv") ? "name" : "title");
                    it.overview = r.optString("overview");
                    it.backdrop = backdrop;
                    String date = r.optString(kind.equals("tv") ? "first_air_date" : "release_date", "");
                    it.year = date.length() >= 4 ? date.substring(0, 4) : "";
                    it.rating = r.optDouble("vote_average", 0);
                    it.genres = genreNames(r.optJSONArray("genre_ids"), kind.equals("tv") ? tvGenres : movieGenres);
                    list.add(it);
                }
                sources.add(list);
            }
        }
        return sources;
    }

    /**
     * Title-treatment logo for an item (English preferred), fetched once and cached in the list.
     * Its picture comes onto the disk here too: the carousel asks for each title's logo ahead of
     * its slide, so the slide never waits for the picture to download.
     */
    static String logoFor(Context c, Item it) {
        // A library title's id is a stand-in made from its library id, not TMDB's: asking TMDB
        // with it would waste a request (or fetch another title's logo).
        if (it.logo == null && source(c).equals(SRC_TMDB) && !Jellyfin.isLibraryLink(it.link)) {
            try {
                JSONArray logos = get(c, "/" + it.type + "/" + it.id + "/images?include_image_language=en,null")
                        .optJSONArray("logos");
                it.logo = bestLogo(c, logos);
            } catch (Exception e) {
                it.logo = "";
            }
        }
        String logo = it.logo == null ? "" : it.logo;
        if (!logo.isEmpty()) {
            try {
                download(c, logo, "w500");  // the size the carousel opens it at
            } catch (Exception ignored) {
                // fetched when its slide is shown instead
            }
        }
        return logo;
    }

    static Map<Integer, String> genres(Context c, String kind) {
        File f = new File(c.getFilesDir(), "genres_" + kind + ".json");
        try {
            JSONObject o;
            if (f.exists()) {
                o = new JSONObject(new String(readAll(new FileInputStream(f)), StandardCharsets.UTF_8));
            } else {
                o = get(c, "/genre/" + kind + "/list?language=en");
                save(f, o.toString());
            }
            Map<Integer, String> m = new LinkedHashMap<>();
            JSONArray g = o.optJSONArray("genres");
            for (int i = 0; g != null && i < g.length(); i++) {
                m.put(g.getJSONObject(i).getInt("id"), g.getJSONObject(i).getString("name"));
            }
            return m;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    static String genreNames(JSONArray ids, Map<Integer, String> names) {
        List<String> out = new ArrayList<>();
        for (int i = 0; ids != null && i < ids.length() && out.size() < 2; i++) {
            String n = names.get(ids.optInt(i));
            if (n != null) out.add(n.replace("Action & Adventure", "Action").replace("Sci-Fi & Fantasy", "Sci-Fi"));
        }
        return String.join(" \u00b7 ", out);
    }

    static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * A title's best backdrop on TMDB, where studios upload their key art at full size (often
     * 4K): textless first (no title printed on it; else English), then no wider than 2560 px,
     * then the best rated; at least 1920 px wide. Null without a key, without a match, or offline.
     */
    static String tmdbBackdrop(Context c, String type, int tmdbId) {
        return tmdbArt(c, type, tmdbId)[0];
    }

    /**
     * A title's artwork on TMDB from one request: {backdrop, logo} as full URLs, either null when
     * TMDB has none (or there is no key, or no connection). The logo is the title treatment the
     * title page shows in place of its name.
     */
    static String[] tmdbArt(Context c, String type, int tmdbId) {
        String[] art = new String[2];
        if (tmdbId <= 0 || !hasToken(c)) return art;
        // Each title's answer is kept: Search asks again as you move back and forth, and its
        // title page asks once more.
        String key = type + tmdbId;
        String[] known = ART.get(key);
        if (known != null) return known.clone();
        try {
            JSONObject r = get(c, "/" + ("tv".equals(type) ? "tv" : "movie") + "/" + tmdbId
                    + "/images?include_image_language=null,en");
            JSONArray b = r.optJSONArray("backdrops");
            String best = null;
            double bestScore = -1;
            for (int i = 0; b != null && i < b.length(); i++) {
                JSONObject o = b.getJSONObject(i);
                if (o.optInt("width") < 1920) continue;
                boolean textless = o.isNull("iso_639_1");
                // In tiers: textless first, then near the screen's own width (2560 or less), then
                // best liked. A 4K original wins only when no textless picture of 2560 or less
                // exists: it looks no sharper here, and takes far longer to fetch and open. The
                // likes add up to under 10, so they only ever choose within a tier.
                double score = (textless ? 20 : 0) + (o.optInt("width") <= 2560 ? 10 : 0)
                        + Math.min(o.optDouble("vote_average", 0), 9) + Math.min(o.optInt("vote_count"), 10) * 0.05;
                if (score > bestScore) {
                    bestScore = score;
                    best = o.optString("file_path");
                }
            }
            if (best != null && !best.isEmpty()) art[0] = "https://image.tmdb.org/t/p/original" + best;
            String logo = bestLogo(c, r.optJSONArray("logos"));
            if (!logo.isEmpty()) art[1] = "https://image.tmdb.org/t/p/w500" + logo;
            ART.put(key, art.clone());
        } catch (Exception e) {
            // no artwork from TMDB this time
        }
        return art;
    }

    /** TMDB's artwork answers (tmdbArt), by type and id, while Home is running. */
    static final java.util.Map<String, String[]> ART = new java.util.concurrent.ConcurrentHashMap<>();
    static volatile long artAsked = System.currentTimeMillis();

    /** A TMDB picture at one of its own sizes ("w1280") rather than the original upload. */
    static String tmdbSized(String url, String size) {
        return url == null ? null : url.replace("/t/p/original/", "/t/p/" + size + "/");
    }

    /**
     * The English title logo, else the best liked. Only PNGs: TMDB also has SVG logos, which
     * Android can't open, so they'd leave the title with no logo at all.
     */
    /**
     * The title's logo: English first, then the best liked, skipping any that carry a channel's
     * tagline ("britbox original", "a Netflix series"...) when a clean one exists, since the badge
     * and Open button may name another service (an iPlayer show must never say BritBox). TMDB
     * doesn't say which logos are branded, so the top few are looked at (see brandLine).
     */
    static String bestLogo(Context c, JSONArray logos) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; logos != null && i < logos.length(); i++) {
            JSONObject l = logos.optJSONObject(i);
            if (l != null && l.optString("file_path").endsWith(".png")) list.add(l);
        }
        list.sort((a, b) -> Double.compare(logoScore(b), logoScore(a)));
        if (list.isEmpty()) return "";
        for (int i = 0; i < Math.min(4, list.size()); i++) {
            String path = list.get(i).optString("file_path");
            try {
                File f = download(c, path, "w500");  // the size the carousel opens it at
                // (Measured on the TV, 2026-12-14: about 7 ms to fetch and 7 ms to check a logo.)
                boolean branded = f != null && brandLine(f);
                if (branded) android.util.Log.i("GlassLogo", path + ": tagline, skipped");
                if (f != null && !branded) return path;
            } catch (Exception e) {
                return path;  // can't look at it: take it as it is
            }
        }
        return list.get(0).optString("file_path");  // all branded: the best liked one
    }

    static double logoScore(JSONObject l) {
        return ("en".equals(l.optString("iso_639_1")) ? 100 : 0) + l.optDouble("vote_average", 0);
    }

    /**
     * True when the logo has a thin, short, long-for-its-height line of its own above the title,
     * set apart by clear space: a channel tagline like "britbox original". A stacked title's small
     * word ("THE" over "PITT" or "BUCCANEERS") is short for its height, so it passes.
     */
    static boolean brandLine(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 2;
        Bitmap b = BitmapFactory.decodeFile(f.getPath(), o);
        if (b == null) return false;
        try {
            int w = b.getWidth(), h = b.getHeight();
            int[] row = new int[w];
            List<int[]> bands = new ArrayList<>();  // {top, bottom, left, right}
            int[] cur = null;
            int join = Math.max(2, Math.round(h * 0.03f));
            for (int y = 0; y < h; y++) {
                b.getPixels(row, 0, w, 0, y, w, 1);
                int l = -1, r = -1;
                for (int x = 0; x < w; x++) {
                    if ((row[x] >>> 24) > 40) {
                        if (l < 0) l = x;
                        r = x;
                    }
                }
                if (l < 0) continue;
                if (cur != null && y - cur[1] - 1 <= join) {
                    cur[1] = y;
                    cur[2] = Math.min(cur[2], l);
                    cur[3] = Math.max(cur[3], r);
                } else {
                    cur = new int[]{y, y, l, r};
                    bands.add(cur);
                }
            }
            if (bands.size() < 2) return false;
            int total = bands.get(bands.size() - 1)[1] - bands.get(0)[0] + 1;
            int widest = 0;
            for (int[] band : bands) widest = Math.max(widest, band[3] - band[2]);
            // Only a line above the title, long for its height: "britbox original" or an HBO Max
            // line runs 6 to 8 times as wide as it is tall; a stacked "THE" (The Pitt, The Blame)
            // only 3 to 4, and a subtitle under the title ("PART TWO") is the title's own.
            int[] top = bands.get(0);
            int th = top[1] - top[0] + 1, tw = top[3] - top[2];
            return th <= total * 0.18f && tw <= widest * 0.7f && tw >= th * 5;
        } finally {
            b.recycle();
        }
    }

    /** TMDB GET. Accepts either a v4 read-access token (eyJ\u2026) or a v3 API key. */
    static JSONObject get(Context c, String path) throws Exception {
        String token = prefs(c).getString(K_TOKEN, "").trim();
        if (token.isEmpty()) throw new IllegalStateException("No TMDB token");
        String url = "https://api.themoviedb.org/3" + path;
        boolean bearer = token.startsWith("eyJ");
        if (!bearer) url += (url.contains("?") ? "&" : "?") + "api_key=" + URLEncoder.encode(token, "UTF-8");
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(10000);
        con.setRequestProperty("Accept", "application/json");
        if (bearer) con.setRequestProperty("Authorization", "Bearer " + token);
        try {
            int code = con.getResponseCode();
            if (code != 200) throw new IllegalStateException("TMDB HTTP " + code);
            return new JSONObject(new String(readAll(con.getInputStream()), StandardCharsets.UTF_8));
        } finally {
            con.disconnect();
        }
    }

    // ------------------------------------------------------------------ images

    /** TMDB image (or any image URL), cached on disk, decoded no larger than maxWidth. */
    static Bitmap image(Context c, String path, String size, int maxWidth) {
        if (path == null || path.isEmpty()) return null;
        try {
            File f = download(c, path, size);
            if (f == null) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= maxWidth) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            o.inMutable = true;  // the carousel paints its shades straight onto it, with no copy
            // A full-screen picture wider than the screen (a 2560 px original) is opened at the
            // screen's width, as screenImage does: about half the memory held while it's shown,
            // and drawn about 1:1, so it doesn't shimmer as it pans. Small pictures stay as they are.
            int w = o.outWidth / o.inSampleSize;
            boolean scale = maxWidth >= 1280 && w > maxWidth * 11 / 10;
            if (scale) {
                o.inScaled = true;
                o.inDensity = w;
                o.inTargetDensity = maxWidth;
            }
            Bitmap b = decoded(f, BitmapFactory.decodeFile(f.getPath(), o));
            // The scaling marks the picture with an odd density, which would shrink it wherever
            // it's drawn at a point (the carousel's blurred glass copies are): with no density it
            // draws at its own size, as an unscaled picture does.
            if (scale && b != null) b.setDensity(Bitmap.DENSITY_NONE);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A file that won't open (an error page saved as a picture, a cut-off download) leaves the
     * cache, so it is fetched again next time rather than failing until it's three days old.
     */
    static Bitmap decoded(File f, Bitmap b) {
        if (b == null) f.delete();
        return b;
    }

    /**
     * A full-screen picture (backdrop): opened at about the width given in 16-bit colour (half the
     * memory, and no difference under the dark shades it sits beneath), and handed to the
     * graphics chip here, in the background, so the frame that first shows it doesn't stall.
     */
    static Bitmap screenImage(Context c, String url, int width) {
        try {
            File f = download(c, url, "");
            if (f == null) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= width) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            int w = o.outWidth / o.inSampleSize;
            if (w > width * 11 / 10) {
                o.inScaled = true;
                o.inDensity = w;
                o.inTargetDensity = width;
            }
            return onGpu(decoded(f, BitmapFactory.decodeFile(f.getPath(), o)));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The picture as a GPU-only bitmap, uploaded on this (background) thread. Drawn as it is, a new
     * picture is uploaded in the frame that first shows it, which made that frame miss its slot.
     * Only for pictures that are just shown: their pixels can't be read back.
     */
    static Bitmap onGpu(Bitmap b) {
        if (b == null || android.os.Build.VERSION.SDK_INT < 26) return b;
        Bitmap hw = b.copy(Bitmap.Config.HARDWARE, false);
        if (hw == null) {
            b.prepareToDraw();
            return b;
        }
        b.recycle();
        return hw;
    }

    /** The image's file in the disk cache, downloaded on first use; null when it can't be fetched. */
    static File download(Context c, String path, String size) throws Exception {
        File dir = new File(c.getCacheDir(), "tmdb");
        dir.mkdirs();
        // A full TMDB address is kept under the same name as its short path and size, so a logo
        // looked at when the shelf was fetched (bestLogo) isn't downloaded again for its slide.
        String tmdb = "https://image.tmdb.org/t/p/";
        if (path.startsWith(tmdb) && path.indexOf('/', tmdb.length()) > 0) {
            int cut = path.indexOf('/', tmdb.length());
            size = path.substring(tmdb.length(), cut);
            path = path.substring(cut);
        }
        boolean abs = path.startsWith("http");
        File f = new File(dir, (abs ? "u" + Integer.toHexString(path.hashCode()) : size + "_" + path.replace("/", "")) + ".img");
        if (!f.exists()) {
            HttpURLConnection con = (HttpURLConnection) new URL(abs ? path : "https://image.tmdb.org/t/p/" + size + path).openConnection();
            con.setConnectTimeout(8000);
            con.setReadTimeout(15000);
            try {
                if (con.getResponseCode() != 200) return null;
                // A file of its own: two lanes fetching one picture at once (a title's logo, asked
                // for ahead and by its page) each wrote over the other's half-written copy. The
                // picture goes straight onto the disk as it arrives, never whole in memory (a 4K
                // original is several megabytes), and takes its name only once it's complete.
                File tmp = File.createTempFile(f.getName(), ".part", dir);
                try {
                    try (InputStream in = con.getInputStream(); OutputStream os = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    }
                    if (!tmp.renameTo(f)) tmp.delete();
                } catch (Exception e) {
                    tmp.delete();  // cut off part-way: fetched again next time
                    throw e;
                }
            } finally {
                con.disconnect();
            }
        }
        return f;
    }

    /**
     * False for artwork that was upscaled from a small original (soft and blocky on a 4K screen).
     * JustWatch serves every backdrop at one size, so size can't tell; fine detail can: the edge
     * energy of the centre at full size against the same area at half size. Real detail keeps
     * the ratio around 0.6-1.2; an upscaled image falls to about 0.4.
     */
    static boolean sharp(Context c, String url) {
        return sharpness(c, url) >= 0.55;
    }

    /**
     * Picks the sharpest of a title's first few backdrops (the first is often a soft frame from an
     * episode, the others the show's key art) and says whether it is sharp enough to show.
     */
    static boolean sharp(Context c, Item it) {
        // With a TMDB key, the studio's own artwork at full size; JustWatch's pictures otherwise.
        String[] art = tmdbArt(c, it.type, it.tmdbId);
        if (art[0] != null) {
            it.backdrop = art[0];
            // The title logo came in the same answer: the slide shows it in place of the title in
            // text, as tvOS does (the text stays for titles TMDB has no logo for).
            if (art[1] != null) it.logo = art[1];
            return true;
        }
        if (it.alts.size() < 2) return sharp(c, it.backdrop);
        double best = -1;
        for (int i = 0; i < it.alts.size(); i++) {
            double r = sharpness(c, it.alts.get(i));
            // The first backdrop is JustWatch's own pick: another has to be clearly sharper.
            if (r > best + (i == 0 ? 0 : 0.05)) {
                best = r;
                it.backdrop = it.alts.get(i);
            }
        }
        return best >= 0.55;
    }

    /**
     * The ratio below for one image: 1 when it can't be measured, 0 when it can't be fetched.
     * Each score is kept beside its picture, so the next refresh (every 2 hours, mostly the same
     * popular titles) reads a number instead of decoding and measuring the picture again.
     */
    static double sharpness(Context c, String url) {
        if (url == null || !url.startsWith("http")) return 1;
        // Scored on the 1440 px copy: the threshold was set on that size (1920 px copies of the
        // same art score about 0.1 lower), and it's a smaller download.
        url = url.replace("/s1920/", "/s1440/");
        try {
            File f = download(c, url, "");
            if (f == null) return 0;
            File known = new File(f.getPath() + ".sharp");
            if (known.exists()) {
                try {
                    return Double.parseDouble(new String(readAll(new FileInputStream(known)), StandardCharsets.UTF_8).trim());
                } catch (Exception ignored) {
                    // measured again below
                }
            }
            // The path-and-flag form: the path-only one is Android 12's, and older TVs crash on it.
            android.graphics.BitmapRegionDecoder d = android.graphics.BitmapRegionDecoder.newInstance(f.getPath(), false);
            int w = d.getWidth(), h = d.getHeight();
            android.graphics.Rect r = new android.graphics.Rect(w / 4, h / 4, w * 3 / 4, h * 3 / 4);
            BitmapFactory.Options o = new BitmapFactory.Options();
            Bitmap full = d.decodeRegion(r, o);
            o.inSampleSize = 2;
            Bitmap half = d.decodeRegion(r, o);
            d.recycle();
            double ratio = edges(full) / Math.max(1e-6, edges(half));
            full.recycle();
            half.recycle();
            save(known, String.valueOf(ratio));
            return ratio;
        } catch (Exception e) {
            return 1;  // can't measure: don't drop the title for it
        }
    }

    /** Standard deviation of a 4-neighbour Laplacian over the image's luminance. */
    static double edges(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        float[] y = new float[w * h];
        for (int i = 0; i < px.length; i++) {
            int p = px[i];
            y[i] = 0.299f * ((p >> 16) & 255) + 0.587f * ((p >> 8) & 255) + 0.114f * (p & 255);
        }
        double sum = 0, sq = 0;
        int n = 0;
        for (int j = 1; j < h - 1; j++) {
            for (int i = 1; i < w - 1; i++) {
                int k = j * w + i;
                double l = 4 * y[k] - y[k - 1] - y[k + 1] - y[k - w] - y[k + w];
                sum += l;
                sq += l * l;
                n++;
            }
        }
        double mean = sum / n;
        return Math.sqrt(Math.max(0, sq / n - mean * mean));
    }

    static byte[] readAll(InputStream in) throws Exception {
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    // ------------------------------------------------------------------ deep links

    static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /**
     * Opens the title in its streaming app as directly as the app allows: JustWatch's link to the
     * title on that service first, then the app's own search for it (search intent, then its
     * web-search link), falling back to launching the app, and to its page in the TV's app store when it
     * isn't installed.
     */
    static void open(Context c, Item it) {
        Provider p = it.provider();
        if (p == null) return;
        if (!installed(c, p.pkg())) {
            start(c, FireTv.store(p.usual, p.name));
            return;
        }
        String q = it.title;
        List<Intent> tries = new ArrayList<>();
        if (it.link != null && !it.link.isEmpty()) tries.add(view(it.link, p.pkg()));
        Intent search = new Intent(Intent.ACTION_SEARCH).setPackage(p.pkg()).putExtra(SearchManager.QUERY, q);
        tries.add(search);
        String enc;
        try {
            enc = URLEncoder.encode(q, "UTF-8");
        } catch (Exception e) {
            enc = q;
        }
        switch (p.id) {
            case 8: tries.add(view("https://www.netflix.com/search?q=" + enc, p.pkg())); break;
            case 9: tries.add(view("https://www.primevideo.com/search/?phrase=" + enc, p.pkg())); break;
            case 38: tries.add(view("https://www.bbc.co.uk/iplayer/search?q=" + enc, p.pkg())); break;
            case 350: tries.add(view("https://tv.apple.com/search?term=" + enc, p.pkg())); break;
            case 337: tries.add(view("https://www.disneyplus.com/search?q=" + enc, p.pkg())); break;
            default: break;
        }
        PackageManager pm = c.getPackageManager();
        for (Intent i : tries) {
            if (i.resolveActivity(pm) != null && start(c, i)) return;
        }
        Intent launch = launchIntent(c, p.pkg());
        if (launch != null) start(c, launch);
    }

    /** The app's TV launch intent, or its phone one for apps without a TV banner; null if neither. */
    static Intent launchIntent(Context c, String pkg) {
        PackageManager pm = c.getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        return i != null ? i : pm.getLaunchIntentForPackage(pkg);
    }

    /** Apps the Guide last opened on a channel or programme, which they'd still be showing (GuideActivity.open). */
    private static SharedPreferences onChannel(Context c) {
        return c.getSharedPreferences("on_channel", Context.MODE_PRIVATE);
    }

    static void leftOnChannel(Context c, String pkg, boolean on) {
        if (on) onChannel(c).edit().putBoolean(pkg, true).apply();
        else if (onChannel(c).contains(pkg)) onChannel(c).edit().remove(pkg).apply();
    }

    /**
     * An app's own start, from its card or button. One the Guide left on a channel starts afresh, at
     * its front page: Android would otherwise only bring it back as it was, playing live TV.
     */
    static Intent atStart(Context c, Intent launch) {
        String pkg = launch == null ? null : launch.getComponent() != null ? launch.getComponent().getPackageName() : launch.getPackage();
        if (pkg == null || !onChannel(c).contains(pkg)) return launch;
        leftOnChannel(c, pkg, false);
        return new Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
    }

    static Intent view(String url, String pkg) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg);
    }

    static boolean start(Context c, Intent i) {
        try {
            c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
