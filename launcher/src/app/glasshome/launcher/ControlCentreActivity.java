package app.glasshome.launcher;

import android.animation.ArgbEvaluator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * Control Centre: a glass panel in the top-right corner of the screen, over Home or any app.
 * Opened by the gear on Home and by the remote's Quick Settings button (KeysService); a second
 * press, Back, opening anything, or the TV putting something of its own over it closes it. It
 * holds what a TV needs at hand, like the quick panels on Google TV, LG and Samsung sets: power,
 * Home and settings beside the time, what's playing with play/pause, then inputs, picture, sound,
 * network, Bluetooth, sleep timer and screen saver.
 */
public class ControlCentreActivity extends Activity {

    static final int COLS = 2;
    /** Layout in design units (1/960 of the screen): tile size, the gap between tiles, panel padding. */
    static final float TILE_W = 134, TILE_H = 62, GAP = 11, PAD = 22;
    /** How far a focused control lifts: tvOS's 1.08, after a quick pop to about 1.12. */
    static final float LIFT = 1.08f;
    /**
     * The only colours in the panel, for state, as on tvOS: a blue Wi-Fi glyph on a network, a cyan
     * timer while it runs (a deeper cyan on the white plate, where the light one would wash out).
     */
    static final int BLUE = 0xFF0A84FF, CYAN = 0xFF64D2FF, CYAN_ON_WHITE = 0xFF0A8FB8, INK = 0xFF1C1C1E;
    /** What the Wi-Fi tile says when there's no Wi-Fi network to name. */
    static final String NOT_CONNECTED = "Not Connected", ETHERNET = "Ethernet", CONNECTED = "Connected";
    /** The Sleep Timer's choices, as tvOS's: 2 hours down to 15 minutes. */
    static final int[] SLEEP_MINUTES = {120, 60, 30, 15};
    static final String[] SLEEP_NAMES = {"2 Hours", "1 Hour", "30 Minutes", "15 Minutes"};
    static final ArgbEvaluator EV = new ArgbEvaluator();

    FrameLayout root;
    /** The sheet is the dock's glass: it redraws as it moves, so the picture in it stays put. */
    boolean liquid;
    /** The sheet's glass (when it's Home's picture behind it), for pinning where it samples. */
    MainActivity.LiquidGlass liquidGlass;
    LinearLayout sheet, header, buttons, body;
    View shade;
    TextClock clock, dateLine;
    TextView heading;
    boolean closing, onSubpage;
    /** Opened by Home's Inputs tile: just the inputs, and Back closes. */
    boolean inputsOnly;
    /** While the panel is being built to appear: its first control is simply shown focused. */
    boolean opening;
    /** The tile the main page focuses when it comes back: the one its sub-page was opened from. */
    String returnTo;

    int dp(float v) {
        return Ui.px(this, v);
    }

    int sheetWidth() {
        return dp(2 * TILE_W + GAP + 2 * PAD);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ClipAudit.watch(this);  // a development check, off unless asked for over adb
        root = new FrameLayout(this);
        // The forecast's shade, from this side: the screen darkens towards the panel's edge, so the
        // two panels read as one kind of thing.
        shade = new View(this);
        shade.setBackground(new android.graphics.drawable.GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT,
                new int[]{0xA6000000, 0x4D000000, 0x00000000}));
        // One fill: its fade needs no off-screen pass, which this GPU would otherwise allocate and
        // fill as the panel opens and closes.
        shade.forceHasOverlappingRendering(false);
        root.addView(shade, new FrameLayout.LayoutParams(getResources().getDisplayMetrics().widthPixels * 3 / 5, -1, Gravity.END));

        sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClipChildren(false);
        sheet.setClipToPadding(false);
        sheet.setPadding(dp(PAD), dp(PAD), dp(PAD), dp(PAD));
        sheet.setBackground(glassSheet());
        if (liquidGlass != null) liquidGlass.owner = sheet;  // (inside Cached, it's told where it is)
        sheet.forceHasOverlappingRendering(false);  // fades as one alpha, without an off-screen pass
        // No elevation: a 16 dp shadow over the live Home behind costs this GPU more than the rim is worth.
        // Inside the TV safe area (Apple: 60 pt top and bottom, 80 pt sides), so overscan never trims
        // it, and only as tall as what's in it, like tvOS's.
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(sheetWidth(), -2, Gravity.END | Gravity.TOP);
        slp.topMargin = dp(30);
        slp.rightMargin = dp(40);
        root.addView(sheet, slp);

