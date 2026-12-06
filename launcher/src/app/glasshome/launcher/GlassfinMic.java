package app.glasshome.launcher;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

import java.util.List;

/**
 * The remote's mic button while Glassfin is in front: Glassfin's own Search, listening, instead of
 * Home's, as an Apple TV app's search takes Siri's words. Not while Glassfin has something playing
 * or paused: Home's Search opens over it as before, and the film isn't interrupted.
 */
final class GlassfinMic {
    static final String ACTIVITY = "com.github.damontecres.wholphin.MainActivity";
    /** On Search's intent from KeysService, which has already asked: it isn't asked twice. */
    static final String EXTRA_ASKED = "glassfin_asked";
    /** Recent enough to read at once; further back only when one app has been in front all that time. */
    static final long RECENT_MS = 10 * 60_000L, LONG_MS = 6 * 3600_000L;

    /**
     * Glassfin's Search, listening, when Glassfin is in front with nothing playing; true when it
     * opened. [search]: asked by Home's Search as it starts, which Android already counts as in
     * front, so what was in front before it is what counts.
     */
    static boolean handOver(Context c, boolean search) {
        if (!Jellyfin.GLASSFIN.equals(front(c, search)) || playing(c)) return false;
        return Suggestions.start(c, new Intent(Intent.ACTION_SEARCH)
                .setComponent(new ComponentName(Jellyfin.GLASSFIN, ACTIVITY))
                .putExtra("listen", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /**
     * The app that last came to the front, by Android's usage history (Home's Search left out when
     * [notSearch]); null when it can't say.
     */
    static String front(Context c, boolean notSearch) {
        UsageStatsManager um = c.getSystemService(UsageStatsManager.class);
        if (um == null) return null;
        String skip = notSearch ? SearchActivity.class.getName() : null;
        long now = System.currentTimeMillis();
        String f = lastResumed(um, now - RECENT_MS, now, skip);
        return f != null ? f : lastResumed(um, now - LONG_MS, now - RECENT_MS, skip);
    }

    static String lastResumed(UsageStatsManager um, long from, long to, String skip) {
        UsageEvents events = um.queryEvents(from, to);
        if (events == null) return null;
        String front = null;
        UsageEvents.Event e = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && (skip == null || !skip.equals(e.getClassName()))) {
                front = e.getPackageName();
            }
        }
        return front;
    }

    /**
     * Glassfin has something playing or paused (its media session). Also true when sessions can't
     * be read (no notification access), so a film is never interrupted on a guess.
     */
    static boolean playing(Context c) {
        List<MediaController> all;
        try {
            all = c.getSystemService(MediaSessionManager.class)
                    .getActiveSessions(new ComponentName(c, MediaListener.class));
        } catch (SecurityException e) {
            return true;
        }
        for (MediaController m : all) {
            if (!Jellyfin.GLASSFIN.equals(m.getPackageName())) continue;
            PlaybackState s = m.getPlaybackState();
            int st = s == null ? PlaybackState.STATE_NONE : s.getState();
            if (st != PlaybackState.STATE_NONE && st != PlaybackState.STATE_STOPPED && st != PlaybackState.STATE_ERROR) {
                return true;
            }
        }
        return false;
    }
}
