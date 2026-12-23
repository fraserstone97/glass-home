package app.glasshome.launcher;

import android.app.Activity;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What's different on Amazon's Fire TV. On every other TV `on` is false, and real() and usual()
 * hand back what they're given.
 * - Some apps go by other package names there (YouTube, Prime Video, Apple TV). The rest of Home
 * keeps to the Android TV names; real() turns one into the app installed here, usual() back again.
 * - Android's settings actions open an empty screen (CTSDummySettingsHandler) that drops you in
 * Amazon's home, so settings() names Amazon's own screens.
 * - The Home button is Amazon's home screen's. The Home Redirect app hands it over.
 */
final class FireTv {
    static final String HOME_REDIRECT = "app.homeredirect.tv";
    private static final String AMAZON_HOME = "com.amazon.tv.launcher";

    /** Corrections for this TV, put here over adb (CopyProvider): "app:NAME" is a package, "link:NAME" a live link. */
    static final String STORE = "firetv";

    /** Name on Android TV; its names on screen; its other package names, the Fire TV one first ("" if not known). */
    private static final String[][] APPS = {
            {"bbc.iplayer.android", "bbc iplayer|iplayer", "", "uk.co.bbc.iplayer"},
            {"air.ITVMobilePlayer", "itvx|itv hub", "", "air.ITVxMediaPlayer", "com.candyspace.itvplayer"},
            {"com.channel4.ondemand", "channel 4|all 4", "com.channel4.ondemand"},
            {"com.channel5.my5", "5|my5|channel 5", "", "com.mobileiq.demand5", "com.channel5.my5sony"},
            {"com.netflix.ninja", "netflix", "com.netflix.ninja"},
            {"com.amazon.amazonvideo.livingroom", "prime video|amazon prime video", "com.amazon.firebat", "com.amazon.avod"},
            {"com.disney.disneyplus", "disney+", "com.disney.disneyplus"},
            {"com.google.android.youtube.tv", "youtube", "com.amazon.firetv.youtube"},
            {"com.google.android.youtube.tvmusic", "youtube music", ""},
            {"com.apple.atve.androidtv.appletv", "apple tv|apple tv+", "com.apple.atve.amazon.appletv"},
            {"com.bskyb.nowtv.beta", "now|now tv", "", "com.nowtv.androidtv"},
            {"com.wbd.stream", "hbo max|max", "com.wbd.stream", "com.wbd.hbomax", "com.hbo.hbonow"},
            {"com.cbs.ca", "paramount+", "", "com.cbs.ott"},
            {"com.discovery.dplay", "discovery+", "", "com.discovery.discoveryplus.mobile", "com.discovery.discoveryplus.androidtv"},
            {"com.spotify.tv.android", "spotify", "com.spotify.tv.android"},
            {"com.plexapp.android", "plex", "com.plexapp.android"},
            {"org.videolan.vlc", "vlc|vlc for fire", "org.videolan.vlc"},
            {"uk.co.bbc.sounds", "bbc sounds", ""},
            {"com.android.vending", "appstore|amazon appstore", "com.amazon.venezia"},
    };

    /** Amazon's own entries that aren't apps to open from Home, and Home Redirect (Settings opens it). */
    private static final Set<String> NOT_APPS = new HashSet<>(Arrays.asList(
            AMAZON_HOME, "com.amazon.tv.settings.v2", "com.amazon.tv.settings", HOME_REDIRECT));

    /** This is a Fire TV. */
    static boolean on;
    private static Context app;
    private static Map<String, String> toReal, toUsual;
    /** When the screen last came on (uptime): Home Redirect opens Home again by itself as the TV wakes. */
    private static long wokeAt;

    private FireTv() {
    }