        // The time (or the page's name) and the date, with the round buttons beside them on the
        // main page, as along the top of tvOS's Control Centre. The time ticks while the panel is
        // open, in the TV's 12- or 24-hour style, as Home's clock does.
        header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setClipChildren(false);
        header.forceHasOverlappingRendering(false);  // fades as one alpha, without an off-screen pass
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        header.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));
        buttons = new LinearLayout(this);
        buttons.setClipChildren(false);
        header.addView(buttons, new LinearLayout.LayoutParams(-2, -2));
        sheet.addView(header, new LinearLayout.LayoutParams(-1, -2));

        clock = new TextClock(this);
        clock.setFormat24Hour("H:mm");
        clock.setFormat12Hour("h:mm a");
        clock.setAllCaps(true);
        titles.addView(title(clock));
        heading = title(new TextView(this));
        titles.addView(heading);
        dateLine = new TextClock(this);
        dateLine.setFormat24Hour("EEEE d MMMM");
        dateLine.setFormat12Hour("EEEE d MMMM");
        dateLine.setTextColor(0x99FFFFFF);
        dateLine.setTypeface(Ui.font(this, "medium"));
        Ui.textSize(dateLine, 11.5f);
        dateLine.setSingleLine(true);  // beside the buttons: one line, whatever the date
        dateLine.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(dateLine);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setClipChildren(false);
        // Pages fade tile by tile rather than as one image, which would be cut to the page's
        // edges (and slice the corner off a button lifting past them), and costs a pass each frame.
        body.forceHasOverlappingRendering(false);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = dp(16);
        sheet.addView(body, blp);

        setContentView(root);
        inputsOnly = getIntent().getBooleanExtra("inputs", false);
        opening = true;
        if (inputsOnly) showInputsFirst();
        else showMain(0);
        opening = false;
        // On Home, its own clock and gear step aside while the panel is open.
        MainActivity home = MainActivity.live.get();
        if (home != null) home.statusRow(false);

        // Grows out of the gear's corner as the forecast does out of its pill, fading up, a little
        // quicker (300 ms) and from a little larger (0.45) so its first frames, the costly ones,
        // move less; on a curve that does most of the growing early and settles softly. A frame
        // after the window's first draw, so the setup work doesn't eat its opening frames.
        shade.setAlpha(0f);
        sheet.setPivotX(sheetWidth());
        sheet.setPivotY(0);
        sheet.setScaleX(0.45f);
        sheet.setScaleY(0.45f);
        sheet.setAlpha(0f);
        root.post(() -> root.postOnAnimation(() -> {
            // Closed before it began (a second press in its first frames): fading up now would
            // cancel the close, and its finish with it, leaving the panel up for good.
            if (closing) return;
            if (liquid) {
                // The dock's glass samples Home's picture where the panel comes to rest, not where its
                // opening scale puts it, so the panel can grow in as one cached picture (slide).
                int[] at = new int[2];
                root.getLocationOnScreen(at);
                liquidGlass.fixedLoc = new int[]{at[0] + sheet.getLeft(), at[1] + sheet.getTop()};
            }
            shade.animate().alpha(1f).setDuration(300).setInterpolator(new android.view.animation.LinearInterpolator()).start();
            slide(sheet.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(OPEN)).start();
        }));
    }

    /** The time and the pages' names: the same large type. */
    <T extends TextView> T title(T t) {
        t.setTextColor(Color.WHITE);
        t.setTypeface(Ui.font(this, "display"));
        Ui.textSize(t, 24);
        t.setLetterSpacing(-0.01f);
        return t;
    }

    @Override
    protected void onResume() {
        super.onResume();
        SpeakerMute.cover("controlcentre", true);  // the corner pill would sit on the sheet's corner
    }

    @Override
    protected void onPause() {
        super.onPause();
        SpeakerMute.cover("controlcentre", false);
        if (!isFinishing()) finish();  // anything opened from here replaces the panel
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has || closing || isFinishing()) return;
        // Something of the TV's own came up over the panel: its Input button's bar is a window, not
        // a page, so the panel isn't paused and would stay up behind it. It goes, as it does for
        // anything opened from it. (The volume bar takes no focus, so volume leaves it open.)
        root.postDelayed(() -> {
            if (!hasWindowFocus() && !closing && !isFinishing()) close();
        }, 100);
    }

    @Override
    protected void onDestroy() {
        forgetMedia();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        close();  // Quick Settings pressed again
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        int dx = k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : k == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
        int dy = k == KeyEvent.KEYCODE_DPAD_UP ? -1 : k == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
        View f = getCurrentFocus();
        if ((dx != 0 || dy != 0) && e.getAction() == KeyEvent.ACTION_DOWN && f != null
                && f.focusSearch(dx < 0 ? View.FOCUS_LEFT : dx > 0 ? View.FOCUS_RIGHT : dy < 0 ? View.FOCUS_UP : View.FOCUS_DOWN) == null) {
            // Nowhere to go that way: the control leans towards the press and springs back, and
            // there's no tick, as tvOS plays none for a move that can't happen.
            if (e.getRepeatCount() == 0) Glass.bump(f, dx, dy);
            return super.dispatchKeyEvent(e);
        }
        MainActivity.navSound(this, e);  // the same ticks as everywhere else
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean onKeyDown(int k, KeyEvent e) {
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) {
            if (onSubpage && !inputsOnly) showMain(-1);
            else close();
            return true;
        }
        return super.onKeyDown(k, e);
    }

    @Override
    public void finish() {
        // Closing already brought Home's clock back as the panel went; doing it again restarted its fade.
        MainActivity home = MainActivity.live.get();
        if (home != null && !closing) home.statusRow(true);
        super.finish();
        overridePendingTransition(0, 0);
    }

    /** Opening: quick to start, a long soft settle. */
    static final android.view.animation.PathInterpolator OPEN = new android.view.animation.PathInterpolator(0.25f, 0.8f, 0.25f, 1f);

    /** Back into its corner as it fades, as the forecast goes back into its pill (210 ms). */
    void close() {
        if (closing) return;
        closing = true;
        MainActivity home = MainActivity.live.get();
        if (home != null) home.statusRow(true);
        shade.animate().alpha(0f).setDuration(100).setInterpolator(new android.view.animation.LinearInterpolator()).start();
        slide(sheet.animate().alpha(0f).scaleX(0.45f).scaleY(0.45f).setDuration(210).setInterpolator(MainActivity.EASE_OUT_QUAD))
                .withEndAction(this::finish).start();
    }

    // ---------------------------------------------------------------- pages

    /**
     * The panel grows in and fades out as one cached layer: redrawn at a new scale every frame, its
     * glass, buttons and words took this GPU 21-25 ms a frame. The dock's glass is pinned to where
     * the panel rests, so the layer holds the same picture it settles on.
     */
    android.view.ViewPropertyAnimator slide(android.view.ViewPropertyAnimator a) {
        return a.withLayer();
    }

    /**
     * Swaps the panel's page in the same place, as tvOS's Control Centre opens a control's choices:
     * the pressed control swells as the page fades, and the new page grows out of where it was
     * (dir 1 = deeper, -1 = back, from the middle; 0 = first page, at once). A null title is the
     * main page, headed by the time and date.
     */
    void page(int dir, String title, View from, Runnable build) {
        Runnable in = () -> {
            // Where the new page grows from, found before the old page goes.
            float px = body.getWidth() / 2f, py = body.getHeight() / 2f;
            if (from != null && from.isAttachedToWindow()) {
                Rect r = new Rect();
                from.getDrawingRect(r);
                body.offsetDescendantRectToMyCoords(from, r);
                px = r.exactCenterX();
                py = r.exactCenterY();
            }
            clock.setVisibility(title == null ? View.VISIBLE : View.GONE);
            dateLine.setVisibility(title == null ? View.VISIBLE : View.GONE);
            heading.setVisibility(title == null ? View.GONE : View.VISIBLE);
            heading.setText(title);
            body.removeAllViews();
            build.run();
            if (dir != 0) {
                float s = dir > 0 ? 0.96f : 1.04f;
                body.setPivotX(px);
                body.setPivotY(py);
                body.setScaleX(s);
                body.setScaleY(s);
                body.setAlpha(0f);
                header.setAlpha(0f);
                body.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(240).setInterpolator(MainActivity.EASE).start();
                header.animate().alpha(1f).setDuration(240).setInterpolator(MainActivity.EASE).start();
            }
        };
        if (dir == 0 || body.getChildCount() == 0) {
            in.run();
            return;
        }
        header.animate().alpha(0f).setDuration(120).setInterpolator(MainActivity.EASE).start();
        if (from != null) from.animate().scaleX(1.12f).scaleY(1.12f).setDuration(120).setInterpolator(MainActivity.EASE).start();
        body.animate().alpha(0f).setDuration(120).setInterpolator(MainActivity.EASE).withEndAction(in).start();
    }

    void showMain(int dir) {
        onSubpage = false;
        page(dir, null, null, () -> {
            buttons.removeAllViews();
            button("power", "Turn Off", v -> {
                if (SleepReceiver.sleepNow(this)) finish();
                else Perms.requestAdmin(this);
            });
            button("house", "Home", v -> open(FireTv.home(this)));
            button("gear", "Settings", v -> open(FireTv.settings(Settings.ACTION_SETTINGS)));
            nowPlayingRow();
            Tiles g = new Tiles(dp(TILE_W), dp(TILE_H), dp(GAP));
            if (Inputs.any(this)) g.add("hdmi", "Inputs", null, this::showInputs);
            g.add("picture", "Picture", null,
                    v -> open(tvSettings(Settings.ACTION_DISPLAY_SETTINGS, FireTv.on ? Settings.ACTION_DISPLAY_SETTINGS : Settings.ACTION_SETTINGS)));
            g.add("audio", "Sound", () -> SpeakerMute.muted() ? "Muted" : audioOutput(),
                    v -> open(tvSettings("com.android.tv.action.VIEW_SOUND_SETTINGS", "android.settings.SOUND_SETTINGS")));
            g.add("wifi", "Wi-Fi", this::wifiName, v -> open(FireTv.settings(Settings.ACTION_WIFI_SETTINGS)));
            g.add("bluetooth", "Bluetooth", null,
                    v -> open(tvSettings("com.android.tv.settings.ACCESSORIES_CONNECTED_DEVICES", Settings.ACTION_BLUETOOTH_SETTINGS)));
            g.add("timer", "Sleep Timer", this::timerState, this::showSleep);
            g.add("sparkles", "Screen Saver", null, v -> open(screenSaver(this)));
            g.add("shelf", "Home Screen", null, v -> openSettings());
            firstTile = g.first;
            View back = g.titled(returnTo);
            returnTo = null;
            if (back != null) back.requestFocus();
            else if (g.first != null) g.first.requestFocus();
        });
    }

    // ---------------------------------------------------------------- now playing

    /** How long something paused still shows as Now Playing: a show paused for a cup of tea, not last night's. */
    static final long PAUSED_SHOWN_MS = 30 * 60_000;

    /** The app playing (or just paused) whose row is on the main page, and its play/pause button. */
    android.media.session.MediaController media;
    ImageView playPause;
    /** The row's parts, kept to update in place: the next episode, the time left, the app closing. */
    LinearLayout npRow;
    TextView npTitle, npStatus;
    ImageView npArt;
    Progress npLine;
    /** The app's name, the row's second line when there's nothing better. */
    String npApp;
    /**
     * What the app last said it's playing, kept from onMetadataChanged: asking the session again
     * is a call into the system that brings its pictures along every time.
     */
    android.media.MediaMetadata npMeta;
    /** What the art was last made for (artKey), so metadata sent again for the same thing doesn't make it again. */
    String npArtFor;
    /** For fitting the status line: its type, and the width it has. */
    android.text.TextPaint npPaint;
    int npTextW;
    /** Brings the status line and progress up to date and waits for the next minute (keepUpdated). */
    Runnable npTick;
    /** The main page's first tile, where focus goes if the row it was on goes. */
    View firstTile;
    final android.media.session.MediaController.Callback mediaChanged = new android.media.session.MediaController.Callback() {
        @Override public void onPlaybackStateChanged(android.media.session.PlaybackState s) {
            showPlayState();
            showProgress();  // paused, played on or moved: the time left is worked out afresh
        }

        @Override public void onMetadataChanged(android.media.MediaMetadata md) {
            // The next episode, in the same app: the row follows it where it is.
            if (media == null || npTitle == null) return;
            npMeta = md;
            String title = mediaWords(md, npApp)[0];
            if (!title.contentEquals(npTitle.getText())) npTitle.setText(title);
            String art = artKey(md);
            if (npArt != null && !art.equals(npArtFor)) {
                npArtFor = art;
                npArt.setImageDrawable(mediaArt(md, media.getPackageName()));
            }
            showProgress();
        }

        @Override public void onSessionDestroyed() {
            nowPlayingGone();
        }
    };

    /**
     * Now Playing, as at the top of tvOS's Control Centre: what an app is playing or has just
     * paused (Spotify behind Home, a film under the panel), its picture, name and app, with a
     * play/pause button beside it. The row opens the app; the button plays or pauses it where it is.
     * When the app says how long it is, the second line is the time left and when it ends, over a
     * thin progress line, both moved on once a minute at most.
     * Media sessions come through MediaListener (install.sh allows it); without that there's no row.
     */
    void nowPlayingRow() {
        forgetMedia();
        android.media.session.MediaController m = playingNow();
        if (m == null) return;
        media = m;
        LinearLayout row = new LinearLayout(this);
        row.setClipChildren(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.bottomMargin = dp(GAP);
        body.addView(row, lp);
        npApp = appLabel(m.getPackageName());
        android.media.MediaMetadata md = m.getMetadata();
        npMeta = md;
        String[] words = mediaWords(md, npApp);
        int h = dp(TILE_H), w = dp(2 * TILE_W + GAP) - h - dp(GAP);
        // The words' width: the tile less its padding and the art beside them (tile()).
        npTextW = w - dp(14) - dp(12) - dp(34) - dp(10);
        npPaint = new android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        npPaint.setTypeface(Ui.font(this, "regular"));
        npPaint.setTextSize(10.5f * Ui.unit(this));
        npArtFor = artKey(md);
        View t = tile(row, w, h, null, mediaArt(md, m.getPackageName()), words[0], this::nowPlayingStatus, v -> openPlaying());
        t.setTag("Now Playing");
        npRow = row;
        npTitle = madeTitle;
        npStatus = madeStatus;
        npArt = madeArt;
        // The progress line, under the words, turning dark with them on the white plate.
        npLine = new Progress(this);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, dp(2));
        pl.topMargin = dp(5);
        madeWords.addView(npLine, pl);
        Glass plate = (Glass) t.getBackground();
        Glass.Tint words2 = plate.tint;
        Progress line = npLine;
        plate.tint = f -> {
            words2.at(f);
            line.tint(f);
        };
        line.tint(plate.getFocus());
        npTick = keepUpdated(row, this::showProgressNow);
        space(row, dp(GAP));
        playPause = (ImageView) circle(row, h, "pause", v -> {
            if (media == null) return;  // the app closed its player: the row is fading away
            android.media.session.PlaybackState s = media.getPlaybackState();
            if (s != null && playing(s)) media.getTransportControls().pause();
            else media.getTransportControls().play();
        });
        showPlayState();
        m.registerCallback(mediaChanged, new android.os.Handler(getMainLooper()));
    }

    void forgetMedia() {
        if (media != null) media.unregisterCallback(mediaChanged);
        if (npRow != null && npTick != null) npRow.removeCallbacks(npTick);
        media = null;
        playPause = null;
        npRow = null;
        npTitle = null;
        npStatus = null;
        npArt = null;
        npLine = null;
        npTick = null;
        npArtFor = null;
        npMeta = null;
    }

    /**
     * The app closed its player: the row fades away, and if focus was on it, it moves to the first
     * tile first, so it's never left on something that's going.
     */
    void nowPlayingGone() {
        LinearLayout row = npRow;
        View f = getCurrentFocus();
        boolean focused = false;
        for (View v = f; v != null && !focused; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
            focused = v == row;
        }
        forgetMedia();
        if (row == null || !row.isAttachedToWindow()) return;
        if (focused && firstTile != null) firstTile.requestFocus();
        row.setDescendantFocusability(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS);  // not to be landed on as it goes
        row.forceHasOverlappingRendering(false);  // fades part by part, without an off-screen pass
        row.animate().alpha(0f).setDuration(200).setInterpolator(MainActivity.EASE)
                .withEndAction(() -> row.setVisibility(View.GONE)).start();
    }

    /** The status line and progress, worked out again now, and the next update timed from there. */
    void showProgress() {
        if (npRow == null || npTick == null || !npRow.isAttachedToWindow()) return;
        npRow.removeCallbacks(npTick);
        npTick.run();
    }

    /** Sets the status line and progress; returns how long until either would next change (ms). */
    long showProgressNow() {
        if (media == null || npStatus == null) return 0;
        android.media.MediaMetadata md = npMeta;
        android.media.session.PlaybackState s = media.getPlaybackState();
        String text = nowPlayingStatus(md, s);
        if (!text.contentEquals(npStatus.getText())) npStatus.setText(text);
        long d = SleepReceiver.durationMs(md), pos = SleepReceiver.positionMs(s);
        boolean known = d > 0 && pos >= 0;
        if (npLine != null) {
            npLine.setVisibility(known ? View.VISIBLE : View.GONE);
            if (known) npLine.set(Math.min(1f, pos / (float) d));
        }
        if (!known) return 0;
        return untilNextMinute(SleepReceiver.leftMs(md, s), SleepReceiver.endsInMs(md, s),
                s != null && SleepReceiver.advancing(s));
    }

    /**
     * The row's second line: "38 min left · Ends 22:41" (the TV's 12- or 24-hour time) when the app
     * says how long it is, without "left" if that won't fit; the show, artist or app otherwise.
     */
    String nowPlayingStatus() {
        android.media.session.MediaController m = media;
        return m == null ? "" : nowPlayingStatus(npMeta, m.getPlaybackState());
    }

    String nowPlayingStatus(android.media.MediaMetadata md, android.media.session.PlaybackState s) {
        long left = SleepReceiver.leftMs(md, s), endsIn = SleepReceiver.endsInMs(md, s);
        if (left <= 0 || endsIn < 0) return mediaWords(md, npApp)[1];
        String time = howLong(left), ends = " · Ends " + clockTime(System.currentTimeMillis() + endsIn);
        String full = time + " left" + ends;
        return npPaint == null || npPaint.measureText(full) <= npTextW ? full : time + ends;
    }

    /** "38 min", "1 hr", "1 hr 12 min": whole minutes, rounded up, so it never says 0 while something's left. */
    static String howLong(long ms) {
        long min = Math.max(1, (ms + 59_999) / 60_000);
        if (min < 60) return min + " min";
        return min / 60 + " hr" + (min % 60 > 0 ? " " + min % 60 + " min" : "");
    }

    /** A time of day as the panel's clock shows it: 22:41, or 10:41 PM, to the nearest minute. */
    String clockTime(long at) {
        boolean h24 = android.text.format.DateFormat.is24HourFormat(this);
        return android.text.format.DateFormat.format(h24 ? "H:mm" : "h:mm a", at + 30_000).toString()
                .toUpperCase(Locale.getDefault());
    }

    /**
     * How long until a line showing whole minutes left and an end time changes (ms): while playing,
     * when the minutes left next tick down; while paused, when the end time moves on the clock.
     */
    static long untilNextMinute(long left, long endsIn, boolean advancing) {
        if (advancing) {
            long r = left % 60_000;
            return (r == 0 ? 60_000 : r) + 20;
        }
        return 60_000 - (System.currentTimeMillis() + endsIn + 30_000) % 60_000 + 20;
    }

    /**
     * Keeps something on a tile up to date while it's on screen, with nothing ticking in between:
     * `update` sets it and says how long until it next changes (ms), or 0 to stop. Returns the
     * update, to run again early when something changes (remove it from the view first).
     */
    Runnable keepUpdated(View v, java.util.function.LongSupplier update) {
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                long next = update.getAsLong();
                if (next > 0) v.postDelayed(this, next);
            }
        };
        v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View x) {
                x.removeCallbacks(tick);
                tick.run();
            }

            @Override
            public void onViewDetachedFromWindow(View x) {
                x.removeCallbacks(tick);
            }
        });
        if (v.isAttachedToWindow()) tick.run();
        return tick;
    }

    /**
     * Now Playing's progress: a hairline track with the part played filled in, white on the glass
     * and dark on the white plate. One small view with no layer of its own, redrawn only when the
     * filled part grows by a pixel or focus changes its colour.
     */
    static final class Progress extends View {
        final android.graphics.Paint track = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        float done;

        Progress(Context c) {
            super(c);
            forceHasOverlappingRendering(false);
        }

        void set(float f) {
            int w = getWidth();
            if (w > 0 && Math.round(f * w) == Math.round(done * w)) return;
            done = f;
            invalidate();
        }

        void tint(float focus) {
            track.setColor((int) EV.evaluate(focus, 0x40FFFFFF, 0x331C1C1E));
            fill.setColor((int) EV.evaluate(focus, Color.WHITE, INK));
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            c.drawRoundRect(0, 0, w, h, r, r, track);
            if (done > 0) c.drawRoundRect(0, 0, Math.max(h, w * done), h, r, r, fill);
        }
    }

    /** The button shows what it will do: pause while playing, play while paused. */
    void showPlayState() {
        if (playPause == null || media == null) return;
        android.media.session.PlaybackState s = media.getPlaybackState();
        boolean on = s != null && playing(s);
        playPause.setImageBitmap(Glyphs.get(on ? "pause" : "play", dp(20), Color.WHITE));
        playPause.setContentDescription(on ? "Pause" : "Play");
    }

    static boolean playing(android.media.session.PlaybackState s) {
        int st = s.getState();
        return st == android.media.session.PlaybackState.STATE_PLAYING
                || st == android.media.session.PlaybackState.STATE_BUFFERING
                || st == android.media.session.PlaybackState.STATE_FAST_FORWARDING
                || st == android.media.session.PlaybackState.STATE_REWINDING;
    }

    /** The app playing now, else the one paused most recently within PAUSED_SHOWN_MS; null if none. */
    android.media.session.MediaController playingNow() {
        java.util.List<android.media.session.MediaController> all;
        try {
            all = getSystemService(android.media.session.MediaSessionManager.class)
                    .getActiveSessions(new android.content.ComponentName(this, MediaListener.class));
        } catch (SecurityException e) {
            return null;  // not allowed on this TV
        }
        long now = android.os.SystemClock.elapsedRealtime();
        android.media.session.MediaController paused = null;
        for (android.media.session.MediaController m : all) {
            android.media.session.PlaybackState s = m.getPlaybackState();
            if (s == null || getPackageName().equals(m.getPackageName())) continue;
            if (Suggestions.launchIntent(this, m.getPackageName()) == null) continue;  // the TV's own (Bluetooth audio)
            if (playing(s)) return m;
            if (paused == null && s.getState() == android.media.session.PlaybackState.STATE_PAUSED
                    && now - s.getLastPositionUpdateTime() < PAUSED_SHOWN_MS) paused = m;
        }
        return paused;
    }

    /** A subtitle that's only a year (a film's, from some apps): no better than the app's name. */
    static final java.util.regex.Pattern YEAR = java.util.regex.Pattern.compile("(19|20)\\d\\d");
    /** An episode as apps write it ("S1E2 - Name", "S01 E02: Name", "S1 E2-E3"). */
    static final java.util.regex.Pattern EPISODE = java.util.regex.Pattern.compile(
            "[Ss](\\d{1,4})\\s*[Ee](\\d{1,4})(?:-[Ee]?(\\d{1,4}))?(?:\\s*[-\u2013\u2014:\u00b7|]\\s*(.*))?");

    /**
     * The title, and below it the artist or the show, else the app; the app's name alone when there's
     * no title. A subtitle that's just a year counts as none, and an episode reads as Apple writes it.
     */
    static String[] mediaWords(android.media.MediaMetadata md, String app) {
        String title = null, sub = null;
        if (md != null) {
            title = first(md, android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE, android.media.MediaMetadata.METADATA_KEY_TITLE);
            for (String k : new String[]{android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                    android.media.MediaMetadata.METADATA_KEY_ARTIST, android.media.MediaMetadata.METADATA_KEY_ALBUM_ARTIST}) {
                String v = first(md, k);
                if (v != null && !YEAR.matcher(v).matches()) {
                    sub = episodeWords(v);
                    break;
                }
            }
        }
        if (title == null) return new String[]{app, "Now Playing"};
        return new String[]{title, sub != null && !sub.equals(title) ? sub : app};
    }

    /** "S1E2 - Name" as "S1, E2: Name" (and "S1, E2–3" for a double episode); anything else as it is. */
    static String episodeWords(String s) {
        java.util.regex.Matcher m = EPISODE.matcher(s);
        if (!m.matches()) return s;
        String w = "S" + Integer.parseInt(m.group(1)) + ", E" + Integer.parseInt(m.group(2))
                + (m.group(3) != null ? "\u2013" + Integer.parseInt(m.group(3)) : "");
        String name = m.group(4) == null ? "" : m.group(4).trim();
        return name.isEmpty() ? w : w + ": " + name;
    }

    static String first(android.media.MediaMetadata md, String... keys) {
        for (String k : keys) {
            CharSequence v = md.getText(k);
            if (v != null && v.toString().trim().length() > 0) return v.toString().trim();
        }
        return null;
    }

    /** The playing thing's own picture (album art, a show's still), else the app's icon. */
    Drawable mediaArt(android.media.MediaMetadata md, String pkg) {
        android.graphics.Bitmap b = artBitmap(md);
        if (b != null) return squareArt(b);
        try {
            return getPackageManager().getApplicationIcon(pkg);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /**
     * Which art the row shows: what's playing and the size of its picture. Every update comes from
     * the app as a new copy of the picture, so the copy itself can't say whether it's changed.
     */
    static String artKey(android.media.MediaMetadata md) {
        android.graphics.Bitmap b = artBitmap(md);
        return SleepReceiver.mediaId(md) + "|" + (b == null ? "-" : b.getWidth() + "x" + b.getHeight());
    }

    /** The picture an app gives with what it's playing, or null. */
    static android.graphics.Bitmap artBitmap(android.media.MediaMetadata md) {
        if (md == null) return null;
        for (String k : new String[]{android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON,
                android.media.MediaMetadata.METADATA_KEY_ART, android.media.MediaMetadata.METADATA_KEY_ALBUM_ART}) {
            android.graphics.Bitmap b = md.getBitmap(k);
            if (b != null && b.getWidth() > 0 && b.getHeight() > 0) return b;
        }
        return null;
    }

    /**
     * Its middle square at the 34 dp it's drawn at: cut and scaled in one step, with no full-size
     * copy in between, rather than scaled from a 640 px original every frame.
     */
    Drawable squareArt(android.graphics.Bitmap b) {
        int s = dp(34);
        int side = Math.min(b.getWidth(), b.getHeight());
        android.graphics.Matrix scale = new android.graphics.Matrix();
        scale.setScale(s / (float) side, s / (float) side);
        return new android.graphics.drawable.BitmapDrawable(getResources(), android.graphics.Bitmap.createBitmap(b,
                (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side, scale, true));
    }

    String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    /** Back to the app that's playing, as it was left. */
    void openPlaying() {
        if (media == null) return;
        Intent i = Suggestions.launchIntent(this, media.getPackageName());
        if (i != null) open(i);
    }

    /** A control's own page in the same panel (it keeps its size, as tvOS's does). Back returns. */
    void subpage(String title, View from, Runnable build) {
        onSubpage = true;
        returnTo = title;
        sheet.setMinimumHeight(sheet.getHeight());
        page(1, title, from, build);
    }

    void showInputsFirst() {
        onSubpage = true;
        page(0, "Inputs", null, this::inputTiles);
    }

    /** The TV's inputs (HDMI, AV, a USB drive) as tiles in the same panel. */
    void showInputs(View from) {
        subpage("Inputs", from, this::inputTiles);
    }

    void inputTiles() {
        buttons.removeAllViews();
        Tiles g = new Tiles(dp(TILE_W), dp(TILE_H), dp(GAP));
        for (Inputs.Input in : Inputs.list(this)) {
            g.add(Inputs.glyph(in), in.label, null, v -> {
                if (Inputs.open(this, in)) finish();
                else Toast.makeText(this, in.label + " isn’t available.", Toast.LENGTH_SHORT).show();
            });
        }
        if (g.first != null) g.first.requestFocus();
    }

    /** The Sleep Timer's choices, as tvOS lists them in its Control Centre; Turn Off while one runs. */
    void showSleep(View from) {
        if (!SleepReceiver.canSleep(this)) {
            Perms.requestAdmin(this);
            return;
        }
        subpage("Sleep Timer", from, this::sleepTiles);
    }

    void sleepTiles() {
        buttons.removeAllViews();
        Tiles g = new Tiles(dp(TILE_W), dp(TILE_H), dp(GAP));
        int running = SleepReceiver.timerChoice(this);
        if (SleepReceiver.timerLeftMs(this) > 0) g.add(null, "Turn Off", null, v -> setSleep(0));
        View focus = null;
        // When what's playing ends, as tvOS offers: only when the app says how long it is and
        // there's more than a minute to go. Its "in 38 min" moves on with the minutes.
        android.media.session.MediaController playing = playingNow();
        if (playing != null && SleepReceiver.endsInMs(playing) > SleepReceiver.END_MIN_MS) {
            View t = g.add(null, "When This Ends", () -> endsIn(playing), v -> setSleepAtEnd(playing));
            TextView status = madeStatus;
            keepUpdated(t, () -> {
                android.media.session.PlaybackState s = playing.getPlaybackState();
                long e = SleepReceiver.endsInMs(playing.getMetadata(), s);
                if (e < 0) return 0;  // the app has closed: it stays as it was
                String text = endsIn(e);
                if (!text.contentEquals(status.getText())) status.setText(text);
                return untilNextMinute(e, e, s != null && SleepReceiver.advancing(s));
            });
            if (running == SleepReceiver.END) focus = t;
        }
        for (int i = 0; i < SLEEP_MINUTES.length; i++) {
            int m = SLEEP_MINUTES[i];
            View t = g.add(null, SLEEP_NAMES[i], null, v -> setSleep(m));
            if (m == running) focus = t;
        }
        (focus != null ? focus : g.first).requestFocus();
    }

    /** "in 38 min": how long by the clock until what's playing ends. */
    static String endsIn(android.media.session.MediaController m) {
        return endsIn(SleepReceiver.endsInMs(m));
    }

    static String endsIn(long ms) {
        return "in " + howLong(Math.max(0, ms));
    }

    void setSleep(int minutes) {
        SleepReceiver.setTimer(this, minutes);
        showMain(-1);
    }

    /** The TV turns off when what's playing now ends (SleepReceiver.atEnd follows it from there). */
    void setSleepAtEnd(android.media.session.MediaController m) {
        long e = SleepReceiver.endsInMs(m);
        if (e >= 0) SleepReceiver.setTimerAt(this, System.currentTimeMillis() + e, m.getPackageName(), SleepReceiver.mediaId(m));
        showMain(-1);
    }

    /** A round glass button beside the time. */
    void button(String glyph, String name, View.OnClickListener click) {
        if (buttons.getChildCount() > 0) space(buttons, dp(10));
        circle(buttons, dp(40), glyph, click).setContentDescription(name);
    }

    /** Lays tiles out two to a row in the panel body. */
    final class Tiles {
        final int w, h, gap;
        LinearLayout row;
        View first;
        int n;

        Tiles(int w, int h, int gap) {
            this.w = w;
            this.h = h;
            this.gap = gap;
        }

        View add(String glyph, String title, Status status, View.OnClickListener click) {
            if (n % COLS == 0) {
                row = new LinearLayout(ControlCentreActivity.this);
                row.setClipChildren(false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.bottomMargin = gap;
                body.addView(row, lp);
            } else {
                space(row, gap);
            }
            View t = tile(row, w, h, glyph, title, status, click);
            t.setTag(title);
            if (first == null) first = t;
            n++;
            return t;
        }

        /** The tile with this title, or null. */
        View titled(String title) {
            return title == null ? null : body.findViewWithTag(title);
        }
    }

    void space(LinearLayout r, int w) {
        r.addView(new View(this), new LinearLayout.LayoutParams(w, 1));
    }

    void open(Intent i) {
        Suggestions.start(this, i);
        finish();
    }

    /**
     * Glass Home's settings, opened by Home itself as this panel goes: Settings belongs with Home,
     * and opened straight from here (another task) this TV hid it for half a second and then cut
     * to it, where from Home it fades up as a page.
     */
    void openSettings() {
        MainActivity.settingsNext = true;
        open(new Intent(this, MainActivity.class));
    }

    /**
     * The screen saver straight away. Glass Aerials' own player when it's the chosen screen saver
     * (or none is chosen): it turns the TV off after Sleep After, as the dream would, and Android's
     * "start screen saver" (Somnambulator) does nothing on this TCL. For another chosen screen
     * saver, that, which plays it on TVs where it works.
     */
    static Intent screenSaver(Context c) {
        Intent aerials = new Intent().setClassName("app.glasshome.aerials", "app.glasshome.aerials.AerialActivity");
        Intent dream = new Intent(Intent.ACTION_MAIN).setClassName("com.android.systemui", "com.android.systemui.Somnambulator");
        String chosen = Settings.Secure.getString(c.getContentResolver(), "screensaver_components");
        boolean ours = chosen == null || chosen.isEmpty() || chosen.startsWith("app.glasshome.aerials/")
                || "0".equals(Settings.Secure.getString(c.getContentResolver(), "screensaver_enabled"))
                || FireTv.on;  // where Amazon's may be the only one it lets be chosen
        PackageManager pm = c.getPackageManager();
        if ((ours || dream.resolveActivity(pm) == null) && aerials.resolveActivity(pm) != null) return aerials;
        return dream;
    }

    /** The TV's own screen for an action, or a general one when this TV has no such screen. */
    Intent tvSettings(String action, String fallback) {
        if (FireTv.on) return FireTv.settings(fallback);
        Intent i = new Intent(action);
        return i.resolveActivity(getPackageManager()) != null ? i : new Intent(fallback);
    }

    // ---------------------------------------------------------------- glass

    /**
     * The panel's glass. Over Home it is the dock's own Liquid Glass, drawn from the same blurred
     * picture, so the two read as one material. Over an app, where there's no picture to borrow,
     * a grey frost of about the same weight. Its corners are concentric with the round buttons
     * inset in them, as tvOS 26 nests its shapes.
     */
    Drawable glassSheet() {
        float r = dp(42);
        MainActivity home = MainActivity.live.get();
        if (home != null && home.glassBg != null && home.getWindow().getDecorView().getVisibility() == View.VISIBLE) {
            // The forecast's glass: tvOS's regular dark material, half black over Home's picture
            // with its colour kept, one tint whatever is behind, so it's never a milky sheet.
            MainActivity.LiquidGlass g = new MainActivity.LiquidGlass(r, 0x80000000, home.glassSource,
                    home.screenW, home.screenH, home.unit);
            g.lens = home.dp(7);
            liquid = true;
            liquidGlass = g;
            return Cached.of(g);
        }
        // Over an app there's no picture to borrow: the same dark material, solid enough to read on.
        GradientDrawable body = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xD91C1C1E, 0xE6141416});
        body.setCornerRadius(r);
        body.setStroke(Math.max(1, dp(0.6f)), 0x3DFFFFFF);
        GradientDrawable sheen = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x24FFFFFF, 0x00FFFFFF});
        sheen.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        LayerDrawable l = new LayerDrawable(new Drawable[]{body, sheen});
        l.setLayerInsetBottom(1, dp(160));
        return l;
    }

    /**
     * A drawable kept as a GPU layer of its own: put on screen as one ready picture each frame, and
     * drawn again only when the view it's on redraws itself. The sheet's glass is a stack of
     * full-size shader fills, which otherwise ran in every frame of a tile's focus animation and
     * took those frames just past their slot. Before Android 10 (no RenderNode) it's drawn as it is.
     */
    static final class Cached extends Drawable implements Drawable.Callback {
        final Drawable inner;
        android.graphics.RenderNode node;

        static Drawable of(Drawable d) {
            return android.os.Build.VERSION.SDK_INT >= 29 ? new Cached(d) : d;
        }

        Cached(Drawable inner) {
            this.inner = inner;
            inner.setCallback(this);
        }

        @Override protected void onBoundsChange(Rect b) {
            inner.setBounds(b);
        }

        @Override public void draw(android.graphics.Canvas c) {
            Rect b = getBounds();
            if (android.os.Build.VERSION.SDK_INT < 29 || !(c instanceof android.graphics.RecordingCanvas) || b.isEmpty()) {
                inner.draw(c);
                return;
            }
            if (node == null) {
                node = new android.graphics.RenderNode("glass");
                node.setUseCompositingLayer(true, null);
            }
            node.setPosition(b);
            android.graphics.RecordingCanvas rc = node.beginRecording();
            try {
                rc.translate(-b.left, -b.top);
                inner.draw(rc);
            } finally {
                node.endRecording();
            }
            ((android.graphics.RecordingCanvas) c).drawRenderNode(node);
        }

        @Override public void invalidateDrawable(Drawable who) {
            invalidateSelf();
        }

        @Override public void scheduleDrawable(Drawable who, Runnable what, long when) {
            scheduleSelf(what, when);
        }

        @Override public void unscheduleDrawable(Drawable who, Runnable what) {
            unscheduleSelf(what);
        }

        @Override public void getOutline(android.graphics.Outline o) {
            inner.getOutline(o);
        }

        @Override public void setAlpha(int a) {
            inner.setAlpha(a);
        }

        @Override public void setColorFilter(android.graphics.ColorFilter cf) {
            inner.setColorFilter(cf);
        }

        @Override public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /** A control's glass, with a white plate over it that fades in on focus. */
    Glass glass(float radius) {
        return new Glass(radius, dp(0.6f), Glass.DARK);
    }

    interface Status {
        String get();
    }

    /** The parts of the tile tile() made last, for the few tiles that change in place (Now Playing, When This Ends). */
    TextView madeTitle, madeStatus;
    ImageView madeArt;
    LinearLayout madeWords;

    /**
     * A control, as tvOS 26's Control Centre draws them: a glass capsule with its glyph on the left,
     * then its name with its state below. Text only (no glyph) for a sub-page's choices.
     */
    View tile(LinearLayout parent, int w, int h, String glyph, String title, Status status, View.OnClickListener click) {
        return tile(parent, w, h, glyph, null, title, status, click);
    }

    /** The same with a picture in place of the glyph (Now Playing's art), its corners rounded, never tinted. */
    View tile(LinearLayout parent, int w, int h, String glyph, Drawable art, String title, Status status, View.OnClickListener click) {
        Glass white = glass(h / 2f);  // a capsule
        LinearLayout t = new LinearLayout(this);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setBackground(white);
        t.setPadding(dp(14), 0, dp(12), 0);
        t.setFocusable(true);
        t.setClickable(true);

        String now = status == null ? null : status.get();
        // The glyph's colour at rest and on the white plate: white turning dark like the text, or a
        // state colour (Wi-Fi on a named network, a running timer).
        boolean timing = "timer".equals(glyph) && SleepReceiver.timerLeftMs(this) > 0;
        int[] tone = "wifi".equals(glyph) && named(now) ? new int[]{BLUE, BLUE}
                : timing ? new int[]{CYAN, CYAN_ON_WHITE} : new int[]{Color.WHITE, INK};
        ImageView gi = null, ai = null;
        if (glyph != null) {
            gi = new ImageView(this);
            gi.setImageBitmap(Glyphs.get(glyph, dp(16), Color.WHITE));
            gi.setColorFilter(tone[0]);
            t.addView(gi, new LinearLayout.LayoutParams(dp(16), dp(16)));
        } else if (art != null) {
            ai = new ImageView(this);
            ai.setImageDrawable(art);
            ai.setScaleType(ImageView.ScaleType.CENTER_CROP);
            int r = dp(8);
            ai.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r);
                }
            });
            ai.setClipToOutline(true);
            t.addView(ai, new LinearLayout.LayoutParams(dp(34), dp(34)));
        }
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (gi != null) wp.leftMargin = dp(8);
        else if (art != null) wp.leftMargin = dp(10);
        t.addView(words, wp);
        TextView tt = label(12f, "semibold", title);
        words.addView(tt);
        TextView sub = status == null ? null : label(10.5f, "regular", now);
        if (sub != null) {
            sub.setTextColor(0xA6FFFFFF);
            words.addView(sub);
        }
        // Text and glyph change colour with the plate as it fades, frame by frame, so nothing flips
        // ahead of it (white text on a still-white plate, a dark glyph on dark glass).
        ImageView icon = gi;
        white.tint = f -> {
            tt.setTextColor((int) EV.evaluate(f, Color.WHITE, INK));
            if (sub != null) sub.setTextColor((int) EV.evaluate(f, 0xA6FFFFFF, 0x991C1C1E));
            if (icon != null) icon.setColorFilter((int) EV.evaluate(f, tone[0], tone[1]));
        };
        if (timing && sub != null) {
            // The time left, live while the panel is open, as tvOS's "29:59", each tick landing
            // just after a whole second so none is skipped. When it runs out the glyph goes white.
            Runnable tick = new Runnable() {
                @Override
                public void run() {
                    long left = SleepReceiver.timerLeftMs(ControlCentreActivity.this);
                    sub.setText(timerState(left));
                    if (left > 0) {
                        t.postDelayed(this, left % 1000 + 1);
                    } else {
                        tone[0] = Color.WHITE;
                        tone[1] = INK;
                        white.setFocus(white.getFocus());
                    }
                }
            };
            t.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    tick.run();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    v.removeCallbacks(tick);
                }
            });
        }
        t.setOnFocusChangeListener((v, has) -> focusOn(v, white, has, LIFT));
        t.setOnClickListener(v -> {
            click.onClick(v);
            if (sub != null && !isFinishing()) sub.setText(status.get());
        });
        parent.addView(t, new LinearLayout.LayoutParams(w, h));
        madeTitle = tt;
        madeStatus = sub;
        madeArt = ai;
        madeWords = words;
        return t;
    }

    View circle(LinearLayout parent, int s, String glyph, View.OnClickListener click) {
        Glass white = glass(s / 2f);
        ImageView t = new ImageView(this);
        t.setBackground(white);
        t.setScaleType(ImageView.ScaleType.CENTER);
        t.setImageBitmap(Glyphs.get(glyph, Math.round(s * 0.48f), Color.WHITE));
        t.setFocusable(true);
        t.setClickable(true);
        white.tint = f -> t.setColorFilter((int) EV.evaluate(f, Color.WHITE, INK));
        t.setOnFocusChangeListener((v, has) -> focusOn(v, white, has, LIFT));
        t.setOnClickListener(click);
        parent.addView(t, new LinearLayout.LayoutParams(s, s));
        return t;
    }

    TextView label(float size, String weight, String text) {
        TextView t = new TextView(this);
        Ui.textSize(t, size);
        t.setTypeface(Ui.font(this, weight));
        t.setTextColor(Color.WHITE);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setText(text);
        return t;
    }

    /**
     * Focus arriving or leaving: the white plate fades in as the control pops up, tvOS's quick
     * 1.12 settling on 1.08. While the panel is still appearing it's simply shown focused, so
     * nothing in the panel animates under its fade.
     */
    void focusOn(View v, Glass white, boolean has, float scale) {
        if (opening) {
            white.setFocus(has ? 1f : 0f);
            v.setScaleX(has ? scale : 1f);
            v.setScaleY(has ? scale : 1f);
            return;
        }
        Glass.focus(white, has);
        Glass.lift(v, has, scale, 0, 1f, true, 330, Glass.POP);
    }

    // ---------------------------------------------------------------- states

    String wifiName() {
        try {
            android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (nc == null) return NOT_CONNECTED;
            if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) return ETHERNET;
            if (!nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return CONNECTED;
            android.net.wifi.WifiManager wm = getApplicationContext().getSystemService(android.net.wifi.WifiManager.class);
            String ssid = wm.getConnectionInfo().getSSID();
            if (ssid == null || ssid.contains("unknown ssid")) return CONNECTED;
            return ssid.replace("\"", "");
        } catch (Exception e) {
            return CONNECTED;
        }
    }

    /** A Wi-Fi network's name, rather than one of wifiName()'s stand-ins. */
    static boolean named(String wifi) {
        return wifi != null && !wifi.equals(NOT_CONNECTED) && !wifi.equals(ETHERNET) && !wifi.equals(CONNECTED);
    }

    /**
     * Where the TV's sound is going: the output Android routes films and music to, named as the TV
     * names it. What's on the far end of HDMI ARC (speakers, a soundbar, an amplifier) is known
     * only to the TV's system apps, so it's called by its connection, not guessed at; except for
     * speakers SpeakerMute follows, which go by their own name while they're answering.
     */
    String audioOutput() {
        String speakers = SpeakerMute.name();
        android.media.AudioManager am = getSystemService(android.media.AudioManager.class);
        java.util.List<android.media.AudioDeviceInfo> to = null;
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                to = am.getAudioDevicesForAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build());
            } catch (RuntimeException ignored) {
                // not answered on this TV: guessed from what's connected below
            }
        }
        if (to == null || to.isEmpty()) {
            // Before Android 13: the first of Bluetooth, HDMI ARC or optical that's connected,
            // else the TV's own speakers.
            to = new java.util.ArrayList<>();
            for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                if (to.isEmpty() && !"TV Speakers".equals(outputName(d)) && outputName(d) != null) to.add(d);
            }
        }
        StringBuilder s = new StringBuilder();
        for (android.media.AudioDeviceInfo d : to) {
            String n = outputName(d);
            if (n != null && speakers != null && SpeakerMute.external(d)) n = speakers;
            if (n == null || s.indexOf(n) >= 0) continue;
            if (s.length() > 0) s.append(" + ");  // the TCL's dual modes: TV speakers and optical at once
            s.append(n);
        }
        return s.length() > 0 ? s.toString() : "TV Speakers";
    }

    /** An output's name as the TV's own settings give it; null for outputs that aren't for listening. */
    static String outputName(android.media.AudioDeviceInfo d) {
        switch (d.getType()) {
            case android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "TV Speakers";
            case android.media.AudioDeviceInfo.TYPE_HDMI_ARC: return "HDMI ARC";
            case android.media.AudioDeviceInfo.TYPE_HDMI_EARC: return "HDMI eARC";
            case android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL: return "Optical";
            case android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case android.media.AudioDeviceInfo.TYPE_USB_HEADSET: return "Headphones";
            case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case android.media.AudioDeviceInfo.TYPE_BLE_HEADSET:
            case android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER:
                CharSequence n = d.getProductName();
                return n != null && n.length() > 0 ? n.toString() : "Bluetooth";
            default: return null;
        }
    }

    String timerState() {
        return timerState(SleepReceiver.timerLeftMs(this));
    }

    /** "Off", or the time left as tvOS shows it: 29:59, or 1:59:59 over an hour. */
    static String timerState(long ms) {
        if (ms <= 0) return "Off";
        long s = ms / 1000;
        return s >= 3600 ? String.format(Locale.UK, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.UK, "%d:%02d", s / 60, s % 60);
    }
}
