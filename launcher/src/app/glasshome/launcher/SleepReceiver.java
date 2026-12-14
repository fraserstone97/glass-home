package app.glasshome.launcher;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import java.util.List;
import java.util.Objects;

/**
 * Sleep support for Control Centre: Turn Off and the Sleep Timer put the TV to sleep through
 * DevicePolicyManager.lockNow(), which needs this app to be a (force-lock only) device admin:
 *   adb shell dpm set-active-admin app.glasshome.launcher/.SleepReceiver$Admin
 *
 * The timer is one exact alarm (request code 0, no action: pending() means it), plus a second one
 * a minute before it (WARN) that puts up SleepWarning's "Turning off in 1 minute" over whatever is
 * on screen. "When This Ends" times the alarm to the end of what's playing and decides when it
 * goes off: wait longer, turn off, or let it go (atEnd).
 */
public class SleepReceiver extends BroadcastReceiver {

    /** Device-admin component (force-lock only). */
    public static class Admin extends DeviceAdminReceiver { }

    /** sleep_for for "When This Ends", in place of a number of minutes. */
    static final int END = -1;
    /** The warning comes this long before the TV turns off. */
    static final long WARN_MS = 60_000;
    /** "When This Ends" goes off this long after the end, so the app is done with the last seconds and its credits. */
    static final long END_GRACE_MS = 30_000;
    /** Under this much left, what's playing counts as finished (and "When This Ends" isn't offered). */
    static final long END_MIN_MS = 60_000;
    /** A button pressed this recently means someone's using the TV, so "When This Ends" leaves it on. */
    static final long KEYS_MS = 2 * 60_000;
    /** The warning alarm's action: its own PendingIntent beside the timer's. */
    static final String WARN = "app.glasshome.launcher.action.SLEEP_WARNING";

    static ComponentName admin(Context c) {
        return new ComponentName(c, Admin.class);
    }

    static boolean canSleep(Context c) {
        DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
        return (dpm != null && dpm.isAdminActive(admin(c))) || PowerService.instance != null;
    }

    /** Device admin where available; otherwise Glass Home's accessibility service (screen off / sleep). */
    static boolean sleepNow(Context c) {
        DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
        if (dpm != null && dpm.isAdminActive(admin(c))) {
            dpm.lockNow();
            return true;
        }
        return PowerService.sleep();
    }

    /** The timer itself. */
    static PendingIntent pending(Context c, int flags) {
        return PendingIntent.getBroadcast(c, 0, new Intent(c, SleepReceiver.class), PendingIntent.FLAG_IMMUTABLE | flags);
    }

    /** The warning a minute before it. */
    static PendingIntent warning(Context c, int flags) {
        return PendingIntent.getBroadcast(c, 1, new Intent(c, SleepReceiver.class).setAction(WARN),
                PendingIntent.FLAG_IMMUTABLE | flags);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("controls", Context.MODE_PRIVATE);
    }

    /** Schedules sleep in `minutes` (0 cancels, along with its warning). Survives the launcher being closed. */
    static void setTimer(Context c, int minutes) {
        long at = minutes > 0 ? System.currentTimeMillis() + minutes * 60_000L : 0;
        prefs(c).edit().putLong("sleep_at", at).putInt("sleep_for", minutes)
                .remove("sleep_pkg").remove("sleep_media").remove("sleep_final").apply();
        arm(c, at, true);
    }

    /**
     * "When This Ends": sleep 30 s after `endAt`, when what `pkg` is playing (`media`, its id or
     * title) is due to end. Asked again then, since it may have been paused or moved on (atEnd).
     */
    static void setTimerAt(Context c, long endAt, String pkg, String media) {
        long at = endAt + END_GRACE_MS;
        SharedPreferences.Editor e = prefs(c).edit().putLong("sleep_at", at).putInt("sleep_for", END)
                .putString("sleep_pkg", pkg).remove("sleep_final");
        if (media != null) e.putString("sleep_media", media);
        else e.remove("sleep_media");
        e.apply();
        arm(c, at, false);
    }