    static void start(Context c) {
        app = c;
        on = "Amazon".equalsIgnoreCase(Build.MANUFACTURER) || Suggestions.installed(c, AMAZON_HOME);
        if (!on) return;
        c.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                wokeAt = SystemClock.uptimeMillis();
            }
        }, new IntentFilter(Intent.ACTION_SCREEN_ON));
    }

    // ---------------------------------------------------------------- apps

    /** The app installed here for an Android TV package name; the name itself when there's none. */
    static String real(String usual) {
        if (!on || usual == null) return usual;
        String p = names(true).get(usual);
        return p == null ? usual : p;
    }

    /** The Android TV package name of an app installed here. */
    static String usual(String real) {
        if (!on || real == null) return real;
        String p = names(false).get(real);
        return p == null ? real : p;
    }

    /** An app came or went: its names are looked up again. */
    static synchronized void forget() {
        toReal = toUsual = null;
    }

    private static synchronized Map<String, String> names(boolean real) {
        if (toReal == null) {
            Map<String, String> r = new HashMap<>(), u = new HashMap<>(), labels = null;
            SharedPreferences fixed = app.getSharedPreferences(STORE, Context.MODE_PRIVATE);
            for (String[] a : APPS) {
                String found = fixed.getString("app:" + a[0], "");
                if (found.isEmpty()) found = null;
                if (found == null && Suggestions.installed(app, a[0])) found = a[0];
                for (int i = 2; found == null && i < a.length; i++) {
                    if (!a[i].isEmpty() && Suggestions.installed(app, a[i])) found = a[i];
                }
                if (found == null) {
                    if (labels == null) labels = labels();
                    for (String name : a[1].split("\\|")) if (found == null) found = labels.get(name);
                }
                if (found == null) continue;
                r.put(a[0], found);
                u.put(found, a[0]);
            }
            toReal = r;
            toUsual = u;
        }
        return real ? toReal : toUsual;
    }

    /** Every app with something to open, by its name on screen. */
    private static Map<String, String> labels() {
        Map<String, String> out = new HashMap<>();
        PackageManager pm = app.getPackageManager();
        for (String category : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(category), 0)) {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(app.getPackageName())) continue;
                for (CharSequence l : new CharSequence[]{ri.loadLabel(pm), ri.activityInfo.applicationInfo.loadLabel(pm)}) {
                    String name = l.toString().trim().toLowerCase(Locale.ROOT);
                    if (!out.containsKey(name)) out.put(name, pkg);
                }
            }
        }
        return out;
    }

    static boolean notApp(String pkg) {
        return on && NOT_APPS.contains(pkg);
    }

    /** The page to get an app from: Google Play's, or Amazon's Appstore's (a search, if its name there isn't known). */
    static Intent store(String usual, String name) {
        if (!on) return new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + usual));
        String pkg = "";
        for (String[] a : APPS) if (a[0].equals(usual)) pkg = a[2];
        return new Intent(Intent.ACTION_VIEW, Uri.parse("amzn://apps/android?"
                + (pkg.isEmpty() ? "s=" + Uri.encode(name) : "p=" + pkg)));
    }

    /**
     * The Guide's live link for a channel, when one has been set for its app here: a web address, or
     * an intent: one, with {slug} and {id} for the channel. Null when there's none.
     */
    static Intent live(String usual, String slug, String id) {
        if (!on) return null;
        String t = app.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString("link:" + usual, "");
        if (t.isEmpty()) return null;
        try {
            return Intent.parseUri(t.replace("{slug}", slug == null ? "" : slug).replace("{id}", id == null ? "" : id),
                    Intent.URI_INTENT_SCHEME).setPackage(real(usual));
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** What the Guide would do here, for whoever sets this TV up: each channel app, and what opens its channel. */
    static String guide() {
        String[][] first = {{"bbc.iplayer.android", "https://www.bbc.co.uk/iplayer/live/bbcone"},
                {"air.ITVMobilePlayer", "https://www.itv.com/hub/itv"},
                {"com.channel4.ondemand", "https://www.channel4.com/now/C4"},
                {"com.channel5.my5", "https://www.channel5.com/live/channel5"}};
        StringBuilder out = new StringBuilder();
        for (String[] f : first) {
            GuideData.Channel ch = new GuideData.Channel();
            ch.pkg = f[0];
            ch.live = f[1];
            String how = "start";
            for (Intent i : GuideActivity.liveLinks(ch)) {
                if (how.equals("start") && i.resolveActivity(app.getPackageManager()) != null) how = i.toUri(Intent.URI_INTENT_SCHEME);
            }
            String real = real(f[0]);
            out.append(f[0]).append(' ').append(Suggestions.installed(app, real) ? real + " " + how : "- -").append('\n');
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- settings

    private static final String[]
            MAIN = {AMAZON_HOME + "/.ui.MainSettingsActivity", AMAZON_HOME + "/.ui.SettingsActivity"},
            NETWORK = {"com.amazon.tv.settings.v2/.tv.network.NetworkActivity"},
            PICTURE = {"com.amazon.tv.settings.v2/.tv.display_sounds.DisplayAndSoundsActivity"};

    /** A settings screen: Amazon's own for the action, or its main Settings. */
    static Intent settings(String action) {
        Intent asked = new Intent(action);
        if (!on) return asked;
        switch (action) {
            case Settings.ACTION_SETTINGS: break;
            case Settings.ACTION_WIFI_SETTINGS: asked = first(NETWORK, asked); break;
            case Settings.ACTION_DISPLAY_SETTINGS:
            case "android.settings.SOUND_SETTINGS": asked = first(PICTURE, asked); break;
            default: break;
        }
        return !action.equals(Settings.ACTION_SETTINGS) && works(asked) ? asked : first(MAIN, asked);
    }

    /** The intent if this TV has a real screen for it, else Amazon's main Settings. */
    static Intent orSettings(Intent i) {
        return !on || works(i) ? i : settings(Settings.ACTION_SETTINGS);
    }

    private static Intent first(String[] screens, Intent otherwise) {
        for (String s : screens) {
            try {
                ComponentName cn = ComponentName.unflattenFromString(s);
                ActivityInfo ai = app.getPackageManager().getActivityInfo(cn, 0);
                if (ai.exported && ai.permission == null) return new Intent().setComponent(cn);
            } catch (PackageManager.NameNotFoundException e) {
                // not on this Fire OS
            }
        }
        return otherwise;
    }

    private static boolean works(Intent i) {
        ComponentName cn = i.resolveActivity(app.getPackageManager());
        return cn != null && !empty(cn);
    }

    /** One of the empty screens TVs answer settings actions with, to pass Android's tests. */
    static boolean empty(ComponentName cn) {
        return cn.getClassName().contains("Stub") || cn.getClassName().contains("CTSDummy");
    }

    // ---------------------------------------------------------------- the Home button

    /** Home Redirect is here and running, so the Home button opens Home. */
    static boolean homeRedirected(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(), "enabled_accessibility_services");
        return on != null && on.contains(HOME_REDIRECT + "/") && Suggestions.installed(c, HOME_REDIRECT);
    }

    /** Home Redirect's own screen, where its switch is, or what it is when it isn't here. */
    static void openHomeRedirect(Activity a) {
        Intent i = Suggestions.launchIntent(a, HOME_REDIRECT);
        if (i != null && Suggestions.start(a, i)) return;
        Perms.alert(a, "Home Button", "Fire TV keeps the Home button for Amazon’s home screen. A small app called "
                + "Home Redirect hands it to " + a.getString(R.string.app_name) + ". Whoever set this up can add it.");
    }

    /** Home itself: named on a Fire TV, where asking for the home screen brings Amazon's. */
    static Intent home(Context c) {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        return on ? i.setClass(c, MainActivity.class) : i;
    }

    private static long homeAt;

    /**
     * Home pressed twice, from when each press reached Home: Home Redirect opens Home for every
     * press, so the remote's own presses are never seen here (KeysService). Not as the TV wakes,
     * when it opens Home more than once by itself, nor without Instant Home (see straight).
     */
    static boolean homeTwice(Intent i) {
        if (!on || !i.hasCategory(Intent.CATEGORY_HOME)) return false;
        long now = SystemClock.uptimeMillis(), gap = now - homeAt;
        boolean twice = gap < TWICE_MS && now - wokeAt > WAKING_MS && straight();
        homeAt = twice ? 0 : now;
        return twice;
    }

    /**
     * Whether Home came up with Amazon's staying out of the way, as with Instant Home. Without it, each
     * press opens Amazon's first, and Home Redirect then opens Home over and over until it's in front,
     * which looks just like more presses.
     */
    private static boolean straight() {
        UsageStatsManager um = app.getSystemService(UsageStatsManager.class);
        long now = System.currentTimeMillis();
        UsageEvents events = um == null || !Perms.hasUsageAccess(app) ? null : um.queryEvents(now - 8_000, now);
        if (events == null) return false;
        UsageEvents.Event e = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && AMAZON_HOME.equals(e.getPackageName())) return false;
        }
        return true;
    }

    /** As KeysService's, and a little more for the time Home takes to come up. */
    private static final long TWICE_MS = 550, WAKING_MS = 10_000;
}
