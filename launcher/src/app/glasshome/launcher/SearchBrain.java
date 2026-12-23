package app.glasshome.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import app.glasshome.launcher.SearchActivity.Result;

/**
 * What Search understands. A query is first read like a sentence: spoken filler goes ("search for",
 * "show me", "play"), and the useful parts are taken out — a service ("on Netflix"), a year
 * ("Dune 2021"), a season ("series 2"), a kind ("films", "shows"), genres ("comedies", "scary
 * films"), freshness ("new", "best") and people ("films with Tom Hardy"). What's left is the title.
 *
 * Then it answers in shelves, the way the Apple TV app does: Top Results for the title (matched
 * word by word, forgiving UK/US spelling and typos) followed by titles related to a clear match,
 * the films and series of an actor or director, or a genre to browse when that's what was asked
 * for. Everything is kept to what UK viewers watch and can watch here.
 */
final class SearchBrain {

    static final int MAX = 18;
    /** Top Results holds up to this many: the title asked for, then related ones (Apple's shows 1 to 20). */
    static final int TOP_MAX = 20;

    /** One shelf of answers. */
    static final class Shelf {
        final String heading;
        final List<Result> items;
        /** For an actor's or director's shelf, their name (a search suggestion). */
        String person;

        Shelf(String heading, List<Result> items) {
            this.heading = heading;
            this.items = items;
        }
    }

    // ---------------------------------------------------------------- reading the query

    static final class Query {
        String text = "";
        /** The whole request with the spoken filler gone, for when a reading doesn't pan out. */
        String full = "";
        /** The title with the year said in it, for titles named after one (Blade Runner 2049). */
        String titleYear;
        Suggestions.Provider service;
        int year, yearMin, yearMax;
        /** "80s" for a decade, for the shelf's name. */
        String decade;
        /** "movie", "tv" or null for either. */
        String type;
        /** The genres asked for, in the order they were said ("horror comedies"). */
        final List<Genre> genres = new ArrayList<>();
        boolean fresh, best, person;
        /** "directed by" (true), "starring" (false), or just a name (null: whatever they're known for). */
        Boolean directed;
        /** "films like Inception": text is the title to go by. */
        boolean like;
        /** "films about sharks": the subject, and how it was put ("About", "Set in"). */
        String about, aboutWord;
        /** The subject was only implied ("zombie films"): it may be a title or someone's name too. */
        boolean implicit;
        /** A whole request searched as a title just in case ("films about sharks"): not one to retry for typos. */
        boolean worded;
        /** Spoken filler taken off the front ("search", "hey"), which may be a title's own first word (Search Party). */
        String lead = "";

        /** What its answer is kept by: the request as read, the filler too (Search Party isn't Party). */
        String key() {
            return lead.isEmpty() ? full : lead + " " + full;
        }
        /** Nothing left but genres, kind, decade and freshness: browse rather than search. */
        boolean browse() {
            return text.isEmpty() && about == null && !like;
        }

        /** The age ratings asked for (kids', family), or null. */
        String[] ages() {
            for (Genre g : genres) if (g.ages != null) return g.ages;
            return null;
        }

        boolean has(String code) {
            for (Genre g : genres) for (String c : g.codes) if (c.equals(code)) return true;
            return false;
        }
    }

    static final String[] LEAD = {"can you", "could you", "would you", "please", "hey", "ok", "okay", "i want to watch",
            "i wanna watch", "i'd like to watch", "let's watch", "lets watch", "i'm looking for", "im looking for",
            "search for", "search", "find me", "find", "look for", "look up", "show me", "get me", "put on",
            "recommend me", "recommend", "suggest", "what's", "whats", "what is", "what are", "is there", "are there",
            "have you got", "do you have", "watch", "play", "open", "start", "launch", "go to", "some", "something",
            "any", "anything"};

    /** Words that only describe what's wanted: with nothing else, the query is a browse. */
    static final Set<String> DESCRIBE = new HashSet<>(Arrays.asList(
            "the", "a", "an", "to", "watch", "some", "something", "anything", "any", "all", "on", "for", "me", "and",
            "of", "or", "should", "i", "we", "tonight", "today", "this", "weekend", "evening", "is", "there", "are",
            "what", "whats", "stuff", "things", "good", "his", "her", "their", "old", "classic", "classics"));

    /**
     * A genre as people say it, with JustWatch's codes for it. A title fits when it has all of them
     * (true crime is crime and documentary) or, for an "any" genre, one of them. Its names go in
     * shelf headings: "True Crime Documentaries", "Kids' Films".
     */
    static final class Genre {
        final String[] words, codes;
        final boolean all;
        final String adj, plural;
        /** UK age ratings it's limited to: kids' means U and PG, not South Park. */
        String[] ages;

        Genre ages(String... ages) {
            this.ages = ages;
            return this;
        }

        Genre(String words, boolean all, String adj, String plural, String... codes) {
            this.words = words.split("\\|");
            this.all = all;
            this.adj = adj;
            this.plural = plural;
            this.codes = codes;
        }

        boolean fits(List<String> have) {
            int n = 0;
            for (String c : codes) if (have.contains(c)) n++;
            return all ? n == codes.length : n > 0;
        }
    }

    /** Longer phrases first, so "true crime" is read before "crime". */
    static final List<Genre> GENRES = Arrays.asList(
            new Genre("true crime", true, "True Crime", "True Crime", "crm", "doc"),
            new Genre("romantic comedies|romantic comedy|rom coms|rom com|romcoms|romcom", true, "Romantic Comedy", "Romcoms", "rma", "cmy"),
            new Genre("science fiction|sci fi|scifi", false, "Sci-Fi", "Sci-Fi", "scf"),
            new Genre("comedies|comedy|funny|sitcoms|sitcom|feel good", false, "Comedy", "Comedies", "cmy"),
            new Genre("horrors|horror|scary|spooky", false, "Horror", "Horror", "hrr"),
            new Genre("thrillers|thriller|mysteries|mystery|suspense", false, "Thriller", "Thrillers", "trl"),
            new Genre("crime", false, "Crime", "Crime", "crm"),
            new Genre("dramas|drama", false, "Drama", "Dramas", "drm"),
            new Genre("documentaries|documentary|docs", false, "Documentary", "Documentaries", "doc"),
            new Genre("romance|romantic", false, "Romantic", "Romance", "rma"),
            new Genre("fantasy", false, "Fantasy", "Fantasy", "fnt"),
            new Genre("action|adventure", false, "Action", "Action", "act"),
            new Genre("cartoons|cartoon", false, "Cartoon", "Cartoons", "ani").ages("U", "PG", "12"),
            new Genre("animated|animation", false, "Animated", "Animation", "ani"),
            new Genre("kids|kid|childrens|children", false, "Kids'", "Kids' Films and Series", "fml").ages("U", "PG"),
            new Genre("family", false, "Family", "Family Films and Series", "fml").ages("U", "PG", "12A", "12"),
            new Genre("reality", false, "Reality", "Reality TV", "rly"),
            new Genre("war", false, "War", "War", "war"),
            new Genre("westerns|western", false, "Western", "Westerns", "wsn"),
            new Genre("history|historical|period", false, "Period", "Period Dramas", "hst"),
            new Genre("sports|sport", false, "Sport", "Sport", "spt"),
            new Genre("musicals|musical|music", false, "Music", "Music", "msc"));

    static Genre genre(String word) {
        for (Genre g : GENRES) for (String w : g.words) if (w.equals(word)) return g;
        return null;
    }

    /** JustWatch's codes, rarest first: a browse asks for the rarest and checks the rest itself. */
    static final List<String> RARE = Arrays.asList("doc", "rma", "hrr", "wsn", "war", "msc", "spt", "ani", "fml",
            "rly", "scf", "fnt", "hst", "trl", "crm", "act", "cmy", "drm");

