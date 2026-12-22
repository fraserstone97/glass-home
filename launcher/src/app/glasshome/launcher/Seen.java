package app.glasshome.launcher;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which titles the Top Shelf has shown, and when, so it can rest a title before suggesting it
 * again. Without this a service with little to offer (a dozen titles, with the same share of the
 * mix as a service with hundreds) brings the same few back for weeks.
 */
final class Seen {

    static final long DAY_MS = 24L * 60 * 60 * 1000;
    /** A title shown on this many days... */
    static final int DAYS_SHOWN = 2;
    /** ...stays away for this long, when there's anything else to show. */
    static final long REST_MS = 30 * DAY_MS;
    /** Kept a little longer than the rest, then forgotten. */
    static final long KEEP_MS = 60 * DAY_MS;

    /** One title: the last time it was on screen, and on how many different days since its last rest. */
    static final class Entry {
        long last;
        int days;
    }

    private static Map<String, Entry> seen;

    private Seen() {
    }

    static String key(String title) {
        return title == null ? "" : title.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), "shelf_seen.json");
    }

    static synchronized Map<String, Entry> all(Context c) {
        if (seen != null) return seen;
        Map<String, Entry> m = new HashMap<>();
        try (FileInputStream in = new FileInputStream(file(c))) {
            JSONObject o = new JSONObject(new String(Suggestions.readAll(in), StandardCharsets.UTF_8));
            for (Iterator<String> k = o.keys(); k.hasNext(); ) {
                String t = k.next();
                JSONObject v = o.getJSONObject(t);
                Entry e = new Entry();
                e.last = v.optLong("last");
                e.days = v.optInt("days", 1);
                m.put(t, e);
            }
        } catch (Exception ignored) {
            // nothing shown yet
        }
        return seen = m;
    }

    /** A title has come up on screen (call off the UI thread). Written once a day per title. */
    static synchronized void shown(Context c, String title) {
        Map<String, Entry> m = all(c);
        long now = System.currentTimeMillis();
        if (!note(m, key(title), now)) return;
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, Entry> e : m.entrySet()) {
                o.put(e.getKey(), new JSONObject().put("last", e.getValue().last).put("days", e.getValue().days));
            }
            Suggestions.save(file(c), o.toString());
        } catch (Exception ignored) {
            // still remembered until Home restarts
        }
    }

    /** Counts a showing; false when it was already counted today. */
    static boolean note(Map<String, Entry> m, String key, long now) {
        if (key.isEmpty()) return false;
        Entry e = m.get(key);
        // (A clock put back leaves "last" in the future: counted afresh.)
        if (e != null && e.last <= now && day(e.last) == day(now)) return false;
        if (e == null || e.last > now || now - e.last >= REST_MS) m.put(key, e = new Entry());
        e.last = now;
        e.days++;
        for (Iterator<Entry> i = m.values().iterator(); i.hasNext(); ) if (now - i.next().last > KEEP_MS) i.remove();
        return true;
    }

    private static long day(long t) {
        return (t + java.util.TimeZone.getDefault().getOffset(t)) / DAY_MS;
    }

    /** Whether a title has had its showings and is having its rest. */
    static boolean resting(Entry e, long now) {
        return e != null && e.days >= DAYS_SHOWN && e.last <= now && now - e.last < REST_MS;
    }

    /**
     * The titles to offer first, first: those not resting, in the order given, then the resting
     * ones, longest away first, for a service that has nothing else.
     */
    static List<String> order(List<String> titles, Map<String, Entry> m, long now) {
        List<String> fresh = new ArrayList<>(), rest = new ArrayList<>();
        for (String t : titles) (resting(m.get(key(t)), now) ? rest : fresh).add(t);
        Collections.sort(rest, (a, b) -> Long.compare(m.get(key(a)).last, m.get(key(b)).last));
        fresh.addAll(rest);
        return fresh;
    }

    /**
     * Picks up to max for the mix: a title from each service in turn, resting ones only once every
     * service has run out of others. sources: each service's titles, as order() puts them.
     */
    static List<int[]> mix(List<List<String>> sources, Map<String, Entry> m, long now, int perSource, int max, Pick ok) {
        List<int[]> out = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (int pass = 0; pass < 2 && out.size() < max; pass++) {
            int[] at = new int[sources.size()];
            for (int round = 0; round < perSource && out.size() < max; round++) {
                for (int s = 0; s < sources.size() && out.size() < max; s++) {
                    List<String> l = sources.get(s);
                    while (at[s] < l.size()) {
                        int i = at[s]++;
                        String k = key(l.get(i));
                        if (resting(m.get(k), now) != (pass == 1) || used.contains(k) || !ok.take(s, i)) continue;
                        used.add(k);
                        out.add(new int[]{s, i});
                        break;
                    }
                }
            }
        }
        return out;
    }

    /** Whether a title can be used (its artwork is good enough). */
    interface Pick {
        boolean take(int source, int index);
    }
}
