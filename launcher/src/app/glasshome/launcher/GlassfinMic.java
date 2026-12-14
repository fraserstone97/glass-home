package app.glasshome.launcher;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;

import java.util.List;

/**
 * The remote's mic button while Glassfin is in front: Glassfin's own Search, listening, instead of
 * Home's, as an Apple TV app's search takes Siri's words. Not while Glassfin has something playing
 * or paused: Home's Search opens over it as before. Search covers the whole screen, so a film
 * playing under it waits (pauseUnderSearch) and plays on when Back closes Search over it.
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
        // The film first: one quick question settles it, before any usage history is read (after
        // a long film that's up to six hours of it, on the thread the remote's keys wait for).
        if (playing(c) || !Jellyfin.GLASSFIN.equals(front(c, search))) return false;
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

    /** The apps' media sessions now; null when they can't be read (no notification access). */
    static List<MediaController> sessions(Context c) {
        try {
            return c.getSystemService(MediaSessionManager.class)
                    .getActiveSessions(new ComponentName(c, MediaListener.class));
        } catch (SecurityException e) {
            return null;
        }
    }

    static int state(MediaController m) {
        PlaybackState s = m.getPlaybackState();
        return s == null ? PlaybackState.STATE_NONE : s.getState();
    }

    /**
     * Glassfin has something playing or paused (its media session). Also true when sessions can't
     * be read (no notification access), so a film is never interrupted on a guess.
     */
    static boolean playing(Context c) {
        List<MediaController> all = sessions(c);
        if (all == null) return true;
        for (MediaController m : all) {
            if (!Jellyfin.GLASSFIN.equals(m.getPackageName())) continue;
            int st = state(m);
            if (st != PlaybackState.STATE_NONE && st != PlaybackState.STATE_STOPPED && st != PlaybackState.STATE_ERROR) {
                return true;
            }
        }
        return false;
    }

    /**
     * Search opening over another app: a film playing in Glassfin is paused, since Search covers
     * the whole screen and the film would otherwise play on unseen. Returns it, to play on when
     * Search closes back over it (resumeAfterSearch); null when nothing of Glassfin's was playing.
     * Other apps are left to do as they always do under Search.
     */
    static PausedFilm pauseUnderSearch(Context c) {
        List<MediaController> all = sessions(c);
        if (all == null) return null;
        for (MediaController m : all) {
            if (!Jellyfin.GLASSFIN.equals(m.getPackageName())) continue;
            int st = state(m);
            // Loading on its way to playing (just started, or after a skip) counts as playing.
            if (st != PlaybackState.STATE_PLAYING && st != PlaybackState.STATE_BUFFERING) continue;
            PausedFilm f = new PausedFilm(m);
            m.registerCallback(f, new Handler(Looper.getMainLooper()));  // before the pause, so it's seen to land
            m.getTransportControls().pause();
            return f;
        }
        return null;
    }

    /**
     * Search closing back over the film it paused: it plays on, if its session is still there and
     * the film is still paused as Search left it.
     */
    static void resumeAfterSearch(Context c, PausedFilm f) {
        if (f == null) return;
        f.forget();
        if (f.dropped) return;
        List<MediaController> all = sessions(c);
        if (all == null) return;
        for (MediaController m : all) {
            if (!m.getSessionToken().equals(f.film.getSessionToken())) continue;
            if (state(m) == PlaybackState.STATE_PAUSED) m.getTransportControls().play();
            return;
        }
    }

    /**
     * A film Search paused, followed while Search is open. Anything else that happens to it
     * meanwhile (Play or Pause on the remote, the film ending, Glassfin closing it) is the viewer's
     * own doing, and stands: Search doesn't play it again.
     */
    static final class PausedFilm extends MediaController.Callback {
        final MediaController film;
        /** The pause has reached it: its session says paused. */
        boolean landed;
        /** Something else has happened to it since, or it has gone. */
        boolean dropped;

        PausedFilm(MediaController film) {
            this.film = film;
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState s) {
            int st = s == null ? PlaybackState.STATE_NONE : s.getState();
            if (st == PlaybackState.STATE_PAUSED) {
                landed = true;
            } else if (landed || st != PlaybackState.STATE_PLAYING && st != PlaybackState.STATE_BUFFERING) {
                // Until the pause lands, playing is only the state it was in on the way there.
                dropped = true;
            }
        }

        @Override
        public void onSessionDestroyed() {
            dropped = true;
        }

        /** No longer followed. */
        void forget() {
            film.unregisterCallback(this);
        }
    }
}
