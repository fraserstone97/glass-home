package app.glasshome.launcher;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The speakers' own mute, shown while it's on, as a TV shows its own.
 *
 * KEF's wireless speakers (LSX II, LS50 Wireless II, LS60) on the TV's HDMI ARC take the remote's
 * mute over HDMI-CEC but never tell the TV: after a mute press they send no audio status, so Android
 * can't know (its music volume always reads unmuted). They do say so on the home network, through
 * the API their KEF Connect app uses: found by name (mDNS, _kef-info._tcp), read with getData, and
 * followed with an event queue whose long poll answers the moment mute changes.
 *
 * One thread in Home's process (KeysService keeps it running), resting while the screen is off, the
 * sound isn't going out over HDMI ARC or optical, or no such speakers answer. The state is shown in
 * Home's clock pill, by the Guide's clock and in Control Centre's Sound tile; over everything else
 * it's a small glass circle where Home's gear sits, a window of KeysService's (an accessibility
 * overlay) holding one picture drawn once.
 *
 * The speakers' own name (as set in their app) is read once too, for the Sound tile in place of
 * the connection's (name()). It stays on the TV, in this app's own settings, and is never logged.
 */
final class SpeakerMute {
    private SpeakerMute() { }

    static final String SERVICE = "_kef-info._tcp";
    static final String MUTE = "settings:/mediaPlayer/mute";
    static final String SOURCE = "settings:/kef/play/physicalSource";
    static final String NAME = "settings:/deviceName";
    /** How long one long poll waits for a change before asking again (s). */
    static final int POLL_S = 25;
    /** How long a search for speakers listens (ms). */
    static final long FIND_MS = 4000;
    /** Between searches that found none: from this, doubling to LOOK_MAX_MS. */
    static final long LOOK_MIN_MS = 2 * 60_000L, LOOK_MAX_MS = 30 * 60_000L;
    /** A screen of Glass Home's that shows mute itself has gone: the corner pill waits this long (ms),
     *  so passing from Home to Control Centre and back doesn't flash it. */
    static final long COVER_GAP_MS = 300;
    /** The speakers' name is shown only if they've answered within this long (ms): the long poll answers every POLL_S. */
    static final long REACHED_MS = 2 * 60_000L;

    static final Handler main = new Handler(Looper.getMainLooper());
    private static final Object lock = new Object();
    private static Context app;
    private static Thread worker;
    private static boolean poked;
    /** Set when the screen comes back on: what was read before is stale, so read it afresh. */
    private static volatile boolean fresh;
    /** The request under way, so the screen going off can cut a long poll short. */
    private static volatile HttpURLConnection open;

    /** The speakers are muted while the TV's sound goes to them (read on the main thread). */
    private static boolean muted;
    /** The speakers' own name, once read (kept in the "speakers" prefs); null until then. */
    private static volatile String name;
    /** When the speakers last answered (elapsedRealtime), 0 if not yet. */
    private static volatile long reachedAt;
    /** The service name the speakers chosen by find() go by on the network: their name if they don't give one. */
    private static volatile String foundAs;
    private static final Set<Runnable> listeners = new HashSet<>();

    /** Muted now: for the screens that show it themselves. */
    static boolean muted() {
        return muted;
    }

    /** Told (on the main thread) whenever muted() changes; listen while on screen. */
    static void listen(Runnable r) {
        listeners.add(r);
    }

    static void unlisten(Runnable r) {
        listeners.remove(r);
    }