    /** Sets (or with 0, clears) the timer's alarm, and its warning a minute before when `warn`. */
    static void arm(Context c, long at, boolean warn) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent pi = pending(c, PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent wi = warning(c, PendingIntent.FLAG_UPDATE_CURRENT);
        am.cancel(pi);
        am.cancel(wi);
        SleepWarning.hide(false);  // a new time, or none: the warning on screen no longer holds
        if (at <= 0) {
            pi.cancel();
            wi.cancel();
            return;
        }
        exact(am, at, pi);
        if (warn && at - WARN_MS > System.currentTimeMillis()) exact(am, at - WARN_MS, wi);
        else wi.cancel();
    }

    /**
     * Exact, so it goes off on the second, as tvOS's counts down: an ordinary alarm may come up to
     * three-quarters of the wait late. USE_EXACT_ALARM allows it; if not, within a minute.
     */
    static void exact(AlarmManager am, long at, PendingIntent pi) {
        if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } else {
            am.setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pi);
        }
    }

    /**
     * Milliseconds left on the sleep timer, or 0 when off. A restart (or a force stop) drops the
     * alarm but not the time it was due, so with no alarm still waiting there's no timer either, and
     * the stale time is cleared.
     */
    static long timerLeftMs(Context c) {
        long at = prefs(c).getLong("sleep_at", 0);
        if (at == 0) return 0;
        long left = at - System.currentTimeMillis();
        if (left > 0 && pending(c, PendingIntent.FLAG_NO_CREATE) != null) return left;
        prefs(c).edit().putLong("sleep_at", 0).apply();
        return 0;
    }

    /** Minutes left on the sleep timer, or 0 when off. */
    static int timerLeft(Context c) {
        return (int) Math.ceil(timerLeftMs(c) / 60_000.0);
    }

    /** How long the running timer was set for (minutes), END for "When This Ends", or 0 when off. */
    static int timerChoice(Context c) {
        return timerLeftMs(c) > 0 ? prefs(c).getInt("sleep_for", 0) : 0;
    }

    @Override
    public void onReceive(Context c, Intent i) {
        SharedPreferences p = prefs(c);
        if (WARN.equals(i.getAction())) {
            // A fixed timer's last minute. Without KeysService (or with the screen off) there's no
            // warning, and the TV turns off on time as before.
            if (timerLeftMs(c) > 0 && !p.getBoolean("sleep_final", false)) SleepWarning.show(c);
            return;
        }
        String pkg = p.getString("sleep_pkg", null);
        if (p.getInt("sleep_for", 0) == END && pkg != null && !p.getBoolean("sleep_final", false)) {
            atEnd(c, pkg, p.getString("sleep_media", null));
            return;
        }
        sleep(c);
    }

    /**
     * "When This Ends" has come round. The same thing still playing or paused with more than a
     * minute to go (paused, or played slower, on the way): wait for its new end. With less to go,
     * its last seconds play out under the warning. Something else playing in its place (the next
     * episode started on its own): it's paused where it begins, then the warning. The app closed
     * its player: the warning too, unless a button was pressed in the last two minutes, which
     * means someone has left it to use the TV, so the timer simply ends.
     */
    static void atEnd(Context c, String pkg, String media) {
        MediaController m = session(c, pkg, media);
        if (m != null) {
            MediaMetadata md = m.getMetadata();
            boolean same = Objects.equals(media, mediaId(md));
            long left = endsInMs(md, m.getPlaybackState());
            if (same && left > END_MIN_MS) {
                setTimerAt(c, System.currentTimeMillis() + left, pkg, media);
                return;
            }
            if (!same) m.getTransportControls().pause();
        } else if (KeysService.pressedWithin(KEYS_MS)) {
            setTimer(c, 0);
            return;
        }
        lastMinute(c);
    }

    /** The warning, and sleep a minute later; at once when there's nothing to show it with. */
    static void lastMinute(Context c) {
        if (!SleepWarning.canShow(c)) {
            sleep(c);
            return;
        }
        long at = System.currentTimeMillis() + WARN_MS;
        prefs(c).edit().putLong("sleep_at", at).putBoolean("sleep_final", true).apply();
        arm(c, at, false);
        SleepWarning.show(c);
    }

    /** The timer is up: the warning goes, what "When This Ends" followed is paused so its app keeps its place, and the TV sleeps. */
    static void sleep(Context c) {
        SharedPreferences p = prefs(c);
        String pkg = p.getInt("sleep_for", 0) == END ? p.getString("sleep_pkg", null) : null;
        SleepWarning.hide(true);
        if (pkg != null) {
            MediaController m = session(c, pkg, null);
            if (m != null) m.getTransportControls().pause();
        }
        p.edit().putLong("sleep_at", 0).putInt("sleep_for", 0)
                .remove("sleep_pkg").remove("sleep_media").remove("sleep_final").apply();
        arm(c, 0, false);
        sleepNow(c);
    }

    // ---------------------------------------------------------------- what's playing

    /** `pkg`'s session that's playing or paused, the one showing `media` first; null when there's none (or sessions can't be read). */
    static MediaController session(Context c, String pkg, String media) {
        List<MediaController> all;
        try {
            all = c.getSystemService(MediaSessionManager.class)
                    .getActiveSessions(new ComponentName(c, MediaListener.class));
        } catch (SecurityException e) {
            return null;
        }
        MediaController any = null;
        for (MediaController m : all) {
            if (!pkg.equals(m.getPackageName())) continue;
            PlaybackState s = m.getPlaybackState();
            if (s == null || !(ControlCentreActivity.playing(s) || s.getState() == PlaybackState.STATE_PAUSED)) continue;
            if (media != null && media.equals(mediaId(m))) return m;
            if (any == null) any = m;
        }
        return any;
    }

    /*
     * Each MediaController getter is a call into the system, and getMetadata() brings the app's
     * pictures with it every time. So the sums below work from one copy of each (metadata and
     * state), read once by whoever asks; the MediaController forms read them once and pass them on.
     */

    /** What a session is playing: its media id, else its title; null when it gives neither. */
    static String mediaId(MediaController m) {
        return mediaId(m.getMetadata());
    }

    static String mediaId(MediaMetadata md) {
        if (md == null) return null;
        String id = md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (id != null && !id.isEmpty()) return id;
        return ControlCentreActivity.first(md, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
    }

    /** The length of what a session is playing (ms), or 0 when it doesn't say. */
    static long durationMs(MediaMetadata md) {
        return md == null ? 0 : Math.max(0, md.getLong(MediaMetadata.METADATA_KEY_DURATION));
    }

    /** Moving on its own: playing, at a speed. Paused, buffering or seeking, the position stands still. */
    static boolean advancing(PlaybackState s) {
        return s.getState() == PlaybackState.STATE_PLAYING && s.getPlaybackSpeed() > 0;
    }

    /** Where a session has got to now (ms): its last report, moved on by the time since while it plays; -1 when it doesn't say. */
    static long positionMs(PlaybackState s) {
        if (s == null || s.getPosition() < 0) return -1;
        long pos = s.getPosition();
        // (An app that never says when it reported the position isn't moved on: it would run off the end.)
        if (advancing(s) && s.getLastPositionUpdateTime() > 0) pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        return pos;
    }

    /** How much of what a session is playing is still to come (ms, in its own time); -1 when its length or position isn't known. */
    static long leftMs(MediaMetadata md, PlaybackState s) {
        long d = durationMs(md), pos = positionMs(s);
        if (d <= 0 || pos < 0) return -1;
        return Math.max(0, d - pos);
    }

    /**
     * How long until it ends by the clock (ms): the time left at the speed it's playing, or as it
     * stands while paused (as if played on now); -1 when that isn't known.
     */
    static long endsInMs(MediaController m) {
        return endsInMs(m.getMetadata(), m.getPlaybackState());
    }

    static long endsInMs(MediaMetadata md, PlaybackState s) {
        long left = leftMs(md, s);
        if (left < 0 || s == null || !advancing(s)) return left;
        return (long) (left / s.getPlaybackSpeed());
    }
}