    /** The heading words for the genres asked for: "True Crime Documentaries", "Comedy Films". */
    static String genreName(Query q, String kind) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < q.genres.size(); i++) {
            Genre g = q.genres.get(i);
            String part = i == q.genres.size() - 1 && kind.isEmpty() ? g.plural : g.adj;
            if (b.indexOf(part) >= 0) continue;
            b.append(b.length() > 0 ? " " : "").append(part);
        }
        return (b + " " + kind).trim();
    }

    /** Spoken and typed names for each service. */
    static final String[][] SERVICES = {
            {"netflix", "8"}, {"prime video", "9"}, {"amazon prime", "9"}, {"prime", "9"}, {"amazon", "9"},
            {"disney plus", "337"}, {"disney+", "337"}, {"disney", "337"}, {"apple tv plus", "350"}, {"apple tv", "350"},
            {"bbc iplayer", "38"}, {"iplayer", "38"}, {"the bbc", "38"}, {"bbc", "38"}, {"itvx", "41"}, {"itv x", "41"},
            {"itv", "41"}, {"channel 4", "103"}, {"channel four", "103"}, {"now tv", "39"}, {"now", "39"},
            {"sky", "39"}, {"hbo max", "1899"}, {"hbo", "1899"}, {"max", "1899"}, {"paramount plus", "531"},
            {"paramount", "531"}};

    static final java.util.regex.Pattern LIKE = java.util.regex.Pattern.compile(
            "^(?:(?:(films?|movies?|shows?|series|tv shows?|programmes?|documentar(?:y|ies)|something|anything|stuff|others?|titles?)"
                    + " (?:just |a bit |kind of |a little )?(?:like|similar to))|similar to|more like) (.+)$");
    static final java.util.regex.Pattern PERSON = java.util.regex.Pattern.compile(
            "^(?:(.*?) )?(with|starring|featuring|directed by|by) (.+)$");
    static final java.util.regex.Pattern ABOUT = java.util.regex.Pattern.compile("^(.+?) (about|set in|based on) (.+)$");
    static final java.util.regex.Pattern YEAR = java.util.regex.Pattern.compile(" (from |in )?((19[2-9]|20[0-4])\\d) ");
    static final java.util.regex.Pattern DECADE = java.util.regex.Pattern.compile(
            " (?:(?:from|in) )?(?:the )?(?:(19[2-9]0s|20[0-2]0s|[2-9]0s|00s|noughties)|(twenties|thirties|forties|fifties|sixties|seventies|eighties|nineties)) ");
    static final Set<String> OCCASIONS = new HashSet<>(Arrays.asList("christmas", "xmas", "halloween", "easter",
            "valentines", "bonfire night", "new year", "summer", "winter"));
    /** A plural kind at the end ("zombie films"); not "series" or "show", which name programmes too. */
    static final java.util.regex.Pattern PLURAL_KIND = java.util.regex.Pattern.compile(
            " (films|movies|shows|programmes|documentaries) $");
    static final String[] TENS = {"twenties", "thirties", "forties", "fifties", "sixties", "seventies", "eighties", "nineties"};

    // The patterns below are compiled once: read() runs on every key pressed, and the matching
    // further down on every title found.
    /** Anything in a request but letters, digits, apostrophes and spaces. */
    static final java.util.regex.Pattern NOT_SAID = java.util.regex.Pattern.compile("[^a-z0-9' ]");
    static final java.util.regex.Pattern SPACES = java.util.regex.Pattern.compile("\\s+");
    /** Words that only say what kind of "like" was asked for: no kind at all. */
    static final java.util.regex.Pattern ANY_KIND = java.util.regex.Pattern.compile("something|anything|stuff|others?|titles?");
    /** "the latest episode of", "season 2 of" at the start. */
    static final java.util.regex.Pattern EPISODE_OF = java.util.regex.Pattern.compile(
            "^ (?:the )?(?:(?:latest|newest|new|last|next|first) )?(?:episode|season|series)(?: \\d+)? of ");
    /** "season 2", "series three", "part 1" anywhere. */
    static final java.util.regex.Pattern SEASON = java.util.regex.Pattern.compile(
            " (season|series|episode|part) (\\d+|one|two|three|four|five|six|seven|eight|nine|ten) ");
    /** A kind at the end of the title a "like" is about ("slow horses series"). */
    static final java.util.regex.Pattern LIKE_KIND = java.util.regex.Pattern.compile(
            " (film|movie|show|series|tv series|tv show|programme)$");
    /** A kind before a title ("the film dune"). */
    static final java.util.regex.Pattern KIND_LEAD = java.util.regex.Pattern.compile(
            "^(?:the )?(film|movie|show|series|tv show|programme|documentary) (.+)$");
    /** A kind after a title ("dune film"). */
    static final java.util.regex.Pattern KIND_TAIL = java.util.regex.Pattern.compile(
            "^(.+?) (film|movie|show|series|tv series|tv show|programme)$");

    static Query read(String raw) {
        Query q = new Query();
        String s = unaccent(raw).toLowerCase(Locale.UK).replace("&", " and ").replace("+", " plus ");
        s = " " + SPACES.matcher(NOT_SAID.matcher(s).replaceAll(" ").replace("'", "")).replaceAll(" ").trim() + " ";
        // Spoken filler at the start, as many as there are ("can you please show me ..."), but not the
        // "something" of "something like Slow Horses".
        String said = s;
        boolean again = true;
        while (again) {
            again = false;
            for (String lead : LEAD) {
                String l = " " + lead.replace("'", "") + " ";
                if (!s.startsWith(l) || s.length() <= l.length() + 1) continue;
                String after = s.substring(l.length() - 1);
                if (after.startsWith(" like ") || after.startsWith(" similar ") || after.startsWith(" about ")) continue;
                s = after;
                again = true;
            }
        }
        q.lead = said.substring(0, said.length() - s.length()).trim();
        s = s.replace(" for me ", " ").replace(" please ", " ");
        q.full = s.trim();
        // "something like Slow Horses", "films similar to Inception": the title to go by.
        java.util.regex.Matcher like = LIKE.matcher(s.trim());
        if (like.find()) {
            q.like = true;
            String k = like.group(1);
            if (k != null && !ANY_KIND.matcher(k).matches()) {
                q.type = k.startsWith("documentar") ? null : kind(k);
                if (k.startsWith("documentar")) q.genres.add(genre("documentaries"));
            }
            s = " " + like.group(2) + " ";
        }
        // "on Netflix", "from the BBC"; or just "Netflix", for what's on it.
        for (String[] sv : SERVICES) {
            for (String pre : new String[]{" on ", " from ", " in "}) {
                String k = pre + sv[0] + " ";
                int at = s.indexOf(k);
                if (at >= 0) {
                    q.service = provider(Integer.parseInt(sv[1]));
                    s = s.substring(0, at) + " " + s.substring(at + k.length());
                    break;
                }
            }
            if (q.service == null && !q.like && s.trim().equals(sv[0])) {
                q.service = provider(Integer.parseInt(sv[1]));
                if (q.service != null) s = " ";
            }
            if (q.service != null) break;
        }
        // "the latest episode of", "season 2", "series 3 episode 4": the programme is the search.
        s = EPISODE_OF.matcher(s).replaceAll(" ");
        s = SEASON.matcher(s).replaceAll(" ");
        // A year: "dune 2021", "dune from 2021", "the 2021 dune". Kept in titleYear for titles that
        // have it in their name (Blade Runner 2049).
        java.util.regex.Matcher y = YEAR.matcher(s);
        if (y.find() && s.trim().length() > 4) {
            q.year = Integer.parseInt(y.group(2));
            q.titleYear = s.trim();
            s = s.substring(0, y.start()) + " " + s.substring(y.end());
        }
        // A decade: "80s films", "comedies from the nineties" (but That '70s Show is a title).
        String withDecade = s;
        java.util.regex.Matcher d = DECADE.matcher(s);
        if (d.find()) {
            int start;
            if (d.group(2) != null) {
                start = 1920 + 10 * Arrays.asList(TENS).indexOf(d.group(2));
            } else {
                String g = d.group(1);
                start = g.equals("noughties") || g.equals("00s") ? 2000
                        : g.length() == 5 ? Integer.parseInt(g.substring(0, 4))
                        : g.equals("20s") ? 2020 : 1900 + Integer.parseInt(g.substring(0, 2));
            }
            q.yearMin = start;
            q.yearMax = start + 9;
            q.decade = start >= 2000 && start < 2010 ? "2000s" : start >= 2010 ? start + "s" : (start % 100) + "s";
            s = s.substring(0, d.start()) + " " + s.substring(d.end());
        }
        if (q.like) {
            q.text = LIKE_KIND.matcher(s.trim()).replaceAll("");
            return q;
        }
        // People: "films with Tom Hardy", "comedies starring Will Ferrell", "directed by Greta Gerwig";
        // not "Gone with the Wind", where the words before aren't a description.
        java.util.regex.Matcher p = PERSON.matcher(s.trim());
        if (p.find() && (p.group(1) == null || describe(new Query(), " " + p.group(1) + " ").isEmpty())) {
            if (p.group(1) != null) describe(q, " " + p.group(1) + " ");
            q.person = true;
            q.directed = p.group(2).endsWith("by");
            q.text = p.group(3).trim();
            return q;
        }
        // A subject: "films about sharks", "documentaries about space", "series set in Scotland".
        java.util.regex.Matcher a = ABOUT.matcher(s.trim());
        if (a.find() && describe(new Query(), " " + a.group(1) + " ").isEmpty()) {
            describe(q, " " + a.group(1) + " ");
            q.about = a.group(3).trim();
            q.aboutWord = a.group(2).equals("about") ? "About" : a.group(2).equals("set in") ? "Set in" : "Based on";
            return q;
        }
        // Kind, freshness and genres, wherever they are: "new comedy films", "the best thrillers".
        String rest = describe(q, s);
        // An occasion with a kind: "Christmas films", "something for Halloween".
        if (OCCASIONS.contains(rest) && (q.type != null || !q.genres.isEmpty() || q.full.startsWith("something"))) {
            q.about = rest;
            q.aboutWord = "";
            return q;
        }
        // A few words and a plural kind ("zombie films", "spy shows", "netflix films", "tom hardy
        // films"): what's on a service, or a subject to browse (or someone's work, work() checks),
        // not a title called that.
        if (!rest.isEmpty() && rest.split(" ").length <= 3 && q.genres.size() <= 1 && PLURAL_KIND.matcher(s).find()) {
            for (String[] sv : SERVICES) {
                // Matched in the words as said too: "tv" is also a kind, so "apple tv shows" leaves
                // only "apple", and it's Apple TV's shows, not shows about apples.
                if (!sv[0].equals(rest) && (!s.contains(" " + sv[0] + " ")
                        || !describe(new Query(), s.replace(" " + sv[0] + " ", " ")).isEmpty())) continue;
                q.service = provider(Integer.parseInt(sv[1]));
                q.text = "";
                return q;
            }
            q.about = rest;
            q.aboutWord = "";
            q.implicit = true;
            return q;
        }
        if (rest.isEmpty()) {
            q.text = "";  // a browse: "new comedy films on netflix", "80s films", "netflix"
        } else {
            // A title search keeps its own words ("New Girl", "The Crime Show"); only the service,
            // year, season and filler are taken out, plus a leading "the film"/"the show".
            q.genres.clear();
            q.fresh = q.best = false;
            q.type = null;
            q.yearMin = q.yearMax = 0;
            q.decade = null;
            String t = withDecade.trim();
            java.util.regex.Matcher lead = KIND_LEAD.matcher(t);
            java.util.regex.Matcher tail = KIND_TAIL.matcher(t);
            if (lead.find()) {
                q.type = kind(lead.group(1));
                t = lead.group(2);
            } else if (tail.find()) {
                // "slow horses series", "dune film": a trailing kind is a hint, not part of the name.
                q.type = kind(tail.group(2));
                t = tail.group(1);
            }
            q.text = t;
        }
        return q;
    }

    /**
     * Takes the describing words out of s (kind, freshness, genres) into q, and returns what's left
     * once filler is gone too: empty when s only described what's wanted.
     */
    static String describe(Query q, String s) {
        String[] kinds = {"tv shows", "tv show", "tv series", "films", "film", "movies", "movie", "shows", "show",
                "series", "programmes", "programme", "tv"};
        String bare = s;
        for (String k : kinds) {
            if (bare.contains(" " + k + " ")) {
                if (q.type == null) q.type = kind(k);
                bare = bare.replace(" " + k + " ", " ");
            }
        }
        for (String f : new String[]{"new", "newest", "latest", "recent", "just added", "this year"}) {
            if (bare.contains(" " + f + " ")) {
                q.fresh = true;
                bare = bare.replace(" " + f + " ", " ");
            }
        }
        if ((bare.contains(" old ") || bare.contains(" classic ") || bare.contains(" classics ")) && q.yearMax == 0) q.yearMax = 1999;
        for (String f : new String[]{"best", "top", "good", "great", "popular", "trending", "highly rated",
                "award winning", "classic", "classics"}) {
            if (bare.contains(" " + f + " ")) {
                q.best = true;
                bare = bare.replace(" " + f + " ", " ");
            }
        }
        Map<Genre, Integer> at = new HashMap<>();
        for (Genre g : GENRES) {
            for (String w : g.words) {
                if (!bare.contains(" " + w + " ")) continue;
                if (!q.genres.contains(g)) {
                    q.genres.add(g);
                    at.put(g, s.indexOf(" " + w + " "));
                }
                bare = bare.replace(" " + w + " ", " ");
            }
        }
        q.genres.sort((x, y) -> Integer.compare(at.containsKey(x) ? at.get(x) : -1, at.containsKey(y) ? at.get(y) : -1));
        StringBuilder rest = new StringBuilder();
        for (String w : bare.trim().split(" ")) if (!w.isEmpty() && !DESCRIBE.contains(w)) rest.append(w).append(' ');
        return rest.toString().trim();
    }

    static String kind(String word) {
        return word.startsWith("film") || word.startsWith("movie") ? "movie" : "tv";
    }

    static Suggestions.Provider provider(int id) {
        for (Suggestions.Provider p : Suggestions.PROVIDERS) if (p.id == id) return p;
        return null;
    }

    // ---------------------------------------------------------------- answering

    final Context c;
    /** Your services (the ones installed on this TV): looked up on first use, on a search thread. */
    private volatile List<Suggestions.Provider> mine;
    /** The titles in Recently Searched (JustWatch ids): a search ranks them a little ahead. */
    volatile Set<String> recent = Collections.emptySet();
    /**
     * Lookups that run beside a search: people, related titles, typo retries, subjects. Its threads
     * go after half a minute unused, so Home's process doesn't keep them, and run at background
     * priority, so reading answers never takes the processor from the keyboard and the shelves
     * being drawn.
     */
    static final ExecutorService POOL;

    static {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(6, 6, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                background("search"));
        pool.allowCoreThreadTimeOut(true);
        POOL = pool;
    }

    /** Threads that run at background priority, as the title page's lookups do. */
    static java.util.concurrent.ThreadFactory background(String name) {
        return job -> new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            job.run();
        }, name);
    }

    SearchBrain(Context c) {
        this.c = c.getApplicationContext();
    }

    /**
     * Your services: the UK ones whose apps are on this TV. With none of them installed (a new TV,
     * or one outside the UK), those chosen for the top shelf, else all of them: Popular and Browse
     * would otherwise have nothing to show, and every offer would be dropped.
     */
    List<Suggestions.Provider> mine() {
        List<Suggestions.Provider> m = mine;
        if (m != null) return m;
        synchronized (this) {
            if (mine == null) {
                List<Suggestions.Provider> found = new ArrayList<>(installedServices(c));
                if (found.isEmpty()) {
                    java.util.Set<String> chosen = Suggestions.providers(c);
                    for (Suggestions.Provider p : Suggestions.PROVIDERS) if (chosen.contains(String.valueOf(p.id))) found.add(p);
                }
                if (found.isEmpty()) found.addAll(Suggestions.PROVIDERS);
                mine = found;
            }
            return mine;
        }
    }

    /**
     * The services whose apps are on this TV, found once for Home's whole process (Search and every
     * title page) and found again only after an app has been installed, updated or removed, which
     * the package manager counts.
     */
    private static List<Suggestions.Provider> installed;
    private static int installedAt;

    static synchronized List<Suggestions.Provider> installedServices(Context c) {
        boolean again = installed == null;
        int at = installedAt;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                android.content.pm.ChangedPackages changed = c.getPackageManager().getChangedPackages(installedAt);
                if (changed != null) {
                    at = changed.getSequenceNumber();
                    again = true;
                }
            } catch (RuntimeException e) {
                again = true;  // can't tell: look
            }
        } else {
            again = true;  // no change count before Android 8: look each time, as before
        }
        if (again) {
            List<Suggestions.Provider> found = new ArrayList<>();
            for (Suggestions.Provider p : Suggestions.PROVIDERS) if (Suggestions.installed(c, p.pkg())) found.add(p);
            installed = Collections.unmodifiableList(found);
            installedAt = at;
        }
        return installed;
    }

    /**
     * Answers from the last few minutes, so going back a letter or repeating a search is instant.
     * Kept by what was asked as it's read: "Slow Horses" and "slow horses!" are one answer. Filler
     * at the front keeps its own ("search party" may be Search Party, not "party").
     */
    static final android.util.LruCache<String, Object[]> ANSWERS = new android.util.LruCache<>(24);

    /** The answer kept for this, while it's fresh; null otherwise. */
    @SuppressWarnings("unchecked")
    static List<Shelf> cached(String raw) {
        Object[] hit = ANSWERS.get(read(raw).key());
        if (hit == null || System.currentTimeMillis() - (Long) hit[0] >= 10 * 60_000L) return null;
        return copy((List<Shelf>) hit[1]);
    }

    /**
     * Hands over the first shelves as soon as they're known (early), then returns them all. A search
     * that's been typed past (stale) stops at its next request and is never kept.
     */
    List<Shelf> answer(String raw, java.util.function.Consumer<List<Shelf>> early, BooleanSupplier stale) throws Exception {
        List<Shelf> kept = cached(raw);
        if (kept != null) return kept;
        List<Shelf> out = work(raw, early, stale);
        if (!out.isEmpty() && !stale.getAsBoolean()) ANSWERS.put(read(raw).key(), new Object[]{System.currentTimeMillis(), copy(out)});
        return out;
    }

    /** Fresh shelves of the same results, so a shelf shown can't change one that's kept. */
    static List<Shelf> copy(List<Shelf> in) {
        List<Shelf> out = new ArrayList<>();
        for (Shelf sh : in) {
            Shelf same = new Shelf(sh.heading, new ArrayList<>(sh.items));
            same.person = sh.person;
            out.add(same);
        }
        return out;
    }

    List<Shelf> work(String raw, java.util.function.Consumer<List<Shelf>> early, BooleanSupplier stale) throws Exception {
        Query q = read(raw);
        List<Shelf> out = new ArrayList<>();
        if (q.like) {
            List<Shelf> l = like(q, stale);
            if (l != null) return l;
            q = plain(q.full);  // no such title: an ordinary search
        }
        if (q.implicit && q.about.contains(" ") && Suggestions.hasToken(c)) {
            // "tom hardy films": someone's films when the words are a well-known name.
            Query pq = new Query();
            pq.full = q.full;
            pq.text = q.about;
            pq.person = true;
            pq.type = q.type;
            pq.genres.addAll(q.genres);
            pq.fresh = q.fresh;
            pq.best = q.best;
            pq.yearMin = q.yearMin;
            pq.yearMax = q.yearMax;
            pq.decade = q.decade;
            Person p = null;
            try {
                p = people(pq, stale);
            } catch (Exception ignored) {
                // not a name we can look up: the subject, then
            }
            if (p != null) {
                out.add(personShelf(p.heading, p.works, p.name));
                return out;
            }
            if (stale.getAsBoolean()) return out;
        }
        if (q.about != null) return about(q, stale);
        if (q.browse()) {
            boolean anything = q.genres.isEmpty() && q.service == null && q.type == null && !q.fresh && !q.best
                    && q.yearMin == 0 && q.yearMax == 0;
            out.add(anything ? new Shelf("Popular Now", popularNow()) : new Shelf(browseHeading(q), browse(q)));
            return out;
        }
        // The title search and the people search run side by side.
        Query fq = q;
        Future<Person> people = q.text.length() >= 4 && Suggestions.hasToken(c)
                && (q.text.contains(" ") || q.text.length() >= 5 || q.person) ? POOL.submit(() -> people(fq, stale)) : null;
        // The filler taken off the front may have been the title's own first word (Search Party,
        // Hey Duggee, Start Up): the words as they were are looked up too, beside it.
        Query whole = q.lead.isEmpty() || q.person ? null : plain(q.lead + " " + q.text);
        Future<List<Result>> wholeTitles = null;
        if (whole != null) {
            whole.type = q.type;
            whole.service = q.service;
            whole.year = q.year;
            whole.worded = true;  // only a second reading: no typo retries
            wholeTitles = POOL.submit(() -> titles(whole, stale));
        }
        List<Result> top = titles(q, stale);
        if (stale.getAsBoolean()) return out;
        Result best = top.isEmpty() ? null : top.get(0);
        double bm = best == null ? 0 : matchScore(q.text, best.title);
        if (wholeTitles != null) {
            List<Result> named = new ArrayList<>();
            try {
                named = wholeTitles.get(8, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // the words without the filler, then
            }
            if (stale.getAsBoolean()) return out;
            // They name a title at least as well as the rest alone does ("start up" is StartUp, not Up).
            if (!named.isEmpty() && matchScore(whole.text, named.get(0).title) >= Math.max(85, bm)) {
                if (people != null) people.cancel(true);
                return titleShelves(whole, named, null, null, null, early, null, false, stale);
            }
        }
        // Clear only once its words are typed in full: "pu" or "slow h" may yet be something else.
        boolean clear = bm >= 85 && !partly(q.text, best.title);
        // Titles related to a clear match are asked for now, beside the people lookup, not after it.
        Future<List<Result>> related = clear ? POOL.submit(() -> similar(best, stale)) : null;
        // A title by exactly that name goes up now, without waiting to see whether it's someone's
        // name too: then it stays first whatever the people lookup finds.
        boolean sent = early != null && bm >= 100 && !q.person;
        if (sent) early.accept(copy(Collections.singletonList(new Shelf("Top Results", top))));
        List<Result> cast = null;
        String who = null, name = "";
        if (people != null) {
            try {
                Person p = people.get(6, TimeUnit.SECONDS);
                if (p != null) {
                    cast = p.works;
                    who = p.heading;
                    name = p.name;
                }
            } catch (Exception ignored) {
                // no people this time
            }
            // Typed past meanwhile: no person came of it, so nothing more is asked for.
            if (stale.getAsBoolean()) return out;
        }
        if (q.person && (cast == null || cast.isEmpty())) {
            // "Gone with the Wind" read as a person: it's a title after all.
            Query t = plain(q.full);
            return titleShelves(t, titles(t, stale), null, null, null, early, null, false, stale);
        }
        boolean personFirst = cast != null && !cast.isEmpty()
                && (q.person || !clear || matchScore(q.text, name) >= 100 && bm < 100);
        if (personFirst) {
            // An actor or director, not a title: their work first, and only titles that really
            // match the name after it.
            if (related != null) related.cancel(true);
            out.add(personShelf(who, cast, name));
            top.removeIf(r -> matchScore(fq.text, r.title) < 85);
            if (!top.isEmpty()) out.add(new Shelf("Top Results", top));
            return out;
        }
        return titleShelves(q, top, cast, who, name, early, related, sent, stale);
    }

    static Shelf personShelf(String heading, List<Result> works, String name) {
        Shelf sh = new Shelf(heading, works);
        sh.person = name;
        return sh;
    }

    /**
     * Top Results: the title asked for, then (for a clear match) titles related to it, as Apple's
     * search has them, with no separate More Like This. Then an actor's work if the name was theirs
     * too. The related titles were asked for beside the people lookup (related), or are now.
     */
    List<Shelf> titleShelves(Query q, List<Result> top, List<Result> cast, String who, String name,
                             java.util.function.Consumer<List<Shelf>> early, Future<List<Result>> related,
                             boolean sent, BooleanSupplier stale) {
        List<Shelf> out = new ArrayList<>();
        List<Result> all = new ArrayList<>(top);
        Result best = top.isEmpty() ? null : top.get(0);
        if (best != null && matchScore(q.text, best.title) >= 85 && !partly(q.text, best.title)) {
            if (early != null && !sent) early.accept(copy(Collections.singletonList(new Shelf("Top Results", top))));
            List<Result> more;
            try {
                more = related != null ? related.get(6, TimeUnit.SECONDS) : similar(best, stale);
            } catch (Exception e) {
                more = new ArrayList<>();
            }
            Set<String> have = new HashSet<>();
            for (Result r : top) have.add(norm(r.title));
            for (Result r : more) if (all.size() < TOP_MAX && have.add(norm(r.title))) all.add(r);
        }
        if (!all.isEmpty()) out.add(new Shelf("Top Results", all));
        if (cast != null && !cast.isEmpty()) out.add(personShelf(who, cast, name));
        return out;
    }

    /** A query that's just a title. */
    static Query plain(String text) {
        Query q = new Query();
        q.full = q.text = text;
        return q;
    }

    /**
     * "Something like Slow Horses", "films like Inception on Netflix": what people who watch it
     * watch too, of the kind asked for, then the title itself. Null when there's no such title.
     */
    List<Shelf> like(Query q, BooleanSupplier stale) throws Exception {
        List<Result> top = titles(plain(q.text), stale);
        if (top.isEmpty() || matchScore(q.text, top.get(0).title) < 65) return null;
        Result to = top.get(0);
        List<Result> sim = similar(to, stale);
        sim.removeIf(r -> q.type != null && !q.type.equals(r.type) || !wanted(q, r));
        if (q.service != null) {
            // On that service first.
            List<Result> on = new ArrayList<>(), off = new ArrayList<>();
            for (Result r : sim) (r.on(q.service.id) ? on : off).add(r);
            on.addAll(off);
            sim = on;
        }
        if (sim.isEmpty()) return null;
        String kind = q.has("doc") ? "Documentaries" : "tv".equals(q.type) ? "Series"
                : "movie".equals(q.type) ? "Films" : "More";
        List<Shelf> out = new ArrayList<>();
        out.add(new Shelf(kind + " Like " + to.title, sim));
        top.removeIf(r -> matchScore(q.text, r.title) < Math.min(100, matchScore(q.text, to.title)));
        if (!top.isEmpty()) out.add(new Shelf("Top Results", top));
        return out;
    }

    /** The genres and years asked for, if any. */
    static boolean wanted(Query q, Result r) {
        for (Genre g : q.genres) if (!g.fits(r.genres)) return false;
        int y = Suggestions.parseInt(r.year == null ? "" : r.year);
        return (q.yearMin == 0 || y >= q.yearMin) && (q.yearMax == 0 || y <= q.yearMax);
    }

    /**
     * "Films about sharks", "documentaries about space", "series set in Scotland": TMDB's keywords
     * for the subject, then the best-known films and series with them that can be watched in the UK.
     * A title that happens to be worded that way ("Something About Mary") comes first; for a subject
     * that was only implied ("dune films"), titles named by it that closely (Dune, Dune: Part Two).
     */
    List<Shelf> about(Query q, BooleanSupplier stale) throws Exception {
        List<Shelf> out = new ArrayList<>();
        Query named = plain(q.implicit ? q.about : q.full);
        named.worded = !q.implicit;
        double need = q.implicit ? 85 : 65;
        Future<List<Result>> titled = POOL.submit(() -> titles(named, stale));
        List<Result> found = Suggestions.hasToken(c) ? subject(q, stale) : new ArrayList<>();
        List<Result> top = new ArrayList<>();
        try {
            top = titled.get(8, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // the subject on its own
        }
        top.removeIf(r -> matchScore(named.text, r.title) < need);
        if (!top.isEmpty()) out.add(new Shelf("Top Results", top));
        if (!found.isEmpty()) {
            String kind = q.has("doc") ? "Documentaries" : "tv".equals(q.type) ? "Series"
                    : "movie".equals(q.type) ? "Films" : "Films and Series";
            String dec = q.decade != null ? q.decade + " " : "";
            String what = genreName(q, "tv".equals(q.type) ? "Series" : "movie".equals(q.type) ? "Films" : "");
            // "Christmas Films", "Films About Sharks".
            out.add(new Shelf(q.aboutWord.isEmpty()
                    ? dec + titleCase(q.about.replace("xmas", "christmas")) + " " + (what.isEmpty() ? "Films and Series" : what)
                    : dec + kind + " " + q.aboutWord + " " + titleCase(q.about), found));
        }
        return out;
    }

    static final Set<String> WEST_LANG = new HashSet<>(Arrays.asList(
            "en", "fr", "de", "es", "it", "nl", "sv", "no", "nb", "da", "fi", "is", "pt", "pl", "cs", "ga", "cy"));

    List<Result> subject(Query q, BooleanSupplier stale) throws Exception {
        if (stale.getAsBoolean()) return new ArrayList<>();
        String subject = q.about.replace("xmas", "christmas");
        String one = singular(norm(subject));
        JSONArray ks = Suggestions.get(c, "/search/keyword?query=" + enc(subject)).optJSONArray("results");
        List<String> ids = new ArrayList<>();
        for (int i = 0; ks != null && i < ks.length() && i < 20; i++) {
            JSONObject k = ks.getJSONObject(i);
            String name = norm(k.optString("name"));
            if (singular(name).equals(one)) ids.add(0, k.optString("id"));
            else if (ids.size() < 3 && (" " + name + " ").contains(" " + one)
                    && name.split(" ").length <= one.split(" ").length + 1) ids.add(k.optString("id"));
        }
        if (ids.isEmpty() || stale.getAsBoolean()) return new ArrayList<>();
        int thisYear = Calendar.getInstance().get(Calendar.YEAR);
        List<Future<JSONArray>> parts = new ArrayList<>();
        List<String> kinds = new ArrayList<>();
        for (String type : q.type == null ? new String[]{"movie", "tv"} : new String[]{q.type}) {
            boolean tv = type.equals("tv");
            StringBuilder u = new StringBuilder("/discover/").append(type).append("?with_keywords=")
                    .append(enc(String.join("|", ids.subList(0, Math.min(4, ids.size())))))
                    .append("&sort_by=popularity.desc&vote_count.gte=").append(tv ? 40 : 120)
                    .append("&watch_region=GB&with_watch_monetization_types=").append(enc("flatrate|free|ads|rent|buy"))
                    .append("&language=en-GB&include_adult=false");
            String g = tmdbGenres(q.genres, tv);
            if (!g.isEmpty()) u.append("&with_genres=").append(enc(g));
            if (!q.has("fml") && !q.has("ani")) u.append("&without_genres=").append(enc(tv ? "16,10762" : "16,10751"));
            if (q.ages() != null && !tv) u.append("&certification_country=GB&certification=").append(enc(String.join("|", q.ages())));
            String date = tv ? "first_air_date" : "primary_release_date";
            int min = q.fresh ? thisYear - 2 : q.yearMin;
            if (min > 0) u.append('&').append(date).append(".gte=").append(min).append("-01-01");
            if (q.yearMax > 0) u.append('&').append(date).append(".lte=").append(q.yearMax).append("-12-31");
            String path = u.toString();
            parts.add(POOL.submit(() -> Suggestions.get(c, path).optJSONArray("results")));
            kinds.add(type);
        }
        List<JSONObject> works = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            JSONArray a;
            try {
                a = parts.get(i).get(8, TimeUnit.SECONDS);
            } catch (Exception e) {
                continue;
            }
            for (int k = 0; a != null && k < a.length(); k++) {
                JSONObject w = a.getJSONObject(k);
                if (!WEST_LANG.contains(w.optString("original_language")) || w.isNull("poster_path")) continue;
                if (!popularOnTmdb(w, "tv".equals(kinds.get(i)))) continue;
                w.put("media_type", kinds.get(i));
                works.add(w);
            }
        }
        // Well known and much watched first.
        works.sort((x, y) -> Double.compare(weight(y), weight(x)));
        List<Result> out = new ArrayList<>();
        for (JSONObject w : works) {
            Result r = tmdbResult(w);
            r.role = "";
            out.add(r);
            if (out.size() >= MAX) break;
        }
        return out;
    }

    static double weight(JSONObject w) {
        return Math.pow(w.optDouble("vote_count", 1), 0.7) * Math.pow(w.optDouble("popularity", 1), 0.3)
                * w.optDouble("vote_average", 6) / 7;
    }

    /** TMDB's genre ids for the genres asked for: "80,99" (crime and documentary). */
    static String tmdbGenres(List<Genre> gs, boolean tv) {
        List<String> and = new ArrayList<>();
        for (Genre g : gs) {
            List<String> ids = tmdbIds(g, tv);
            if (ids.isEmpty()) continue;
            and.add(g.all ? String.join(",", ids) : gs.size() == 1 ? String.join("|", ids) : ids.get(0));
        }
        return String.join(",", and);
    }

    static List<String> tmdbIds(Genre g, boolean tv) {
        List<String> ids = new ArrayList<>();
        for (String code : g.codes) {
            int[][] t = TMDB_GENRES.get(code);
            if (t != null && t[tv ? 1 : 0].length > 0) ids.add(String.valueOf(t[tv ? 1 : 0][0]));
        }
        return ids;
    }

    /** JustWatch's genre codes to TMDB's, for films and for series (TMDB has no horror series). */
    static final Map<String, int[][]> TMDB_GENRES = new HashMap<>();

    static {
        Object[][] t = {{"cmy", 35, 35}, {"hrr", 27, 0}, {"trl", 53, 0}, {"crm", 80, 80}, {"drm", 18, 18},
                {"doc", 99, 99}, {"rma", 10749, 0}, {"scf", 878, 10765}, {"fnt", 14, 10765}, {"act", 28, 10759},
                {"ani", 16, 16}, {"fml", 10751, 10751}, {"rly", 0, 10764}, {"war", 10752, 10768}, {"wsn", 37, 37},
                {"hst", 36, 0}, {"msc", 10402, 0}};
        for (Object[] e : t) {
            int m = (Integer) e[1], v = (Integer) e[2];
            TMDB_GENRES.put((String) e[0], new int[][]{m > 0 ? new int[]{m} : new int[0], v > 0 ? new int[]{v} : new int[0]});
        }
    }

    static String singular(String w) {
        return w.endsWith("ies") && w.length() > 4 ? w.substring(0, w.length() - 3) + "y"
                : w.endsWith("s") && !w.endsWith("ss") && w.length() > 3 ? w.substring(0, w.length() - 1) : w;
    }

    /** Words that go in capitals in a heading. */
    static final java.util.regex.Pattern CAPITALS = java.util.regex.Pattern.compile("ww[12i]+|ii|uk|us|usa|nyc|la|fbi|cia|ai");

    static String titleCase(String s) {
        StringBuilder b = new StringBuilder();
        for (String w : s.split(" ")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            if (b.length() > 0 && SMALL.contains(w)) b.append(w);
            else if (CAPITALS.matcher(w).matches()) b.append(w.toUpperCase(Locale.UK));
            else b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return b.toString();
    }

    static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    // ---------------------------------------------------------------- what was said

    /**
     * Of the speech service's guesses at what was said, the one that names something: "Dune" over
     * "June" and "gym", a film millions know over an obscure one. Requests (people, genres, "films
     * like") are taken as heard, and the first guess wins anything close.
     */
    String bestSpoken(List<String> heard, float[] sure) {
        String top = heard.get(0);
        Query q0 = read(top);
        if (!q0.browse() && (q0.person || q0.like || q0.about != null)) return top;
        if (q0.text.isEmpty() || q0.text.split(" ").length > 4) return top;
        int n = Math.min(5, heard.size());
        List<Future<Double>> scores = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Query q = read(heard.get(i));
            scores.add(POOL.submit(() -> q.text.isEmpty() ? 0.0 : titleWeight(q)));
        }
        String best = top;
        double bestScore = -1;
        for (int i = 0; i < n; i++) {
            double sc;
            try {
                sc = scores.get(i).get(4, TimeUnit.SECONDS);
            } catch (Exception e) {
                sc = 0;
            }
            sc += (sure != null && i < sure.length ? sure[i] * 15 : 0) + (i == 0 ? 8 : 0);
            if (sc > bestScore) {
                bestScore = sc;
                best = heard.get(i);
            }
        }
        return best;
    }

    /** How surely a phrase names a real title: an exact name, and how many people know it. */
    double titleWeight(Query q) throws Exception {
        JSONArray edges = popular(new JSONObject().put("searchQuery", q.text), 6, "POPULAR");
        double best = 0;
        for (int i = 0; i < edges.length(); i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
            double m = matchScore(q.text, r.title);
            if (m < 85) continue;
            double known = Math.log10(Math.max(10, r.votes)) * 8 + (western(r) ? 5 : 0);
            best = Math.max(best, (m >= 100 ? 40 : 20) + known);
        }
        return best;
    }

    // ---------------------------------------------------------------- titles

    static final String NODE_FIELDS = " id objectType content(country: $country, language: $language) {"
            + " title originalReleaseYear posterUrl backdrops { backdropUrl } scoring { imdbScore imdbVotes tmdbPopularity tomatoMeter certifiedFresh }"
            + " productionCountries externalIds { tmdbId } genres { shortName } }"
            + " offers(country: $country, platform: WEB) { monetizationType standardWebURL"
            + " package { technicalName addonParent(country: $country, platform: WEB) { technicalName } } }";

    static final String JW_SEARCH = "query S($country: Country!, $language: Language!, $first: Int!, $filter: TitleFilter, $sort: PopularTitlesSorting!) {"
            + " popularTitles(country: $country, filter: $filter, first: $first, sortBy: $sort) {"
            + " edges { node {" + NODE_FIELDS + " } } } }";

    /** JustWatch's "people also watch" for a title, in the UK, and the title's own genres. */
    static final String JW_SIMILAR = "query M($id: ID!, $country: Country!, $language: Language!) { node(id: $id) { ... on MovieOrShow {"
            + " content(country: $country, language: $language) { genres { shortName } }"
            + " similarTitlesV2(country: $country, first: 40) { edges { node {" + NODE_FIELDS + " } } } } } }";

    JSONArray popular(JSONObject filter, int first, String sort) throws Exception {
        JSONObject vars = new JSONObject().put("country", "GB").put("language", "en")
                .put("first", first).put("filter", filter).put("sort", sort);
        JSONObject res = Suggestions.post("https://apis.justwatch.com/graphql",
                new JSONObject().put("query", JW_SEARCH).put("variables", vars).toString());
        return res.getJSONObject("data").getJSONObject("popularTitles").getJSONArray("edges");
    }

    JSONArray packages(Suggestions.Provider only) {
        JSONArray a = new JSONArray();
        if (only != null) a.put(only.jwShort);
        else for (Suggestions.Provider p : mine()) a.put(p.jwShort);
        return a;
    }

    /** Popular Now: trending, recent, well rated, made for grown-ups, on your services. */
    List<Result> popularNow() throws Exception {
        int thisYear = Calendar.getInstance().get(Calendar.YEAR);
        JSONObject filter = new JSONObject().put("packages", packages(null))
                .put("monetizationTypes", new JSONArray().put("FLATRATE").put("FREE").put("ADS"))
                .put("releaseYear", new JSONObject().put("min", thisYear - 2))
                .put("imdbScore", new JSONObject().put("min", Suggestions.MIN_SCORE))
                .put("excludeGenres", new JSONArray().put("fml").put("ani"))
                .put("productionCountries", new JSONArray(WEST));
        List<Result> out = new ArrayList<>();
        JSONArray edges = popular(filter, 40, "TRENDING");
        for (int i = 0; i < edges.length(); i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
            if (!r.offers.isEmpty() && popular(r)) merge(out, r);
        }
        return out;
    }

    /** A genre's best-known titles on your services now, for its Browse tile's picture. */
    List<Result> genreTop(String genre) throws Exception {
        JSONObject filter = new JSONObject().put("genres", new JSONArray().put(genre)).put("packages", packages(null))
                .put("monetizationTypes", new JSONArray().put("FLATRATE").put("FREE").put("ADS"))
                .put("productionCountries", new JSONArray(WEST));
        List<Result> out = new ArrayList<>();
        JSONArray edges = popular(filter, 8, "POPULAR");
        for (int i = 0; i < edges.length(); i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
            if (popular(r)) out.add(r);
        }
        return out;
    }

    /** A title search, ranked for a UK viewer. */
    List<Result> titles(Query q, BooleanSupplier stale) throws Exception {
        // A word only a letter or two in: the titles starting with it are asked for beside the search.
        Future<List<Result>> starting = typingShort(q.text) && !q.person && !q.worded
                ? POOL.submit(() -> completions(q, stale)) : null;
        JSONObject filter = new JSONObject().put("searchQuery", q.text);
        if (q.type != null) filter.put("objectTypes", new JSONArray().put(q.type.equals("tv") ? "SHOW" : "MOVIE"));
        if (q.service != null) filter.put("packages", packages(q.service));
        JSONArray edges = popular(filter, 40, "POPULAR");
        // Typed past while it was asked: the answer isn't read.
        if (stale.getAsBoolean()) return new ArrayList<>();
        // On that service there's nothing by that name: look everywhere.
        if (edges.length() == 0 && q.service != null) {
            filter.remove("packages");
            edges = popular(filter, 40, "POPULAR");
            if (stale.getAsBoolean()) return new ArrayList<>();
        }
        List<Suggestions.Provider> on = mine();
        List<Result> found = new ArrayList<>();
        double best = 0;
        for (int i = 0; i < edges.length(); i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), on);
            best = Math.max(best, matchScore(q.text, r.title));
            merge(found, r);
        }
        if (best < 60 && !q.person && !q.worded && !stale.getAsBoolean()) {
            // Nothing that matches what was typed ("bridgerten", "stranger thigns"). JustWatch matches
            // the start of words, so it's asked again, all at once: with the last word cut short,
            // and with every long word cut to its first three letters (for a slip early in a word).
            // The word-by-word matching then forgives the typo; only titles it matches are kept.
            String[] w = q.text.trim().split(" ");
            String last = w[w.length - 1];
            List<String> tries = new ArrayList<>();
            for (int cut = 1; cut <= 2 && last.length() - cut >= 4; cut++) {
                String[] t = w.clone();
                t[t.length - 1] = last.substring(0, last.length() - cut);
                tries.add(String.join(" ", t));
            }
            StringBuilder starts = new StringBuilder();
            boolean longWord = false;
            for (String word : w) {
                longWord |= word.length() >= 5;
                starts.append(starts.length() > 0 ? " " : "").append(word.length() > 3 ? word.substring(0, 3) : word);
            }
            if (longWord) tries.add(starts.toString());
            List<Future<JSONArray>> asks = new ArrayList<>();
            for (String t : tries) {
                JSONObject f = new JSONObject(filter.toString()).put("searchQuery", t);
                asks.add(POOL.submit(() -> stale.getAsBoolean() ? new JSONArray() : popular(f, 40, "POPULAR")));
            }
            for (Future<JSONArray> ask : asks) {
                JSONArray more;
                try {
                    more = ask.get(8, TimeUnit.SECONDS);
                } catch (Exception e) {
                    continue;
                }
                if (stale.getAsBoolean()) return new ArrayList<>();
                for (int i = 0; i < more.length(); i++) {
                    Result r = parse(more.getJSONObject(i).getJSONObject("node"), on);
                    if (matchScore(q.text, r.title) >= 60) merge(found, r);
                }
            }
        }
        if (starting != null) {
            try {
                for (Result r : starting.get(8, TimeUnit.SECONDS)) merge(found, r);
            } catch (Exception ignored) {
                // JustWatch's whole-word matches alone, then
            }
            if (stale.getAsBoolean()) return new ArrayList<>();
        }
        return rank(q, found, recent);
    }

    /**
     * Titles that start with what's typed while its last word is a letter or two ("pu"), which
     * JustWatch can't find: IMDb's as-you-type suggestions (Pulp Fiction, Puss in Boots), each then
     * looked up on JustWatch by its full name, for where it's on. Its people are left out.
     */
    List<Result> completions(Query q, BooleanSupplier stale) throws Exception {
        String typed = q.text.trim().toLowerCase(Locale.UK);
        JSONObject suggested = Suggestions.fetch("https://v3.sg.media-imdb.com/suggestion/x/"
                + enc(typed).replace("+", "%20") + ".json?includeVideos=0");
        if (stale.getAsBoolean()) return new ArrayList<>();
        JSONArray d = suggested.optJSONArray("d");
        List<Future<Result>> looks = new ArrayList<>();
        for (int i = 0; d != null && i < d.length() && looks.size() < 6 && !stale.getAsBoolean(); i++) {
            JSONObject s = d.getJSONObject(i);
            String name = s.optString("l"), kind = s.optString("qid");
            if (!s.optString("id").startsWith("tt") || name.isEmpty()) continue;
            boolean tv = kind.equals("tvSeries") || kind.equals("tvMiniSeries");
            if (!tv && !kind.equals("movie") && !kind.equals("tvMovie")) continue;
            if (q.type != null && !q.type.equals(tv ? "tv" : "movie")) continue;
            int year = s.optInt("y", 0);
            looks.add(POOL.submit(() -> named(name, year, tv, q.service, stale)));
        }
        List<Result> out = new ArrayList<>();
        for (Future<Result> f : looks) {
            try {
                Result r = f.get(8, TimeUnit.SECONDS);
                if (r != null) out.add(r);
            } catch (Exception ignored) {
                // that one not found in time
            }
        }
        return out;
    }

    /** The title by exactly that name (and year, within one) on JustWatch, or null. */
    Result named(String name, int year, boolean tv, Suggestions.Provider service, BooleanSupplier stale) throws Exception {
        if (stale.getAsBoolean()) return null;
        JSONObject filter = new JSONObject().put("searchQuery", name)
                .put("objectTypes", new JSONArray().put(tv ? "SHOW" : "MOVIE"));
        if (service != null) filter.put("packages", packages(service));
        JSONArray edges = popular(filter, 10, "POPULAR");
        if (stale.getAsBoolean()) return null;
        for (int i = 0; i < edges.length(); i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
            int ry = Suggestions.parseInt(r.year == null ? "" : r.year);
            if (matchScore(name, r.title) >= 100 && (year == 0 || ry == 0 || Math.abs(ry - year) <= 1)) return r;
        }
        return null;
    }

    /**
     * JustWatch sometimes lists one programme twice (its Christmas special under "&" and "and"):
     * show it once, with every service that has any. Different programmes with one name (The Office
     * from 2001 and from 2005) stay apart.
     */
    static void merge(List<Result> out, Result r) {
        String key = norm(r.title);
        for (Result o : out) {
            if (!norm(o.title).equals(key)) continue;
            boolean same = o.tmdbId > 0 && o.tmdbId == r.tmdbId || o.year != null && o.year.equals(r.year);
            if (!same) continue;
            for (Suggestions.Item it : r.offers) {
                boolean has = false;
                for (Suggestions.Item e : o.offers) has |= e.providerId == it.providerId;
                if (!has) o.offers.add(it);
            }
            o.rentBuy |= r.rentBuy;
            return;
        }
        out.add(r);
    }

    /** Where it's from at the end of a name run together ("theofficeus"). */
    static final java.util.regex.Pattern WHERE_FROM = java.util.regex.Pattern.compile("(uk|us|usa)$");

    /**
     * Search results as a UK viewer would want them. Each title is scored on how well its name
     * matches what was asked for, whether you can watch it on your services (or rent or buy it here),
     * whether it's a UK, American or European production, the year and kind if they were said, and
     * how well known it is. Titles from elsewhere appear only when their name is exactly what was
     * asked for, and loose matches only when they're Western and watchable here.
     */
    static List<Result> rank(Query q, List<Result> found, Set<String> recent) {
        List<Result> kept = new ArrayList<>();
        Map<Result, Double> score = new HashMap<>(), match = new HashMap<>();
        // A letter or two typed: only what starts with them, not JustWatch's whole-word and
        // other-name finds (The Last Emperor for "pu", M*A*S*H for "s").
        boolean starts = typingShort(q.text);
        for (int i = 0; i < found.size(); i++) {
            Result r = found.get(i);
            double m = matchScore(q.text, r.title);
            // The year was part of the name: Blade Runner 2049, 2001: A Space Odyssey.
            boolean named = q.year > 0 && q.titleYear != null && r.title.contains(String.valueOf(q.year));
            if (named) m = Math.max(m, matchScore(q.titleYear, r.title));
            if (starts && m < 85) continue;
            boolean exact = m >= 100, all = m >= 60;
            boolean west = western(r), mine = !r.offers.isEmpty(), here = mine || r.rentBuy;
            // Not what UK viewers mean by this search, unless it's that title and watched here.
            if (!west && !(exact && (mine || r.votes >= 20000))) continue;
            if (!all && !(west && here)) continue;   // a loose match has to be worth showing
            double sc = m;
            sc += mine ? 18 : r.rentBuy ? 8 : -25;
            sc += west ? 10 : 0;
            // Made here: The Traitors on the BBC before its American and Indian namesakes.
            boolean saysUK = (" " + norm(r.raw.isEmpty() ? r.title : r.raw) + " ").contains(" uk ");
            sc += saysUK ? 8 : r.countries.size() == 1 && r.countries.contains("GB") ? 6 : r.countries.contains("GB") ? 3 : 0;
            // Exactly as typed, small words and all ("The Traitors", not "Traitors").
            if (WHERE_FROM.matcher(literal(r.title)).replaceAll("").equals(literal(q.text))) sc += 5;
            if (q.service != null) sc += r.on(q.service.id) ? 25 : -10;
            int ry = Suggestions.parseInt(r.year == null ? "" : r.year);
            if (q.year > 0 && !named) {
                // The year picks between versions of the title; it doesn't make a loose match better.
                sc += ry == q.year ? (m >= 85 ? 30 : 4) : Math.abs(ry - q.year) <= 1 ? (m >= 85 ? 12 : 0) : -15;
            }
            if (q.yearMin > 0) sc += ry >= q.yearMin && ry <= q.yearMax ? 15 : -10;
            if (q.type != null) sc += q.type.equals(r.type) ? 12 : -12;
            // Well known beats obscure: a little for its audience size, and for being watched now.
            sc += Math.min(10, Math.log10(Math.max(1, r.votes)) * 2) + Math.min(4, Math.log10(1 + r.pop) * 2);
            // Opened from Search before (Recently Searched): likely what's wanted again.
            if (r.id != null && recent.contains(r.id)) sc += 6;
            sc -= i * 0.5;                            // JustWatch's popularity order
            score.put(r, sc);
            match.put(r, m);
            kept.add(r);
        }
        kept.sort((a, b) -> Double.compare(score.get(b), score.get(a)));
        // Only what clears the bar (popular). When nothing by exactly the name typed does, the best
        // known of those still shows, alone: it's what was asked for. If nothing at all clears it,
        // the few best matches show rather than nothing.
        Result exact = null;
        boolean exactPopular = false;
        for (Result r : kept) {
            if (match.get(r) < 100) continue;
            exactPopular |= popular(r);
            if (exact == null || fame(r) > fame(exact)) exact = r;
        }
        Result alone = exactPopular ? null : exact;
        List<Result> before = new ArrayList<>(kept);
        kept.removeIf(r -> r != alone && !popular(r));
        if (kept.isEmpty()) kept.addAll(before.subList(0, Math.min(3, before.size())));
        // When what was asked for is clearly one title (Moana), it's that title, as Netflix reads
        // it: the one people mean (the best known by that name) first, and beside it only what
        // people would mean too: its sequels and new versions (Moana 2, the 2026 Moana). Titles
        // that merely share a word with it (Only Fools and Horses for Slow Horses) go, and so do
        // obscure namesakes (a 1926 documentary, a 2009 Italian series called Moana) that hardly
        // anyone watches next to it. Titles like it follow it instead (titleShelves).
        if (!kept.isEmpty() && match.get(kept.get(0)) >= 85) {
            kept.removeIf(r -> match.get(r) < 60);
            // The one meant. A title spelt exactly as typed beats one only forgiven a slip (BBC's
            // Gladiators, not the film Gladiator); among those, the ranking's order (The Traitors
            // made here before the American one), unless another has three times the audience (the
            // 2016 Moana, not the 2026 remake). A year typed has already chosen.
            List<Result> named = new ArrayList<>();
            String typed = literal(q.text);
            for (Result r : kept) {
                if (popular(r) && WHERE_FROM.matcher(literal(r.title)).replaceAll("").equals(typed)) named.add(r);
            }
            if (named.isEmpty()) {
                double bestMatch = match.get(kept.get(0));
                for (Result r : kept) if (match.get(r) >= bestMatch) named.add(r);
            }
            Result top = named.get(0);
            if (q.year == 0) {
                Result first = top;
                for (Result r : named) if (r.votes >= 3.0 * Math.max(1, first.votes) && r.votes > top.votes) top = r;
            }
            Result meant = top;
            if (meant != kept.get(0)) {
                kept.remove(meant);
                kept.add(0, meant);
            }
            // Beside the best known of them all, not only the one meant: next to Gladiator (2000)
            // and Gladiator II, a 1992 boxing film called Gladiator is a namesake nobody means,
            // whether "gladiator" or BBC's "gladiators" was asked for. What's new and much watched
            // stays however few its votes (the 2026 Moana, Dune: Part Three).
            double most = 0, hot = 0;
            for (Result r : kept) {
                most = Math.max(most, r.votes);
                hot = Math.max(hot, r.pop);
            }
            double votes = Math.max(5000, most / 50.0), pop = Math.max(15, hot / 4);
            kept.removeIf(r -> r != meant && r.jellyfin == null && r.votes < votes && r.pop < pop);
            if (match.get(meant) >= 100) {
                // An exact title (The Office, Dune): its other versions and its sequels and
                // spin-offs (Dune: Part Two, Moana 2) stay; titles that just have its words in them
                // (Office Romance, The Office Movers) go, unless nearly as well known as it.
                double near = meant.votes / 4.0;
                kept.removeIf(r -> r != meant && match.get(r) < 100 && !sequel(meant, r) && r.votes < near);
            }
        }
        List<Result> out = new ArrayList<>();
        int loose = 0;
        for (Result r : kept) {
            if (match.get(r) < 60 && ++loose > 4) continue;
            out.add(r);
            if (out.size() >= MAX) break;
        }
        return out;
    }

    /** Browsing: "new comedy films on Netflix", "best thrillers", "80s films", "Netflix". */
    List<Result> browse(Query q) throws Exception {
        int thisYear = Calendar.getInstance().get(Calendar.YEAR);
        // A service asked for by name counts as yours here even when its app isn't on this TV.
        List<Suggestions.Provider> on = mine();
        if (q.service != null && !on.contains(q.service)) {
            on = new ArrayList<>(on);
            on.add(q.service);
        }
        // A paid service's own titles are what its subscription includes: its free and with-ads
        // offers are mostly other services' sample episodes, which would fill the shelf.
        JSONArray money = new JSONArray().put("FLATRATE");
        if (q.service == null || Suggestions.FREE_TO_WATCH.contains(q.service.id)) money.put("FREE").put("ADS");
        JSONObject filter = new JSONObject().put("packages", packages(q.service))
                .put("monetizationTypes", money)
                .put("productionCountries", new JSONArray(WEST));
        if (!q.genres.isEmpty()) {
            // JustWatch matches any genre given: ask for the rarest (documentary, for true crime) and
            // check the rest here.
            Genre rare = null;
            String code = null;
            for (String c : RARE) {
                for (Genre g : q.genres) if (rare == null && Arrays.asList(g.codes).contains(c)) rare = g;
                if (rare != null) {
                    code = c;
                    break;
                }
            }
            filter.put("genres", rare == null ? new JSONArray() : rare.all ? new JSONArray().put(code) : new JSONArray(rare.codes));
        }
        if (!q.has("fml") && !q.has("ani")) {
            filter.put("excludeGenres", new JSONArray().put("fml").put("ani"));
        }
        if (q.ages() != null) filter.put("ageCertifications", new JSONArray(Arrays.asList(q.ages())));
        if (q.type != null) filter.put("objectTypes", new JSONArray().put(q.type.equals("tv") ? "SHOW" : "MOVIE"));
        // Unless a time or "best" was asked for, what's popular in it now: trending, from the last
        // few years, as the streaming apps' own genre rows are.
        boolean now = !q.best && q.year == 0 && q.yearMin == 0 && q.yearMax == 0;
        JSONObject years = new JSONObject();
        if (q.year > 0) years.put("min", q.year).put("max", q.year);
        else if (q.fresh) years.put("min", thisYear - 1);
        else if (now) years.put("min", thisYear - 4);
        else if (q.yearMin > 0) years.put("min", q.yearMin);
        if (q.yearMax > 0 && !q.fresh && q.year == 0) years.put("max", q.yearMax);
        if (years.length() > 0) filter.put("releaseYear", years);
        filter.put("imdbScore", new JSONObject().put("min", q.best ? 7.2 : 6.3));
        List<Result> out = new ArrayList<>();
        JSONArray edges = popular(filter, 40, now || q.fresh ? "TRENDING" : "POPULAR");
        if (now && !q.fresh && edges.length() < 12) {
            // Not much new in it (westerns): its favourites from any time after.
            filter.remove("releaseYear");
            JSONArray more = popular(filter, 40, "POPULAR");
            for (int i = 0; i < more.length(); i++) edges.put(more.get(i));
        }
        for (int i = 0; i < edges.length() && out.size() < MAX * 2; i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), on);
            if (r.offers.isEmpty() || q.service != null && !r.on(q.service.id) || !popular(r)) continue;
            // Every genre asked for, and one of them what it mainly is (no cartoons for "comedy").
            if (!q.genres.isEmpty()) {
                // (A rating says it's for children; "family" needn't be the first genre listed.)
                boolean main = q.ages() != null;
                for (int k = 0; k < Math.min(2, r.genres.size()); k++) main |= q.has(r.genres.get(k));
                if (!main || !wanted(q, r)) continue;
            }
            merge(out, r);
        }
        return out.size() > MAX ? new ArrayList<>(out.subList(0, MAX)) : out;
    }

    /** The shelf's name for a browse: "New Comedy Films on Netflix", "Popular 80s Films", "Classic Thrillers". */
    static String browseHeading(Query q) {
        boolean classic = q.decade == null && q.yearMax > 0 && q.yearMax < 2000;
        String lead = q.fresh ? "New" : classic ? "Classic" : q.best ? "Best" : "Popular";
        String kind = "tv".equals(q.type) ? "Series" : "movie".equals(q.type) ? "Films" : "";
        String body = genreName(q, kind);
        if (body.isEmpty() && (classic || q.decade != null)) body = "Films and Series";
        if (body.isEmpty() && q.year > 0) body = "Films and Series";
        String s = (lead + " " + (q.decade != null ? q.decade + " " : "") + body).trim();
        if (q.year > 0) s += " of " + q.year;
        if (q.service != null) s += " on " + q.service.name;
        return s;
    }

    /**
     * Titles like the one found, as Netflix picks them: from what people who watch it also watch
     * (JustWatch), only those of the same kind, closest first. JustWatch's list mixes in whatever
     * its audience also liked (2001 and Fight Club beside Gladiator), so each is scored on the
     * genres it shares and, with a TMDB key, on being among TMDB's recommendations for it, and the
     * loose ones go. Western, watchable here and well known, like every result.
     *
     * The answer is kept for ten minutes (SIMILAR), so a title opened from Search shows the
     * related titles Search has just found for it at once, without asking again.
     */
    @SuppressWarnings("unchecked")
    List<Result> similar(Result to, BooleanSupplier stale) {
        List<Result> out = new ArrayList<>();
        if (to == null || to.id == null || stale.getAsBoolean()) return out;
        String key = to.id + " " + to.type;
        Object[] kept = SIMILAR.get(key);
        if (kept != null && android.os.SystemClock.elapsedRealtime() - (Long) kept[0] < 10 * 60_000L) {
            return new ArrayList<>((List<Result>) kept[1]);
        }
        boolean tv = "tv".equals(to.type), token = Suggestions.hasToken(c);
        // Kept only when nothing was missing from it: TMDB's view whenever it could be had (not a
        // page that didn't know the title's TMDB id), and every title looked up for it.
        boolean whole = to.tmdbId > 0 || !token;
        // TMDB's recommendations, best first, asked for alongside: {tmdb id, name}.
        Future<List<String[]>> recs = to.tmdbId > 0 && token ? LOOKUPS.submit(() -> {
            List<String[]> l = new ArrayList<>();
            JSONObject got = Suggestions.get(c, "/" + (tv ? "tv" : "movie") + "/" + to.tmdbId
                    + "/recommendations?language=en-GB");
            if (stale.getAsBoolean()) return l;
            JSONArray a = got.optJSONArray("results");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                l.add(new String[]{String.valueOf(o.optInt("id")), o.optString(tv ? "name" : "title")});
            }
            return l;
        }) : null;
        try {
            JSONObject vars = new JSONObject().put("id", to.id).put("country", "GB").put("language", "en");
            JSONObject res = Suggestions.post("https://apis.justwatch.com/graphql",
                    new JSONObject().put("query", JW_SIMILAR).put("variables", vars).toString());
            // Typed past (or the page closed) while it was asked: the answer isn't read.
            if (stale.getAsBoolean()) return out;
            JSONObject node = res.getJSONObject("data").getJSONObject("node");
            List<String> genres = new ArrayList<>(to.genres);
            JSONArray own = node.optJSONObject("content") == null ? null : node.getJSONObject("content").optJSONArray("genres");
            if (genres.isEmpty()) for (int k = 0; own != null && k < own.length(); k++) genres.add(own.getJSONObject(k).optString("shortName"));
            Result kind = new Result();
            kind.genres.addAll(genres);
            List<String[]> rec = Collections.emptyList();
            try {
                if (recs != null) rec = recs.get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                whole = false;  // without TMDB's view: genres alone
            }
            if (stale.getAsBoolean()) return out;
            List<Integer> liked = new ArrayList<>();
            for (String[] x : rec) liked.add(Suggestions.parseInt(x[0]));
            List<Result> found = new ArrayList<>();
            Set<Integer> have = new HashSet<>();
            JSONArray edges = node.getJSONObject("similarTitlesV2").getJSONArray("edges");
            for (int i = 0; i < edges.length(); i++) {
                Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
                found.add(r);
                if (r.type.equals(to.type)) have.add(r.tmdbId);
            }
            // When JustWatch's list is thin on titles really like it (Gladiator's), TMDB's
            // favourites that it left out (Troy, Conan) are found on JustWatch by name, a few at
            // once. When it has plenty (Moana's), TMDB's extras only add noise (SpongeBob).
            int strong = 0;
            for (Result r : found) if (fits(kind, r) && closeness(genres, r.genres) >= 0.6) strong++;
            List<Future<Result>> more = new ArrayList<>();
            for (int k = 0; strong < 10 && k < rec.size() && k < 10 && more.size() < 6; k++) {
                int id = liked.get(k);
                String name = rec.get(k)[1];
                if (id <= 0 || id == to.tmdbId || have.contains(id) || name.isEmpty()) continue;
                more.add(LOOKUPS.submit(() -> byTmdb(name, id, to.type, stale)));
            }
            long until = System.currentTimeMillis() + 2500;
            for (Future<Result> f : more) {
                try {
                    Result r = f.get(Math.max(1, until - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                    if (r != null) found.add(r);
                } catch (Exception e) {
                    f.cancel(true);
                    whole = false;
                }
            }
            Map<Result, Double> score = new HashMap<>();
            for (int i = 0; i < found.size(); i++) {
                Result r = found.get(i);
                if (r.tmdbId == to.tmdbId && r.type.equals(to.type)) continue;
                if (!fits(kind, r)) continue;
                double near = closeness(genres, r.genres);
                int rank = r.type.equals(to.type) ? liked.indexOf(r.tmdbId) : -1;
                // TMDB recommends it: a looser genre match will do (Saving Private Ryan beside
                // Gladiator). Otherwise half its genres in common, or more, and what it's about
                // too, not only that it's an action film (no Hunt for Red October beside Blade Runner).
                if (near < (rank >= 0 ? 0.25 : 0.45)) continue;
                if (rank < 0 && !sameSubject(genres, r.genres)) continue;
                double sc = near + (rank >= 0 ? 0.4 + 0.4 * (1 - rank / 20.0) : 0)
                        + Math.min(0.15, Math.log10(1 + r.votes) / 40) - Math.min(i, 40) * 0.004;
                score.put(r, sc);
                out.add(r);
            }
            out.sort((a, b) -> Double.compare(score.get(b), score.get(a)));
            if (out.size() > MAX) out.subList(MAX, out.size()).clear();
            if (whole && !stale.getAsBoolean()) {
                SIMILAR.put(key, new Object[]{android.os.SystemClock.elapsedRealtime(), new ArrayList<>(out)});
            }
        } catch (Exception ignored) {
            // no suggestions this time
        }
        return out;
    }

    /**
     * r could sit beside a title of this kind at all: Western, watchable here, well known, and the
     * same kind of thing (an animated film's are animated, a documentary's are documentaries: no
     * Evil Dead beside Moana).
     */
    static boolean fits(Result kind, Result r) {
        return western(r) && (!r.offers.isEmpty() || r.rentBuy) && popular(r) && alike(kind, r);
    }

    /**
     * Titles like each title asked about lately (similar), by its JustWatch id and kind:
     * {when, titles}. Good for ten minutes.
     */
    static final android.util.LruCache<String, Object[]> SIMILAR = new android.util.LruCache<>(16);

    /** A title TMDB knows by id, found on JustWatch by its name: null if it isn't there (or no longer wanted). */
    Result byTmdb(String name, int tmdbId, String type, BooleanSupplier stale) throws Exception {
        if (stale.getAsBoolean()) return null;
        JSONObject filter = new JSONObject().put("searchQuery", name)
                .put("objectTypes", new JSONArray().put("tv".equals(type) ? "SHOW" : "MOVIE"));
        JSONArray edges = popular(filter, 5, "POPULAR");
        if (stale.getAsBoolean()) return null;
        for (int i = 0; i < edges.length(); i++) {
            Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
            if (r.tmdbId == tmdbId) return r;
        }
        return null;
    }

    /**
     * Lookups made from inside another (similar runs on POOL): a pool of their own, so they never
     * wait behind the lookup that's waiting for them. At background priority, like POOL.
     */
    static final ExecutorService LOOKUPS;

    static {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                background("search lookup"));
        pool.allowCoreThreadTimeOut(true);
        LOOKUPS = pool;
    }

    /** Genres that say only how a title plays, not what it's about. */
    static final Set<String> BROAD = new HashSet<>(Arrays.asList("act", "drm", "trl", "fml", "eur"));

    /**
     * b is about what a is about: when a has a genre beyond the broad ones (science fiction, war,
     * crime, comedy...), b has one of those too.
     */
    static boolean sameSubject(List<String> a, List<String> b) {
        boolean any = false;
        for (String g : a) {
            if (BROAD.contains(g)) continue;
            any = true;
            if (b.contains(g)) return true;
        }
        return !any;
    }

    /**
     * How alike two titles' genres are, 0 to 1: those shared over all of them (Jaccard). "Made in
     * Europe" (eur) is where it's from, not what it is, so it doesn't count.
     */
    static double closeness(List<String> a, List<String> b) {
        Set<String> x = new HashSet<>(a), y = new HashSet<>(b);
        x.remove("eur");
        y.remove("eur");
        if (x.isEmpty() || y.isEmpty()) return 0.5;
        Set<String> both = new HashSet<>(x);
        both.retainAll(y);
        x.addAll(y);
        return both.size() / (double) x.size();
    }

    // ---------------------------------------------------------------- people

    /** Genres that say what kind of thing a title is, beyond its subject. */
    static final Set<String> DEFINING = new HashSet<>(Arrays.asList("ani", "doc", "hrr", "rly", "fml"));

    static boolean alike(Result a, Result b) {
        if (a.genres.isEmpty() || b.genres.isEmpty()) return true;
        boolean shared = false;
        for (String g : a.genres) {
            if (DEFINING.contains(g) && !b.genres.contains(g)) return false;
            shared |= b.genres.contains(g);
        }
        // And nothing defining that a lacks: no horror beside a comedy.
        for (String g : b.genres) if (DEFINING.contains(g) && !"fml".equals(g) && !a.genres.contains(g)) return false;
        return shared;
    }

    /** An actor's or director's work, and its shelf's name. */
    static final class Person {
        String name, heading;
        List<Result> works;
    }

    /** Credits that aren't a part played: appearing as themselves, narrating, presenting. */
    static final java.util.regex.Pattern NOT_A_PART = java.util.regex.Pattern.compile(
            "(?i).*(self|himself|herself|narrator|host|presenter|guest).*");
    /** The month and day of a date, after its year. */
    static final java.util.regex.Pattern AFTER_YEAR = java.util.regex.Pattern.compile("-.*");

    /**
     * An actor's or director's films and series (TMDB), best known first: a person is recognised
     * when the whole name matches someone well known, or when it was asked for ("films with ...").
     * A search that's been typed past (stale) stops as each answer comes, before reading it.
     */
    Person people(Query q, BooleanSupplier stale) throws Exception {
        JSONObject r = Suggestions.get(c, "/search/person?query=" + enc(q.text) + "&include_adult=false&language=en-GB");
        if (stale.getAsBoolean()) return null;
        JSONArray a = r.optJSONArray("results");
        if (a == null || a.length() == 0) return null;
        JSONObject p = a.getJSONObject(0);
        double pop = p.optDouble("popularity", 0);
        String name = p.optString("name");
        // A single word ("Zendaya") has to be someone really well known to beat a title.
        double needPop = q.person ? 1 : q.text.contains(" ") ? 4 : 12;
        if (matchScore(q.text, name) < (q.person ? 85 : 100) || pop < needPop) return null;
        String dept = p.optString("known_for_department");
        boolean directs = q.directed != null ? q.directed : "Directing".equals(dept) || "Writing".equals(dept);
        JSONObject credits = Suggestions.get(c, "/person/" + p.optInt("id") + "/combined_credits?language=en-GB");
        if (stale.getAsBoolean()) return null;
        JSONArray list = credits.optJSONArray(directs ? "crew" : "cast");
        int thisYear = Calendar.getInstance().get(Calendar.YEAR);
        List<JSONObject> works = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject w = list.getJSONObject(i);
            if (directs && !"Director".equals(w.optString("job")) && !"Creator".equals(w.optString("job"))) continue;
            String role = w.optString("character", "");
            if (NOT_A_PART.matcher(role).matches()) continue;
            JSONArray gids = w.optJSONArray("genre_ids");
            boolean talk = false;
            for (int k = 0; gids != null && k < gids.length(); k++) talk |= gids.optInt(k) == 10767 || gids.optInt(k) == 10763;
            String type = w.optString("media_type");
            if (talk || !popularOnTmdb(w, "tv".equals(type)) || w.isNull("poster_path")) continue;
            if (q.type != null && !q.type.equals(type)) continue;
            // A guest spot in a series or a cameo in a film isn't what they're known for.
            if (!directs && ("tv".equals(type) ? w.optInt("episode_count", 99) < 6 : w.optInt("order", 0) > 15)) continue;
            if (!genresMatch(q.genres, gids, "tv".equals(type))) continue;
            int y = Suggestions.parseInt(AFTER_YEAR.matcher(w.optString("tv".equals(type) ? "first_air_date" : "release_date", "")).replaceAll(""));
            if (q.yearMin > 0 && (y < q.yearMin || y > q.yearMax) || q.fresh && y < thisYear - 3) continue;
            if (!seen.add(w.optInt("id"))) continue;
            works.add(w);
        }
        if (q.fresh) {
            // Newest first.
            works.sort((x, y) -> date(y).compareTo(date(x)));
        } else if (q.best) {
            // Best rated, among the well known.
            works.sort((x, y) -> Double.compare(y.optDouble("vote_average") * Math.log10(y.optDouble("vote_count")),
                    x.optDouble("vote_average") * Math.log10(x.optDouble("vote_count"))));
        } else {
            // Best known first, leading roles before supporting ones.
            works.sort((x, y) -> Double.compare(fame(y), fame(x)));
        }
        List<Result> out = new ArrayList<>();
        for (JSONObject w : works) {
            Result res = tmdbResult(w);
            res.role = directs ? "Director" : w.optString("character", "");
            out.add(res);
            if (out.size() >= MAX) break;
        }
        if (out.isEmpty()) return null;
        // "Comedies with Will Ferrell", "New Films with Tom Hardy".
        StringBuilder h = new StringBuilder();
        if (q.fresh) h.append("New ");
        else if (q.best) h.append("Best ");
        if (q.decade != null) h.append(q.decade).append(' ');
        h.append(genreName(q, "tv".equals(q.type) ? "Series" : "movie".equals(q.type) ? "Films" : ""));
        // "Starring Tom Hardy", "Comedies with Will Ferrell", "Films Directed by Greta Gerwig".
        String lead = h.toString().trim();
        Person found = new Person();
        found.name = name;
        found.works = out;
        found.heading = lead.isEmpty() ? (directs ? "Directed by " : "Starring ") + name
                : lead + (directs ? " Directed by " : " with ") + name;
        return found;
    }

    static double fame(JSONObject w) {
        double lead = w.has("episode_count") ? (w.optInt("episode_count") >= 10 ? 1 : 0.5)
                : w.optInt("order", 0) <= 2 ? 1 : w.optInt("order", 0) <= 6 ? 0.6 : 0.3;
        return Math.pow(w.optDouble("vote_count", 1), 0.8) * Math.pow(w.optDouble("popularity", 1), 0.3) * lead;
    }

    static String date(JSONObject w) {
        return w.optString("release_date", w.optString("first_air_date", ""));
    }

    static boolean genresMatch(List<Genre> gs, JSONArray gids, boolean tv) {
        List<String> have = new ArrayList<>();
        for (int k = 0; gids != null && k < gids.length(); k++) have.add(String.valueOf(gids.optInt(k)));
        for (Genre g : gs) {
            List<String> ids = tmdbIds(g, tv);
            if (ids.isEmpty()) continue;
            int n = 0;
            for (String id : ids) if (have.contains(id)) n++;
            if (g.all ? n < ids.size() : n == 0) return false;
        }
        return true;
    }

    /** A TMDB film or series (from search, credits or discover) as a result; its page is found on open. */
    static Result tmdbResult(JSONObject w) {
        Result res = new Result();
        boolean tv = "tv".equals(w.optString("media_type"));
        res.type = tv ? "tv" : "movie";
        res.title = Suggestions.cleanTitle(w.optString(tv ? "name" : "title"));
        keyWords(res.title);  // worked out here, off the screen's thread: matching it later is a lookup
        String date = w.optString(tv ? "first_air_date" : "release_date", "");
        res.year = date.length() >= 4 ? date.substring(0, 4) : "";
        res.tmdbId = w.optInt("id");
        res.poster = "https://image.tmdb.org/t/p/w342" + w.optString("poster_path");
        if (!w.isNull("backdrop_path")) res.backdrop = "https://image.tmdb.org/t/p/w1280" + w.optString("backdrop_path");
        return res;
    }

    /**
     * A title found through TMDB (an actor's film) as a JustWatch title, for its page: searched by
     * name and matched by TMDB id, else the closest name. Off the main thread.
     */
    Result resolve(Result t) {
        try {
            JSONObject filter = new JSONObject().put("searchQuery", t.title)
                    .put("objectTypes", new JSONArray().put("tv".equals(t.type) ? "SHOW" : "MOVIE"));
            JSONArray edges = popular(filter, 10, "POPULAR");
            Result best = null;
            for (int i = 0; i < edges.length(); i++) {
                Result r = parse(edges.getJSONObject(i).getJSONObject("node"), mine());
                if (r.tmdbId == t.tmdbId) return r;
                if (best == null && matchScore(t.title, r.title) >= 100) best = r;
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- one title

    /**
     * One JustWatch title as a result: its art, year, scores, genres, where it's made, and the
     * services of yours (mine) it's on.
     */
    static Result parse(JSONObject n, List<Suggestions.Provider> mine) throws Exception {
        JSONObject ct = n.getJSONObject("content");
        Result r = new Result();
        r.raw = ct.optString("title");
        r.title = Suggestions.cleanTitle(r.raw);
        keyWords(r.title);  // worked out here, off the screen's thread: matching it later is a lookup
        r.id = n.optString("id");
        JSONArray bds = ct.optJSONArray("backdrops");
        if (bds != null && bds.length() > 0) {
            r.backdrop = "https://images.justwatch.com" + bds.getJSONObject(0).optString("backdropUrl")
                    .replace("{profile}", "s1920").replace("{format}", "jpg");
        }
        int y = ct.optInt("originalReleaseYear", 0);
        r.year = y > 0 ? String.valueOf(y) : "";
        JSONObject ext = ct.optJSONObject("externalIds");
        r.tmdbId = ext == null ? 0 : Suggestions.parseInt(ext.optString("tmdbId"));
        JSONArray pc = ct.optJSONArray("productionCountries");
        for (int k = 0; pc != null && k < pc.length(); k++) r.countries.add(pc.optString(k));
        JSONArray gs = ct.optJSONArray("genres");
        for (int k = 0; gs != null && k < gs.length(); k++) r.genres.add(gs.getJSONObject(k).optString("shortName"));
        JSONObject sc = ct.optJSONObject("scoring");
        if (sc != null) {
            r.imdb = sc.optDouble("imdbScore", 0);
            r.votes = sc.optInt("imdbVotes", 0);
            r.pop = sc.optDouble("tmdbPopularity", 0);
            if (!sc.isNull("tomatoMeter")) r.tomato = sc.optInt("tomatoMeter", -1);
            r.certified = sc.optBoolean("certifiedFresh", false);
        }
        r.type = "SHOW".equals(n.optString("objectType")) ? "tv" : "movie";
        String poster = ct.optString("posterUrl", "");
        r.poster = poster.isEmpty() ? null
                : "https://images.justwatch.com" + poster.replace("{profile}", "s332").replace("{format}", "jpg");
        JSONArray offers = n.optJSONArray("offers");
        // Who streams it by subscription, and the services whose paid add-on channels do (Apple TV
        // on Prime Video): a free offer from one of those is a sample episode, not the title.
        Set<String> paid = new HashSet<>();
        for (int k = 0; offers != null && k < offers.length(); k++) {
            JSONObject o = offers.getJSONObject(k);
            JSONObject pk = o.optJSONObject("package");
            if (pk == null || !"FLATRATE".equals(o.optString("monetizationType"))) continue;
            paid.add(pk.optString("technicalName"));
            JSONObject parent = pk.optJSONObject("addonParent");
            if (parent != null) paid.add(parent.optString("technicalName"));
        }
        for (Suggestions.Provider p : mine) {
            for (int k = 0; offers != null && k < offers.length(); k++) {
                JSONObject o = offers.getJSONObject(k);
                String m = o.optString("monetizationType"), tech = o.getJSONObject("package").optString("technicalName");
                if (!p.jwTech.equals(tech)) continue;
                // A title is on a paid service when its subscription includes it: Prime Video's free
                // first episode of an Apple TV series doesn't make the series Prime's. On the free
                // services (iPlayer, ITVX, Channel 4) free and with-ads titles count too.
                boolean free = (m.equals("FREE") || m.equals("ADS")) && Suggestions.FREE_TO_WATCH.contains(p.id) && !paid.contains(tech);
                if (!m.equals("FLATRATE") && !free) continue;
                Suggestions.Item it = new Suggestions.Item();
                it.title = r.title;
                it.type = r.type;
                it.providerId = p.id;
                it.link = o.optString("standardWebURL");
                r.offers.add(it);
                break;
            }
        }
        for (int k = 0; offers != null && k < offers.length(); k++) {
            JSONObject o = offers.getJSONObject(k);
            String m = o.optString("monetizationType");
            if (m.equals("RENT") || m.equals("BUY")) r.rentBuy = true;
            JSONObject pk = o.optJSONObject("package");
            if (pk != null && UK_CHANNELS.contains(pk.optString("technicalName"))) r.ukChannel = true;
        }
        return r;
    }

    // ---------------------------------------------------------------- matching words

    static final Set<String> SMALL = new HashSet<>(Arrays.asList(
            "the", "a", "an", "and", "of", "in", "on", "to", "for", "with"));

    /** One spelling for words the UK and US spell differently (neighbour/neighbor, colour, centre). */
    static String fold(String w) {
        if (w.length() > 4 && w.contains("our") && !w.startsWith("our") && !w.equals("tour") && !w.equals("hour")) {
            w = w.replace("our", "or");
        }
        if (w.endsWith("tre") && w.length() > 4) w = w.substring(0, w.length() - 3) + "ter";
        if (w.endsWith("ise") && w.length() > 5) w = w.substring(0, w.length() - 3) + "ize";
        return w;
    }

    static final Map<String, String> NUMBERS = new HashMap<>();

    static {
        String[] n = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten"};
        for (int i = 0; i < n.length; i++) NUMBERS.put(n[i], String.valueOf(i));
    }

    static final java.util.regex.Pattern NOT_LETTER = java.util.regex.Pattern.compile("[^a-z0-9]");
    /** The accents NFD splits off a letter. */
    static final java.util.regex.Pattern MARKS = java.util.regex.Pattern.compile("\\p{M}+");

    static String literal(String s) {
        return NOT_LETTER.matcher(unaccent(s).toLowerCase(Locale.UK)).replaceAll("");
    }

    /** Accents taken off ("Pokémon" is "Pokemon", "Amélie" "Amelie"), so a letter with one is still that letter. */
    static String unaccent(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) >= 0x80) return MARKS.matcher(java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)).replaceAll("");
        }
        return s;  // plain letters already: most titles, and no work
    }

    /**
     * Answers already worked out for a name (norm, keyWords), so the same names aren't worked out
     * again and again: a search compares every title it finds many times over (merging, ranking),
     * and the screen compares them once more as it lays the shelves out. Read from any thread
     * without waiting on another; it holds up to twice its limit, the older half dropped at once.
     */
    static final class Memo<V> {
        private final int limit;
        private volatile Map<String, V> recent = new java.util.concurrent.ConcurrentHashMap<>();
        private volatile Map<String, V> older = new java.util.concurrent.ConcurrentHashMap<>();

        Memo(int limit) {
            this.limit = limit;
        }

        V get(String k) {
            V v = recent.get(k);
            if (v == null) {
                v = older.get(k);
                if (v != null) put(k, v);  // still in use: kept
            }
            return v;
        }

        void put(String k, V v) {
            Map<String, V> now = recent;
            now.put(k, v);
            if (now.size() < limit) return;
            synchronized (this) {
                if (recent != now) return;
                older = now;
                recent = new java.util.concurrent.ConcurrentHashMap<>();
            }
        }
    }

    static final Memo<String> NORMED = new Memo<>(256);
    static final Memo<List<String>> KEY_WORDS = new Memo<>(256);

    /**
     * The words of a name that matter for matching it: no small words, and UK/US spellings and
     * numbers written one way. The list is shared (Memo), so it's never to be changed.
     */
    static List<String> keyWords(String s) {
        List<String> kept = KEY_WORDS.get(s);
        if (kept != null) return kept;
        List<String> out = new ArrayList<>();
        for (String w : norm(s).split(" ")) {
            if (w.isEmpty() || SMALL.contains(w)) continue;
            out.add(fold(NUMBERS.containsKey(w) ? NUMBERS.get(w) : w));
        }
        if (out.isEmpty()) for (String w : norm(s).split(" ")) if (!w.isEmpty()) out.add(fold(w));
        kept = Collections.unmodifiableList(out);
        KEY_WORDS.put(s, kept);
        return kept;
    }

    /**
     * The same word, allowing for a typo ("bridgerten"): 2. The start of it, as the last word being
     * typed ("neighbo", and "pu" for Pulp Fiction from the first letter on): 1, which can't make an
     * exact title (Dune isn't The Dunes). Otherwise 0.
     */
    static int sameWord(String a, String b, boolean last) {
        if (a.equals(b)) return 2;
        if (a.length() >= 5 && b.length() >= 5 && edits(a, b) <= (Math.min(a.length(), b.length()) >= 8 ? 2 : 1)) return 2;
        return last && b.startsWith(a) ? 1 : 0;
    }

    /**
     * The word being typed is only one or two letters ("pu", "the o"). JustWatch matches so few
     * letters only as a whole word (Pu-239, and The Last Emperor for Pu Yi), not as the start of one,
     * so such a search is helped out (completions) and keeps only titles that start that way.
     */
    static boolean typingShort(String text) {
        String[] w = norm(text).split(" ");
        return w[w.length - 1].length() < 3;
    }

    /**
     * The title matches only because the word being typed starts one of its words ("pu" for Pulp
     * Fiction, "slow h" for Slow Horses): what's meant isn't clear yet, so nothing related to it is
     * shown. Typed in full ("dune" for Dune: Part Two), it is.
     */
    static boolean partly(String q, String title) {
        if (matchScore(q, title) >= 100) return false;
        List<String> qw = keyWords(q);
        if (qw.isEmpty()) return false;
        String last = qw.get(qw.size() - 1);
        for (String t : keyWords(title)) if (sameWord(last, t, false) == 2) return false;
        return true;
    }

    /** How well a title has to match what's typed to be shown: starting with it while it's short. */
    static double enough(String text) {
        return typingShort(text) ? 85 : 60;
    }

    /** Letters added, dropped or changed between two words; two neighbours swapped ("thigns") is one slip. */
    static int edits(String a, String b) {
        int[] prev2 = new int[b.length() + 1], prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                cur[j] = Math.min(Math.min(cur[j - 1], prev[j]) + 1, prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    cur[j] = Math.min(cur[j], prev2[j - 2] + 1);
                }
            }
            int[] t = prev2;
            prev2 = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    /**
     * How well a title matches what was asked for, by its words rather than its letters: 100 when
     * they're the same title (spelling and small words aside), 85 when every word asked for starts
     * the title in order, 65 when every word is somewhere in it (or the one being typed starts a word
     * out of order: "punch d" isn't Donkey Punch), and less the fewer words it shares.
     * Spoken words count as one: "spider man" is "Spider-Man", "two" is "2".
     */
    static double matchScore(String q, String title) {
        List<String> qw = keyWords(q), tw = keyWords(title);
        if (qw.isEmpty() || tw.isEmpty()) return 0;
        // "The Office (US)", "The Traitors: UK": where it's from isn't part of its name.
        String last = tw.get(tw.size() - 1);
        if (tw.size() > 1 && (last.equals("uk") || last.equals("us") || last.equals("usa")) && !qw.contains(last)) {
            tw = new ArrayList<>(tw.subList(0, tw.size() - 1));
        }
        // "spiderman" for "Spider-Man", "spider man" for "Spiderman".
        String qj = String.join("", qw), tj = String.join("", tw);
        if (qj.equals(tj)) return 100;
        int hit = 0, pos = 0;
        boolean inOrder = true, begun = false;
        boolean[] used = new boolean[tw.size()];
        for (int i = 0; i < qw.size(); i++) {
            int found = -1;
            for (int j = 0; j < tw.size(); j++) {
                int same = used[j] ? 0 : sameWord(qw.get(i), tw.get(j), i == qw.size() - 1);
                if (same > 0) {
                    found = j;
                    begun |= same == 1;
                    break;
                }
            }
            if (found < 0) continue;
            used[found] = true;
            hit++;
            if (found != pos) inOrder = false;
            pos = found + 1;
        }
        double qCov = hit / (double) qw.size();
        if (qCov < 1) return tj.startsWith(qj) && qj.length() >= 4 ? 85 : 40 * qCov;
        if (hit == tw.size()) return begun ? (inOrder ? 85 : 65) : 100;
        return inOrder ? 85 : 65;
    }

    static final Set<String> SEQUEL_WORDS = new HashSet<>(Arrays.asList(
            "ii", "iii", "iv", "v", "vi", "part", "chapter", "returns", "reloaded", "revolutions", "rises",
            "resurrection", "forever", "again", "begins", "legacy", "reborn", "redemption"));
    static final java.util.regex.Pattern DIGITS = java.util.regex.Pattern.compile("\\d+");

    /**
     * r carries on from meant: its name starts with meant's and goes on as sequels and spin-offs do,
     * with a number ("Moana 2"), a subtitle ("Dune: Part Two", "Dune: Prophecy") or a sequel word.
     */
    static boolean sequel(Result meant, Result r) {
        List<String> mw = keyWords(meant.title), rw = keyWords(r.title);
        if (rw.size() <= mw.size() || !rw.subList(0, mw.size()).equals(mw)) return false;
        String next = rw.get(mw.size());
        if (DIGITS.matcher(next).matches() || SEQUEL_WORDS.contains(next)) return true;
        String name = r.raw.isEmpty() ? r.title : r.raw;
        int colon = name.indexOf(':');
        return colon > 0 && norm(name.substring(0, colon)).equals(norm(meant.title));
    }

    /** The UK broadcasters' own players: iPlayer, ITVX, Channel 4, My5, U. */
    static final Set<String> UK_CHANNELS = new HashSet<>(Arrays.asList("bbc", "itv", "itvx", "all4", "my5", "uktvplay"));

    /**
     * The bar every result clears, whatever the search: well enough known (IMDb votes) or much
     * watched now (TMDB popularity, for what's new), so nothing obscure is shown. Series get far
     * fewer votes than films, British films fewer than Hollywood's, and British series on their
     * own channels fewer still (Gladiators, Race Across the World), so their bars are lower. Your
     * own library is always shown.
     */
    static boolean popular(Result r) {
        if (r.jellyfin != null) return true;
        boolean tv = "tv".equals(r.type), british = r.countries.contains("GB");
        if (r.votes >= (tv ? 2000 : british ? 10000 : 20000) || r.pop >= (tv ? 8 : 15)) return true;
        return tv && r.ukChannel && british && r.votes >= 300;
    }

    /** As popular, for a TMDB title (an actor's work, a subject's): TMDB's own counts, a thirtieth to a hundredth of IMDb's. */
    static boolean popularOnTmdb(JSONObject w, boolean tv) {
        return w.optInt("vote_count") >= (tv ? 80 : 500) || w.optDouble("popularity") >= (tv ? 8 : 15);
    }

    /** How well known a title is: its audience (IMDb votes) and how much it's watched now (TMDB). */
    static double fame(Result r) {
        return Math.log10(1 + r.votes) + Math.log10(1 + r.pop);
    }

    static final Set<String> WEST = new HashSet<>(Arrays.asList(
            "GB", "IE", "US", "CA", "AU", "NZ", "FR", "DE", "ES", "IT", "NL", "BE", "LU", "SE", "NO", "DK", "FI",
            "IS", "AT", "CH", "PT", "PL", "CZ"));

    static boolean western(Result r) {
        if (r.countries.isEmpty()) return false;
        for (String c : r.countries) if (WEST.contains(c)) return true;
        return false;
    }

    static final java.util.regex.Pattern YEAR_IN_BRACKETS = java.util.regex.Pattern.compile("\\(\\d{4}\\)");
    static final java.util.regex.Pattern APOSTROPHES = java.util.regex.Pattern.compile("['\u2019]");
    static final java.util.regex.Pattern NOT_WORD = java.util.regex.Pattern.compile("[^a-z0-9 ]");

    /** Lower case, no accents or punctuation, a leading "the" and trailing year dropped: for matching titles. */
    static String norm(String t) {
        String n = NORMED.get(t);
        if (n != null) return n;
        String s = YEAR_IN_BRACKETS.matcher(unaccent(t).toLowerCase(Locale.UK)).replaceAll(" ").replace("&", " and ");
        s = SPACES.matcher(NOT_WORD.matcher(APOSTROPHES.matcher(s).replaceAll("")).replaceAll(" ")).replaceAll(" ").trim();
        n = s.startsWith("the ") ? s.substring(4) : s;
        NORMED.put(t, n);
        return n;
    }
}