    /** Starts following the speakers, once; Home and KeysService both call it. */
    static void start(Context c) {
        if (worker != null) return;
        app = c.getApplicationContext();
        BroadcastReceiver screen = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                    show(false);  // nothing to see, and the next wake reads it afresh
                    HttpURLConnection h = open;
                    if (h != null) h.disconnect();  // the TV takes Wi-Fi down in standby: don't wait for it
                }
                fresh = true;
                poke();
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(screen, f, Context.RECEIVER_EXPORTED);
        else app.registerReceiver(screen, f);
        app.getSystemService(AudioManager.class).registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) {
                poke();
            }

            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) {
                if (!toSpeakers()) show(false);
                poke();
            }
        }, main);
        // Wi-Fi back after standby: ask at once rather than at the end of a wait.
        app.getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(
                new android.net.ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(android.net.Network n) {
                        poke();
                    }
                });
        worker = new Thread(SpeakerMute::follow, "SpeakerMute");
        worker.setDaemon(true);
        worker.start();
    }

    /** Wakes the thread from a rest, to look again now. */
    static void poke() {
        synchronized (lock) {
            poked = true;
            lock.notifyAll();
        }
    }

    static void rest(long ms) throws InterruptedException {
        synchronized (lock) {
            if (!poked) lock.wait(ms);
            poked = false;
        }
    }

    // ---------------------------------------------------------------- following the speakers

    static void follow() {
        SharedPreferences prefs = app.getSharedPreferences("speakers", Context.MODE_PRIVATE);
        String host = prefs.getString("host", null);
        name = prefs.getString("name", null);
        boolean named = false;  // their name read since they were found (or since start-up)
        String queue = null;
        long look = LOOK_MIN_MS;
        int fails = 0;
        while (true) {
            try {
                if (!ready()) {
                    show(false);
                    queue = null;
                    rest(60_000);
                    continue;
                }
                if (host == null) {
                    host = find();
                    if (host == null) {
                        rest(look);
                        look = Math.min(look * 2, LOOK_MAX_MS);
                        continue;
                    }
                    look = LOOK_MIN_MS;
                    named = false;
                    prefs.edit().putString("host", host).apply();
                }
                if (fresh) {
                    fresh = false;
                    queue = null;
                }
                if (queue == null) {
                    read(host);
                    if (!named) {
                        named = true;
                        readName(host, prefs);
                    }
                    queue = subscribe(host);
                }
                long asked = android.os.SystemClock.elapsedRealtime();
                String events = http(host + "/api/event/pollQueue?queueId=" + queue.replace("{", "%7B").replace("}", "%7D")
                        + "&timeout=" + POLL_S, null, (POLL_S + 15) * 1000);
                fails = 0;
                // Whatever changed, both are read again: simpler and surer than parsing each event.
                if (new org.json.JSONArray(events).length() > 0) {
                    read(host);
                } else if (android.os.SystemClock.elapsedRealtime() - asked < 1000) {
                    queue = null;  // nothing, at once: not waiting as it should, so not asked again in a tight loop
                    rest(5000);
                }
            } catch (IOException | org.json.JSONException | RuntimeException e) {
                queue = null;
                // Cut off by the screen going off: not the speakers' fault, and the top of the loop rests.
                boolean off = !ready();
                if (!off && ++fails >= 3) host = null;  // moved to another address, or gone: search again
                try {
                    if (!off) rest(Math.min(2000L << Math.min(fails, 5), 60_000L));
                } catch (InterruptedException ignored) {
                    return;
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** The screen is on and the TV's sound is going out to speakers of their own. */
    static boolean ready() {
        PowerManager pm = app.getSystemService(PowerManager.class);
        return pm.isInteractive() && toSpeakers();
    }

    /** The TV's sound goes out over HDMI ARC/eARC or optical, rather than its own speakers. */
    static boolean toSpeakers() {
        AudioManager am = app.getSystemService(AudioManager.class);
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                List<AudioDeviceInfo> to = am.getAudioDevicesForAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build());
                if (!to.isEmpty()) {
                    for (AudioDeviceInfo d : to) if (external(d)) return true;
                    return false;
                }
            } catch (RuntimeException ignored) {
                // not answered on this TV: whatever's connected, below
            }
        }
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) if (external(d)) return true;
        return false;
    }

    static boolean external(AudioDeviceInfo d) {
        int t = d.getType();
        return t == AudioDeviceInfo.TYPE_HDMI_ARC || t == AudioDeviceInfo.TYPE_HDMI_EARC
                || t == AudioDeviceInfo.TYPE_LINE_DIGITAL;
    }

    /** Reads mute and the speakers' input, and shows the result. */
    static void read(String host) throws IOException, org.json.JSONException {
        boolean m = value(host, MUTE).optBoolean("bool_", false);
        String source = value(host, SOURCE).optString("kefPhysicalSource", "");
        show(m && fromTv(source) && ready());
    }

    /**
     * The speakers are playing an input the TV could be on (HDMI, optical...), not off or playing
     * from a phone: muted then, it's the TV that can't be heard.
     */
    static boolean fromTv(String source) {
        switch (source) {
            case "standby": case "wifi": case "bluetooth": case "usb": return false;
            default: return true;
        }
    }

    static org.json.JSONObject value(String host, String path) throws IOException, org.json.JSONException {
        return new org.json.JSONArray(http(host + "/api/getData?path=" + path + "&roles=value", null, 4000)).getJSONObject(0);
    }

    /** A new event queue for mute and input changes; its id. */
    static String subscribe(String host) throws IOException {
        String body = "{\"subscribe\":[{\"path\":\"" + MUTE + "\",\"type\":\"itemWithValue\"},"
                + "{\"path\":\"" + SOURCE + "\",\"type\":\"itemWithValue\"}],\"unsubscribe\":[]}";
        String id = http(host + "/api/event/modifyQueue", body, 4000).trim().replace("\"", "");
        if (id.isEmpty()) throw new IOException("no queue");
        return id;
    }

    static String http(String url, String post, int readMs) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        open = h;
        try {
            h.setConnectTimeout(4000);
            h.setReadTimeout(readMs);
            h.setUseCaches(false);
            if (post != null) {
                h.setDoOutput(true);
                h.setRequestMethod("POST");
                h.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = h.getOutputStream()) {
                    o.write(post.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (h.getResponseCode() != 200) throw new IOException("HTTP " + h.getResponseCode());
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                reachedAt = android.os.SystemClock.elapsedRealtime();
                return out.toString("UTF-8");
            }
        } finally {
            open = null;
            h.disconnect();
        }
    }

    /**
     * The speakers' address (like "http://192.168.1.20"), searched for by name on the home network.
     * With more than one pair, the one playing an input the TV could be on. Null when none answer.
     */
    static String find() throws InterruptedException {
        NsdManager nsd = app.getSystemService(NsdManager.class);
        List<NsdServiceInfo> seen = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch first = new CountDownLatch(1);
        NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo s) {
                seen.add(s);
                first.countDown();
            }

            @Override public void onStartDiscoveryFailed(String type, int error) {
                first.countDown();
            }

            @Override public void onDiscoveryStarted(String type) { }
            @Override public void onDiscoveryStopped(String type) { }
            @Override public void onServiceLost(NsdServiceInfo s) { }
            @Override public void onStopDiscoveryFailed(String type, int error) { }
        };
        try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l);
        } catch (RuntimeException e) {
            return null;
        }
        try {
            if (first.await(FIND_MS, TimeUnit.MILLISECONDS)) Thread.sleep(1500);  // others answering too
        } finally {
            try {
                nsd.stopServiceDiscovery(l);
            } catch (RuntimeException ignored) {
                // never started
            }
        }
        List<NsdServiceInfo> all;
        synchronized (seen) {
            all = new ArrayList<>(seen);
        }
        String any = null, anyAs = null;
        for (NsdServiceInfo s : all) {
            String host = resolve(nsd, s);
            if (host == null) continue;
            try {
                if (fromTv(value(host, SOURCE).optString("kefPhysicalSource", ""))) {
                    foundAs = s.getServiceName();
                    return host;
                }
                if (any == null) {
                    any = host;
                    anyAs = s.getServiceName();
                }
            } catch (IOException | org.json.JSONException ignored) {
                // found, but not answering: the next one
            }
        }
        foundAs = anyAs;
        return any;
    }

    /**
     * Reads the speakers' own name and keeps it: their device name, else the name they go by on
     * the network without the id some add to it. A name read before stays if neither answers.
     */
    static void readName(String host, SharedPreferences prefs) {
        String n = null;
        try {
            n = tidyName(value(host, NAME).optString("string_", ""));
        } catch (IOException | org.json.JSONException ignored) {
            // not answered: the network name, below
        }
        if (n == null && foundAs != null) n = tidyName(withoutId(foundAs));
        if (n == null || n.equals(name)) return;
        name = n;
        prefs.edit().putString("name", n).apply();
    }

    /** Trimmed, and null when empty; cut short if it's long (the tile shortens it further). */
    static String tidyName(String n) {
        if (n == null) return null;
        n = n.trim();
        if (n.isEmpty()) return null;
        return n.length() > 40 ? n.substring(0, 40).trim() : n;
    }

    /**
     * A network service name without a trailing id: "(…)" at the end, or a run of hex digits with
     * a digit in it after a space, dash or underscore that's long enough not to be a year or a
     * room number ("Kitchen 2" and "Den 2024" stay as they are).
     */
    static String withoutId(String n) {
        n = n.replaceAll("\\s*[(\\[][^)\\]]*[)\\]]\\s*$", "");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*\\S)[\\s_-]+([0-9A-Fa-f]{4,12})$").matcher(n);
        if (m.matches()) {
            String id = m.group(2);
            if (id.matches(".*[0-9].*") && (id.length() >= 6 || id.matches(".*[A-Fa-f].*"))) n = m.group(1);
        }
        return n;
    }

    /**
     * The speakers' own name, while the TV's sound goes to them and they've answered in the last
     * couple of minutes; null otherwise, so the Sound tile names the connection instead.
     */
    static String name() {
        String n = name;
        if (n == null || app == null) return null;
        long ago = android.os.SystemClock.elapsedRealtime() - reachedAt;
        return reachedAt > 0 && ago < REACHED_MS && toSpeakers() ? n : null;
    }

    @SuppressWarnings("deprecation")  // resolveService: its replacement is Android 14+ only
    static String resolve(NsdManager nsd, NsdServiceInfo s) throws InterruptedException {
        String[] host = {null};
        CountDownLatch done = new CountDownLatch(1);
        try {
            nsd.resolveService(s, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int error) {
                    done.countDown();
                }

                @Override public void onServiceResolved(NsdServiceInfo i) {
                    host[0] = address(i);
                    done.countDown();
                }
            });
        } catch (RuntimeException e) {
            return null;
        }
        done.await(5, TimeUnit.SECONDS);
        return host[0];
    }

    /** An IPv4 address when there is one: no brackets or interface names to get wrong in a URL. */
    @SuppressWarnings("deprecation")  // getHost: getHostAddresses is Android 14+ only
    static String address(NsdServiceInfo i) {
        List<InetAddress> all = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 34) all.addAll(i.getHostAddresses());
        else if (i.getHost() != null) all.add(i.getHost());
        InetAddress pick = null;
        for (InetAddress a : all) {
            if (a instanceof Inet4Address) {
                pick = a;
                break;
            }
        }
        if (pick == null && !all.isEmpty() && !all.get(0).isLinkLocalAddress()) pick = all.get(0);
        if (pick == null) return null;
        String h = pick.getHostAddress();
        if (!(pick instanceof Inet4Address)) h = "[" + h + "]";
        int port = i.getPort();
        return "http://" + h + (port > 0 && port != 80 ? ":" + port : "");
    }

    // ---------------------------------------------------------------- showing it

    /** Sets the state from any thread; the screens and the corner pill follow on the main thread. */
    static void show(boolean m) {
        main.post(() -> {
            if (m == muted) return;
            muted = m;
            for (Runnable r : new ArrayList<>(listeners)) r.run();
            pill();
        });
    }

    /** KeysService while it runs: the corner pill is its window. */
    private static AccessibilityService host;
    private static ImageView pill;
    private static Bitmap picture;
    /** Glass Home's screens in front that show mute themselves (Home, the Guide, Control Centre). */
    private static final Set<String> covers = new HashSet<>();
    private static final Runnable pillLater = SpeakerMute::pill;

    static void attach(AccessibilityService s) {
        host = s;
        start(s);
        pill();
    }

    static void detach() {
        main.removeCallbacks(pillLater);
        if (pill != null && host != null) {
            CornerProvider.count(host, -1);
            try {
                host.getSystemService(WindowManager.class).removeViewImmediate(pill);
            } catch (RuntimeException ignored) {
                // already gone with the service
            }
        }
        pill = null;
        host = null;
    }

    /** One of Glass Home's screens that shows mute itself comes to the front (true) or leaves. */
    static void cover(String screen, boolean on) {
        main.removeCallbacks(pillLater);
        if (on) {
            covers.add(screen);
            pill();
        } else {
            covers.remove(screen);
            main.postDelayed(pillLater, COVER_GAP_MS);
        }
    }

    /** The corner pill in or out: in while muted, over anything but the screens that show it themselves. */
    static void pill() {
        AccessibilityService s = host;
        boolean want = muted && covers.isEmpty() && s != null;
        if (want == (pill != null)) return;
        if (want) {
            float u = Ui.unit(s);
            if (picture == null) picture = picture(s);
            // Exactly where Home's gear sits (its status row: 24 units in from the top and the right).
            pill = corner(s, picture, Math.round(24 * u), Math.round(24 * u), "Glass Home mute");
        } else {
            ImageView v = pill;
            pill = null;
            uncorner(s, v, false);
        }
    }

    /** The mute circle is in the corner now (SleepWarning sits beside it). */
    static boolean pillUp() {
        return pill != null;
    }

    /**
     * A picture put up near the top-right corner over any app, `x` in from the right and `y` down
     * from the top: a window of the accessibility service's that takes no focus or touches, fading
     * in. Null when the service is going and there's nowhere to show it.
     */
    static ImageView corner(AccessibilityService s, Bitmap picture, int x, int y, String title) {
        ImageView v = new ImageView(s);
        v.setImageBitmap(picture);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(picture.getWidth(), picture.getHeight(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.RIGHT;
        lp.x = x;
        lp.y = y;
        lp.setTitle(title);
        try {
            s.getSystemService(WindowManager.class).addView(v, lp);
        } catch (RuntimeException e) {
            return null;  // the service is going: nowhere to show it
        }
        CornerProvider.count(s, 1);
        v.setAlpha(0f);
        v.animate().alpha(1f).setDuration(200).setInterpolator(MainActivity.EASE).start();
        return v;
    }

    /** Takes a corner() window away: fading out, or at once (`now`). */
    static void uncorner(AccessibilityService s, ImageView v, boolean now) {
        if (s == null || v == null) return;
        CornerProvider.count(s, -1);
        if (now) {
            v.animate().cancel();
            try {
                s.getSystemService(WindowManager.class).removeViewImmediate(v);
            } catch (RuntimeException ignored) {
                // the service went first, and the window with it
            }
            return;
        }
        v.animate().alpha(0f).setDuration(160).setInterpolator(MainActivity.EASE).withEndAction(() -> {
            try {
                s.getSystemService(WindowManager.class).removeView(v);
            } catch (RuntimeException ignored) {
                // the service went first, and the window with it
            }
        }).start();
    }

    /**
     * The corner pictures' glass, filling w x h as a capsule (a circle when square). Nothing behind
     * another app's window can be sampled, so the glass sits on a dark `film` instead of a blur,
     * which keeps what's drawn on it readable over a bright picture.
     */
    static void glass(Context c, Canvas cv, int w, int h, int film) {
        float u = Ui.unit(c);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(film);
        cv.drawRoundRect(0, 0, w, h, h / 2f, h / 2f, p);
        Glass g = new Glass(h / 2f, Math.max(1f, u * 0.6f), Glass.REGULAR);
        g.setBounds(0, 0, w, h);
        g.draw(cv);
    }

    /** The corner pill: speaker.slash.fill on a glass circle the size of Home's gear. Drawn once, shown as is. */
    static Bitmap picture(Context c) {
        float u = Ui.unit(c);
        int s = Math.round(34 * u);
        Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        glass(c, cv, s, s, 0x66000000);
        int gs = Math.round(s * 0.6f);
        cv.drawBitmap(Glyphs.get("speaker.slash", gs, Color.WHITE), (s - gs) / 2f, (s - gs) / 2f, null);
        return b;
    }

    /** The glyph alone, with a soft shadow like the type it sits beside (the Guide's clock). */
    static Bitmap shadowed(Context c, int size, float blur) {
        int pad = (int) Math.ceil(blur);
        Bitmap g = Glyphs.get("speaker.slash", size, Color.WHITE);
        Bitmap b = Bitmap.createBitmap(size + 2 * pad, size + 2 * pad, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        if (pad > 0) {
            Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
            shade.setColor(0x80000000);
            shade.setMaskFilter(new android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL));
            cv.drawBitmap(g.extractAlpha(), pad, pad, shade);
        }
        cv.drawBitmap(g, pad, pad, null);
        return b;
    }
}
