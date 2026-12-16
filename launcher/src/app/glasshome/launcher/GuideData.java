package app.glasshome.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Guide's listings: Freely's own London guide (the channels on Freely for a London address,
 * and seven days either side of today), the same data its web guide shows. Only the channels
 * whose broadcaster's app plays them are kept, as those are the ones the Guide can open. Fetched
 * a day at a time and kept on disk (those channels' part of it only); a day is fetched again when
 * its copy is four hours old.
 */
final class GuideData {
    private GuideData() { }

    static final String API = "https://www.freely.co.uk/api/";
    /** Freely's network for a London postcode (its web guide's default region). */
    static final String NID = "64865";
    static final TimeZone LONDON = TimeZone.getTimeZone("Europe/London");
    static final long MIN = 60_000L, HOUR = 60 * MIN, DAY = 24 * HOUR;
    /** How far back and forward the guide goes, as Freely's does. */
    static final int DAYS_BACK = 7, DAYS_AHEAD = 7;
    static final long FRESH_MS = 4 * HOUR;

    /** The broadcasters whose own apps play their channels, live and on demand: owner, app, app name. */
    static final String[][] APPS = {
            {"BBC", "bbc.iplayer.android", "BBC iPlayer"},
            {"ITV PLC", "air.ITVMobilePlayer", "ITVX"},
            {"Channel4", "com.channel4.ondemand", "Channel 4"},
            {"Channel 5 Broadcasting Ltd", "com.channel5.my5", "My5"},
    };

    static final class Channel {
        String id, name, logo, live, pkg, app;
        int number;
        /** Its programmes, in time order, from every day fetched so far. */
        final List<Show> shows = new ArrayList<>();
    }

    static final class Show {
        String title, subtitle, image, catchUp;
        /** Freeview's subject: 1 film, 2 news and factual, 3 entertainment, 4 sport, 5 children's, 7 lifestyle, 8 drama (0 unknown). */
        int genre;
        /** Freely's id for it, for what it's about (about()). */
        String programId;
        long start, end;
        /** Its times as the guide shows them (21:00, and 21:00 to 22:30): made once, not every frame. */
        String startText, times;
        Channel channel;
        /** Catch-up: from when until when it can be watched in the channel's app. */
        long availableFrom, availableTo;

        boolean onNow(long now) {
            return start <= now && now < end;
        }

        boolean watchable(long now) {
            return catchUp != null && availableFrom <= now && now < availableTo;
        }
    }

    // ---------------------------------------------------------------- days

    /** Midnight in London on the day of t. */
    static long dayStart(long t) {
        Calendar c = Calendar.getInstance(LONDON, Locale.UK);
        c.setTimeInMillis(t);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** The midnight n days after the one given (days aren't always 24 hours: the clocks change). */
    static long addDays(long midnight, int n) {
        Calendar c = Calendar.getInstance(LONDON, Locale.UK);
        c.setTimeInMillis(midnight);
        c.add(Calendar.DAY_OF_MONTH, n);
        return c.getTimeInMillis();
    }

    /** A date format in London's time. */
    static SimpleDateFormat format(String pattern) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.UK);
        f.setTimeZone(LONDON);
        return f;
    }

    // ---------------------------------------------------------------- channels

    /** The channels the Guide can open, in channel-number order; from disk when fresh. */
    static List<Channel> channels(Context c) throws Exception {
        return load(new File(c.getFilesDir(), "guide_channels.json"), DAY, API + "channel-list?nid=" + NID, GuideData::parseChannels);
    }

    static List<Channel> parseChannels(String json) throws Exception {
        JSONArray a = new JSONObject(json).getJSONObject("data").getJSONArray("services");
        List<Channel> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject s = a.getJSONObject(i);
            if (!"tv".equals(s.optString("origination_type"))) continue;
            String[] app = app(s.optString("owner"));
            if (app == null) continue;
            JSONObject web0 = s.optJSONObject("streams") == null ? null : s.optJSONObject("streams").optJSONObject("web");
            // Only channels their app can open on that channel: Freely gives those a live link. The
            // others (+1s, the apps' own streaming-only channels) only opened the app's home.
            if (web0 == null || !web0.optBoolean("live") || web0.optString("url", "").isEmpty()) continue;
            // Regional BBC One and Two (750 up) are London's own live stream again.
            if (s.optInt("logical_channel_number") >= 700) continue;
            Channel ch = new Channel();
            ch.id = s.optString("service_id");
            ch.name = s.optString("title");
            ch.number = s.optInt("logical_channel_number");
            ch.pkg = app[1];
            ch.app = app[2];
            JSONObject img = s.optJSONObject("images");
            ch.logo = img == null ? null : img.optString("16x9_white", null);
            JSONObject web = s.optJSONObject("streams") == null ? null : s.optJSONObject("streams").optJSONObject("web");
            ch.live = web != null && web.optBoolean("live") ? web.optString("url", null) : null;
            out.add(ch);
        }
        Collections.sort(out, (x, y) -> Integer.compare(x.number, y.number));
        // One row per live stream: the lowest number keeps it.
        Set<String> seen = new HashSet<>();
        for (java.util.Iterator<Channel> it = out.iterator(); it.hasNext(); ) {
            if (!seen.add(it.next().live)) it.remove();
        }
        return out;
    }

    static String[] app(String owner) {
        for (String[] a : APPS) if (a[0].equals(owner)) return a;
        return null;
    }

    // ---------------------------------------------------------------- listings

    /**
     * The start of a day's copy on disk. Each holds only the kept channels' part of Freely's day,
     * about a quarter of it; copies under the older name held every channel, and prune drops them.
     */
    static final String DAY_FILE = "guide2_";

    static File dayFile(Context c, long midnight) {
        return new File(c.getCacheDir(), DAY_FILE + midnight / 1000 + ".json");
    }

    /**
     * One day's programmes (the day starting at midnight) for the channels given, by channel id; from
     * disk when fresh. The copy kept is just those channels' part of the day, and says which channels
     * it was cut to: one cut before a channel joined the list is fetched again (and still used offline).
     */
    static Map<String, List<Show>> day(Context c, long midnight, List<Channel> channels) throws Exception {
        Set<String> keep = new HashSet<>();
        for (Channel ch : channels) keep.add(ch.id);
        File f = dayFile(c, midnight);
        // A day that is over doesn't change, but its catch-up does: kept for a day, then fetched again.
        long now = System.currentTimeMillis();
        boolean past = addDays(midnight, 1) < now;
        JSONObject copy = null;
        if (fresh(f, past ? DAY : FRESH_MS)) {
            try {
                copy = new JSONObject(read(f));
                if (covers(copy, keep)) return parseDay(copy, keep);
            } catch (Exception bad) {
                f.delete();  // a copy that doesn't read: fetched again
                copy = null;
            }
        }
        try {
            // Kept only once it reads, as load() does.
            JSONObject got = trimDay(new JSONObject(get(API + "tv-guide?nid=" + NID + "&start=" + midnight / 1000)), keep);
            Map<String, List<Show>> out = parseDay(got, keep);
            Suggestions.save(f, got.toString());
            return out;
        } catch (Exception e) {
            if (copy == null) {
                if (!f.exists()) throw e;
                copy = new JSONObject(read(f));
            }
            return parseDay(copy, keep);  // offline: the last copy
        }
    }

    /** Freely's day cut to the channels kept, as it's saved: their programmes, and which channels those are. */
    static JSONObject trimDay(JSONObject day, Set<String> keep) throws Exception {
        JSONArray progs = day.getJSONObject("data").getJSONArray("programs"), kept = new JSONArray();
        for (int i = 0; i < progs.length(); i++) {
            JSONObject p = progs.optJSONObject(i);
            if (p != null && keep.contains(p.optString("service_id"))) kept.put(p);
        }
        return new JSONObject().put("data", new JSONObject().put("programs", kept)).put("kept", new JSONArray(keep));
    }

    /** Whether a saved day was cut to every channel wanted. */
    static boolean covers(JSONObject copy, Set<String> keep) {
        JSONArray had = copy.optJSONArray("kept");
        if (had == null) return false;
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < had.length(); i++) ids.add(had.optString(i));
        return ids.containsAll(keep);
    }

    /** BBC's "subtitle" is often just the date (1/12/2026); that's on screen already. */
    static final Pattern BBC_DATE_AT_END = Pattern.compile("[:\\-\u2013]?\\s*\\d{1,2}/\\d{1,2}/\\d{4}$");

    /** A day's programmes by channel id, for the channels kept: the others' programmes aren't read. */
    static Map<String, List<Show>> parseDay(JSONObject day, Set<String> keep) throws Exception {
        Map<String, List<Show>> out = new HashMap<>();
        JSONArray progs = day.getJSONObject("data").getJSONArray("programs");
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.UK), hm = format("HH:mm");
        // Each time of day is written once: most are one programme's end and the next one's start, on many channels.
        Map<Long, String> clock = new HashMap<>();
        for (int i = 0; i < progs.length(); i++) {
            JSONObject p = progs.getJSONObject(i);
            String id = p.optString("service_id");
            if (!keep.contains(id)) continue;
            JSONArray events = p.optJSONArray("events");
            if (events == null) continue;
            List<Show> list = new ArrayList<>();
            for (int k = 0; k < events.length(); k++) {
                JSONObject e = events.getJSONObject(k);
                Show s = new Show();
                try {
                    s.start = iso.parse(e.getString("start_time")).getTime();
                } catch (Exception bad) {
                    continue;
                }
                s.end = s.start + duration(e.optString("duration"));
                if (s.end <= s.start) continue;
                s.startText = clock(s.start, hm, clock);
                s.times = s.startText + " \u2013 " + clock(s.end, hm, clock);
                s.title = e.optString("main_title");
                String g = e.optString("genre", "");
                int colon = g.lastIndexOf(':');
                try {
                    s.genre = colon < 0 ? 0 : (int) Double.parseDouble(g.substring(colon + 1));
                } catch (NumberFormatException bad) {
                    s.genre = 0;
                }
                String pid = e.optString("program_id", "");
                s.programId = pid.isEmpty() ? null : pid;
                // Without BBC's date ("Late News: 16/12/2026" is "Late News"; the date alone is nothing),
                // and not the title again (films repeat it there).
                String sub = BBC_DATE_AT_END.matcher(e.optString("secondary_title", "")).replaceFirst("").trim();
                s.subtitle = sub.equalsIgnoreCase(s.title) ? "" : sub;
                String img = e.optString("image_url", "");
                if (img.isEmpty()) img = e.optString("fallback_image_url", "");
                s.image = img.isEmpty() ? null : img.replace("http://", "https://");
                JSONObject od = e.optJSONObject("on_demand");
                if (od != null) {
                    JSONObject tv = od.optJSONObject("player_links") == null ? null : od.optJSONObject("player_links").optJSONObject("tv");
                    s.catchUp = tv == null ? null : tv.optString("program_url", null);
                    try {
                        s.availableFrom = iso.parse(od.getString("start_of_availability")).getTime();
                        s.availableTo = iso.parse(od.getString("end_of_availability")).getTime();
                    } catch (Exception bad) {
                        s.catchUp = null;
                    }
                }
                list.add(s);
            }
            out.put(id, list);
        }
        return out;
    }

    /** A time as the guide writes it (21:00), made once per parse for each time met. */
    static String clock(long t, SimpleDateFormat hm, Map<Long, String> made) {
        String text = made.get(t);
        if (text == null) made.put(t, text = hm.format(new Date(t)));
        return text;
    }

    static final Pattern ISO_DURATION = Pattern.compile("P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?");

    /** An ISO 8601 duration (PT1H30M) in milliseconds. */
    static long duration(String d) {
        Matcher m = ISO_DURATION.matcher(d == null ? "" : d);
        if (!m.matches()) return 0;
        long s = 0;
        if (m.group(1) != null) s += Long.parseLong(m.group(1)) * 86400;
        if (m.group(2) != null) s += Long.parseLong(m.group(2)) * 3600;
        if (m.group(3) != null) s += Long.parseLong(m.group(3)) * 60;
        if (m.group(4) != null) s += Long.parseLong(m.group(4));
        return s * 1000;
    }

    /**
     * What a programme is about: Freely's short and medium descriptions ("" where it has none), from
     * the programme request its own guide makes as a programme is opened (0.1 to 0.4 s); third, the
     * access marks the broadcaster ends them with (S, AD, SL, HD), comma-separated.
     */
    static String[] about(Show s) throws Exception {
        JSONArray found = new JSONObject(get(API + "program?pid=" + java.net.URLEncoder.encode(s.programId, "UTF-8")
                + "&sid=" + s.channel.id)).getJSONObject("data").optJSONArray("programs");
        JSONObject words = found == null || found.length() == 0 ? null : found.getJSONObject(0).optJSONObject("synopsis");
        if (words == null) return new String[]{"", "", ""};
        String sh = words.optString("short", ""), md = words.optString("medium", "");
        return new String[]{plain(sh), plain(md), marks(md.isEmpty() ? sh : md)};
    }

    static final Pattern MARKS = Pattern.compile("\\[([A-Z0-9, /]{1,12})\\]");

    /** The access marks at the end of a description ([S,HD] [AD]): "S,HD,AD". */
    static String marks(String words) {
        Matcher m = MARKS.matcher(words);
        List<String> found = new ArrayList<>();
        while (m.find()) {
            for (String part : m.group(1).split("[,/ ]+")) {
                if (!part.isEmpty() && !found.contains(part)) found.add(part);
            }
        }
        return android.text.TextUtils.join(",", found);
    }

    /** A description without the access marks broadcasters end it with ([S,HD], [AD], [SL]). */
    static String plain(String words) {
        return words.replaceAll("(\\s*\\[[A-Z0-9, /]{1,12}\\])+\\s*$", "").trim();
    }

    /** Adds a day's programmes to the channels, leaving out any already there (a day's edges overlap). */
    static void merge(List<Channel> channels, Map<String, List<Show>> day) {
        for (Channel ch : channels) {
            List<Show> add = day.get(ch.id);
            if (add == null || add.isEmpty()) continue;
            List<Show> all = ch.shows;
            for (Show s : add) {
                boolean have = false;
                for (Show o : all) {
                    if (o.start == s.start) {
                        have = true;
                        break;
                    }
                }
                if (have) continue;
                s.channel = ch;
                all.add(s);
            }
            Collections.sort(all, (x, y) -> Long.compare(x.start, y.start));
        }
    }

    /** Old days' copies, no longer in the guide's range, and copies under an older name (every channel's day). */
    static void prune(Context c) {
        long oldest = addDays(dayStart(System.currentTimeMillis()), -DAYS_BACK - 1) / 1000;
        File[] files = c.getCacheDir().listFiles((d, n) -> n.startsWith("guide") && n.endsWith(".json"));
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            long t = -1;
            if (n.startsWith(DAY_FILE)) {
                try {
                    t = Long.parseLong(n.substring(DAY_FILE.length(), n.length() - 5));
                } catch (NumberFormatException e) {
                    // not a day's copy: dropped
                }
            }
            if (t < oldest) f.delete();
        }
    }

    // ---------------------------------------------------------------- network and disk

    interface Parse<T> {
        T from(String json) throws Exception;
    }

    /**
     * The copy on disk while it's fresh, else fetched; the last copy when offline. A reply is kept
     * only once it reads (an empty or broken one would otherwise be the copy for hours), and a
     * fresh copy that doesn't read is thrown away and fetched again.
     */
    static <T> T load(File f, long freshFor, String url, Parse<T> parse) throws Exception {
        if (fresh(f, freshFor)) {
            try {
                return parse.from(read(f));
            } catch (Exception bad) {
                f.delete();
            }
        }
        try {
            String json = get(url);
            T out = parse.from(json);
            Suggestions.save(f, json);
            return out;
        } catch (Exception e) {
            if (!f.exists()) throw e;
            return parse.from(read(f));  // offline: the last copy
        }
    }

    static boolean fresh(File f, long ms) {
        return f.exists() && System.currentTimeMillis() - f.lastModified() < ms;
    }

    static String read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(Suggestions.readAll(in), StandardCharsets.UTF_8);
        }
    }

    static String get(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(20000);
        // Freely's guide answers browsers: an app's default agent gets an empty reply.
        con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36");
        con.setRequestProperty("Accept", "application/json");
        try {
            if (con.getResponseCode() != 200) throw new java.io.IOException("HTTP " + con.getResponseCode());
            return new String(Suggestions.readAll(con.getInputStream()), StandardCharsets.UTF_8);
        } finally {
            con.disconnect();
        }
    }

    /** A Freely picture at a width: its server wants one, and only 100, 200, 400 or 800. */
    static String sized(String url, int width) {
        return url == null ? null : url + (url.contains("?") ? "&" : "?") + "w=" + width;
    }
}
