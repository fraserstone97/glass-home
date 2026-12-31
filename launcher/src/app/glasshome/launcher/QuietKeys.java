package app.glasshome.launcher;

import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

/**
 * Fire TV's own navigation clicks, kept off. Amazon's Settings app switches them back on by itself
 * (seen after a restart), so they go off again as soon as that happens, and when Home's helper starts.
 * Only on a Fire TV, and only where Home may change settings, given over adb:
 * appops set app.glasshome.launcher WRITE_SETTINGS allow
 */
final class QuietKeys {
    private static ContentObserver watch;

    private QuietKeys() {}

    static void attach(Context c) {
        if (!FireTv.on || watch != null) return;
        Context app = c.getApplicationContext();
        ContentObserver w = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean self) { hush(app); }
        };
        app.getContentResolver().registerContentObserver(
                Settings.System.getUriFor(Settings.System.SOUND_EFFECTS_ENABLED), false, w);
        watch = w;
        hush(app);
    }

    static void detach(Context c) {
        if (watch == null) return;
        c.getApplicationContext().getContentResolver().unregisterContentObserver(watch);
        watch = null;
    }

    private static void hush(Context c) {
        try {
            if (Settings.System.getInt(c.getContentResolver(), Settings.System.SOUND_EFFECTS_ENABLED, 0) == 0) return;
            if (!Settings.System.canWrite(c)) {
                Log.w("GlassHome", "Clicks came on, and Home may not change settings");
                return;
            }
            Settings.System.putInt(c.getContentResolver(), Settings.System.SOUND_EFFECTS_ENABLED, 0);
            Log.i("GlassHome", "Clicks came on: off again");
        } catch (RuntimeException e) {
            Log.w("GlassHome", "Clicks: " + e);
        }
    }
}
