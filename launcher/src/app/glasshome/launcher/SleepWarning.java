package app.glasshome.launcher;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.ImageView;

/**
 * The Sleep Timer's last minute: a small glass pill in the top-right corner, over Home or any app,
 * saying the TV is about to turn off and that any button keeps it on. Like the speakers' mute
 * circle (SpeakerMute) it's a window of KeysService's (an accessibility overlay) holding one
 * picture drawn once. While it's up, KeysService gives it the next button pressed, which cancels
 * the timer instead of reaching the app (KeysService.onKeyEvent).
 */
final class SleepWarning {
    private SleepWarning() { }

    static final String LINE1 = "Turning off in 1 minute", LINE2 = "Press any button to keep watching";
    /** Its name among the screens that keep the mute circle out of the corner while they're up. */
    static final String COVER = "sleepwarning";
    /** If the timer's alarm never comes (a force stop), the pill goes anyway after this long. */
    static final long LONGEST_MS = SleepReceiver.WARN_MS + 15_000;

    static final Handler main = new Handler(Looper.getMainLooper());
    private static ImageView pill;
    private static AccessibilityService owner;
    /** The mute circle was kept out of the corner for it, and comes back when it goes. */
    private static boolean covering;
    private static final Runnable expire = () -> hide(false);

    /** Up now: KeysService takes the next button press. */
    static boolean up() {
        return pill != null;
    }

    /** There's somewhere to show it: KeysService is running and the screen is on. */
    static boolean canShow(Context c) {
        PowerManager pm = c.getSystemService(PowerManager.class);
        return KeysService.running != null && pm != null && pm.isInteractive();
    }

    /** Puts the pill up (main thread); nothing happens when it can't be shown. */
    static void show(Context c) {
        AccessibilityService s = KeysService.running;
        if (pill != null || s == null || !canShow(c)) return;
        float u = Ui.unit(s);
        // Where the mute circle sits; beside it, to its left, while that's showing. Otherwise the
        // circle waits for the corner until the pill has gone.
        boolean beside = SpeakerMute.pillUp();
        int x = Math.round((24 + (beside ? 34 + 10 : 0)) * u);
        ImageView v = SpeakerMute.corner(s, picture(s), x, Math.round(24 * u), "Glass Home sleep timer");
        if (v == null) return;
        v.setContentDescription(LINE1 + ". " + LINE2 + ".");
        pill = v;
        owner = s;
        if (!beside) {
            covering = true;
            SpeakerMute.cover(COVER, true);
        }
        main.removeCallbacks(expire);
        main.postDelayed(expire, LONGEST_MS);
    }

    /** Takes the pill down: fading, or at once (`now`) as the TV goes to sleep. Any thread. */
    static void hide(boolean now) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> hide(now));
            return;
        }
        main.removeCallbacks(expire);
        ImageView v = pill;
        AccessibilityService s = owner;
        pill = null;
        owner = null;
        if (v == null) return;
        SpeakerMute.uncorner(s, v, now);
        if (covering) {
            covering = false;
            SpeakerMute.cover(COVER, false);
        }
    }

    /**
     * The pill: the running timer's cyan glyph, then the two lines, on the corner glass. A darker
     * film than the mute circle's, since small type has to stay readable over a bright picture.
     */
    static Bitmap picture(Context c) {
        float u = Ui.unit(c);
        Paint big = text(c, "semibold", 12f * u, Color.WHITE);
        Paint small = text(c, "regular", 10f * u, 0xB3FFFFFF);
        Paint.FontMetrics f1 = big.getFontMetrics(), f2 = small.getFontMetrics();
        float padV = 9 * u, lineGap = 1 * u;
        int glyph = Math.round(16 * u);
        float left = 15 * u, gap = 10 * u, right = 20 * u;
        float textW = Math.max(big.measureText(LINE1), small.measureText(LINE2));
        int h = Math.round(2 * padV + (f1.descent - f1.ascent) + lineGap + (f2.descent - f2.ascent));
        int w = Math.round(left + glyph + gap + textW + right);
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        SpeakerMute.glass(c, cv, w, h, 0xB3000000);
        cv.drawBitmap(Glyphs.get("timer", glyph, ControlCentreActivity.CYAN), left, (h - glyph) / 2f, null);
        float x = left + glyph + gap, y1 = padV - f1.ascent;
        cv.drawText(LINE1, x, y1, big);
        cv.drawText(LINE2, x, y1 + f1.descent + lineGap - f2.ascent, small);
        return b;
    }

    static Paint text(Context c, String weight, float size, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(Ui.font(c, weight));
        p.setTextSize(size);
        p.setColor(color);
        return p;
    }
}
