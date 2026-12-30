package app.glasshome.launcher;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.SearchManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * The Guide: what's on, as Freely's TV guide shows it (channels down the side, time across, a
 * week back and a week ahead, catch-up marked), in tvOS's look: the focused programme large at the
 * top over its picture, with what it's about, glass cells, a white plate for focus. OK on
 * something on now or later opens the channel live in its broadcaster's app; on something earlier,
 * that programme in the app's catch-up. Back returns to now, then to Home.
 */
public class GuideActivity extends Activity {

    /** The hours across the screen, as Freely's guide shows. */
    static final long SPAN = 2 * GuideData.HOUR, HALF_HOUR = 30 * GuideData.MIN;

    final Handler ui = new Handler(Looper.getMainLooper());
    /** The listings and the header's pictures are read at background priority: never in the way of the page's frames. */
    final ExecutorService work = Executors.newSingleThreadExecutor(background("guide-listings"));
    final ExecutorService images = Executors.newFixedThreadPool(2, background("guide-art"));
    /** The channels' logos, on a lane of their own: not queued behind the programmes' pictures. */
    final ExecutorService logoLane = Executors.newSingleThreadExecutor();

    /** Threads at Android's background priority. */
    static ThreadFactory background(String name) {
        return job -> new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            job.run();
        }, name);
    }

    /**
     * A development check, off unless asked for with `adb shell setprop log.tag.GlassGuide DEBUG`
     * (then open the Guide again): how long the listings take to read, and to reach the screen
     * after the Guide opens, logged under GlassGuide.
     */
    static final String TIMING = "GlassGuide";
    final boolean timing = Log.isLoggable(TIMING, Log.DEBUG);
    long openedAt;

    /**
     * Channel logos, by address, kept for as long as Home runs: the Guide opens again with them
     * drawn, not arriving one by one. The screen's thread only.
     */
    static final Map<String, Bitmap> LOGOS = new HashMap<>();
    /** Freely's logo width: enough for the 62 x 26 box even at 4K, with a quarter of the pixels of 400. */
    static final int LOGO_W = 200;
    /**
     * What programmes are about ({short, medium}, by channel and programme), kept while Home runs:
     * a re-read of the listings, or the Guide opened again, doesn't ask again. The screen's thread only.
     */
    static final Map<String, String[]> ABOUT = new LinkedHashMap<String, String[]>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String[]> e) {
            return size() > 400;
        }
    };
    /** Descriptions are asked for one at a time, the programme in focus first. */
    final ExecutorService aboutLane = Executors.newSingleThreadExecutor();
    final ArrayDeque<GuideData.Show> aboutWanted = new ArrayDeque<>();
    final Set<String> aboutAsked = new HashSet<>();
    boolean aboutBusy;

    float unit;
    int screenW, screenH;
    Grid grid;
    TextView channelLine, title, meta, subtitle, action, liveBadge;
    /** Tags after the times (Film, CC, AD, SL, HD): outlined like Glassfin's rating box. */
    LinearLayout chips;
    /** How far through a live programme is, after its time left. */
    View progress, progressFill;
    ImageView artFront, artBack;
    View actionPill;
    final List<GuideData.Channel> channels = new ArrayList<>();
    final Set<Long> loaded = new HashSet<>(), loading = new HashSet<>();
    final Set<String> logosAsked = new HashSet<>();
    String artUrl;
    boolean failed;
    /** When the listings were read, and for which day: read again, coming back, once they're four hours old or it's another day. */
    long readAt, readDay;
    boolean reading;
    /** Counts the readings: a day fetched for the list before is dropped, not merged into it. */
    int reads;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        openedAt = SystemClock.uptimeMillis();
        ClipAudit.watch(this);  // a development check, off unless asked for over adb
        // No picture kept of it for coming back to: Android showed that (where it was left, the
        // day before) until it drew again at now. Its black shows instead, for a frame or two.
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);
        unit = Ui.unit(this);
        android.graphics.Point p = Ui.screen(this);
        screenW = p.x;
        screenH = p.y;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        buildHeader(root);
        grid = new Grid(this);
        root.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        grid.setFocusable(true);
        grid.requestFocus();
        showLoading();
        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (channels.isEmpty() && !failed && SystemClock.uptimeMillis() - openedAt < FIRST_MS) {
                    root.postInvalidateDelayed(16);  // asked again next frame
                    return false;
                }
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                return true;
            }
        });
        work.execute(this::start);
    }

    /**
     * How long what was on screen stays while the first listings are read, so the Guide fades in with
     * something in it: it opened on its bare black page, 0.7 s of it on a Fire TV. Then "Loading".
     */
    static final long FIRST_MS = 1500;

    /** Back from an app it opened, or from standby. */
    @Override
    protected void onRestart() {
        super.onRestart();
        backToNow();
    }

    /** Opened again from Home: it can still be there, paused, as Android stops it only once Home settles. */
    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        backToNow();
    }

    /**
     * Back on screen: at what's on now, as when it opens, and the listings read again if they're
     * old. It is an app of its own (singleTask), so otherwise it came back where it was left, a
     * day or more behind.
     */
    void backToNow() {
        if (channels.isEmpty()) return;  // still reading: it opens at now
        grid.dayFocus(false);
        grid.home(false);
        readIfOld();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
        SpeakerMute.start(this);
        SpeakerMute.listen(muteGlyph);
        SpeakerMute.cover("guide", true);
        muteGlyph.run();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        SpeakerMute.unlisten(muteGlyph);
        SpeakerMute.cover("guide", false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // Nothing waiting runs after this: it would hand work to the threads shut down here.
        ui.removeCallbacksAndMessages(null);
        work.shutdownNow();
        images.shutdownNow();
        logoLane.shutdownNow();
        aboutLane.shutdownNow();
        super.onDestroy();
    }

    /**
     * Every half minute: the now line moves, and what's live changes. Left at now, it stays at
     * now: on at each half hour, and to what's on next as a programme ends.
     */
    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (grid.atNow && !channels.isEmpty() && !grid.atHome()) grid.home(true);
            grid.invalidate();
            if (grid.focus != null) describe(grid.focus, grid.focusChannel());
            readIfOld();
            ui.postDelayed(this, 30_000);
        }
    };

    int u(float units) {
        return Math.round(units * unit);
    }

    // ---------------------------------------------------------------- header

    void buildHeader(FrameLayout root) {
        // The focused programme's picture, top right, fading into the black around it (as tvOS's
        // title pages): two layers for a crossfade.
        int artW = Math.round(screenW * 0.64f), artH = u(204);
        FrameLayout art = new FrameLayout(this);
        artBack = new ImageView(this);
        artFront = new ImageView(this);
        for (ImageView v : new ImageView[]{artBack, artFront}) {
            v.setScaleType(ImageView.ScaleType.CENTER_CROP);
            v.setAlpha(0f);
            art.addView(v, new FrameLayout.LayoutParams(-1, -1));
        }
        View left = new View(this);
        left.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF000000, 0xB3000000, 0x33000000, 0x00000000}));
        art.addView(left, new FrameLayout.LayoutParams(Math.round(artW * 0.55f), -1));
        View bottom = new View(this);
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xFF000000, 0xCC000000, 0x4D000000, 0x00000000}));
        art.addView(bottom, new FrameLayout.LayoutParams(-1, Math.round(artH * 0.6f), Gravity.BOTTOM));
        root.addView(art, new FrameLayout.LayoutParams(artW, artH, Gravity.END | Gravity.TOP));

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        channelLine = label(10, "semibold", 0x99FFFFFF, 1);
        channelLine.setLetterSpacing(0.06f);
        text.addView(channelLine);
        title = label(27, "display", Color.WHITE, 1);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2);
        tl.topMargin = u(4);
        text.addView(title, tl);
        // The times, after a red LIVE badge when it's on now (as the Apple TV app marks live).
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        liveBadge = label(9.5f, "semibold", Color.WHITE, 1);
        liveBadge.setText("LIVE");
        liveBadge.setLetterSpacing(0.08f);
        liveBadge.setPadding(u(5), u(2), u(5), u(2));
        GradientDrawable red = new GradientDrawable();
        red.setColor(0xFFFF453A);
        red.setCornerRadius(u(4));
        liveBadge.setBackground(red);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-2, -2);
        bl.rightMargin = u(7);
        metaRow.addView(liveBadge, bl);
        meta = label(13, "semibold", 0x99FFFFFF, 1);
        metaRow.addView(meta);
        // Live: a short bar of how much has played, after the time left (as Glassfin's tiles show progress).
        FrameLayout bar = new FrameLayout(this);
        GradientDrawable track = new GradientDrawable();
        track.setColor(0x4DFFFFFF);
        track.setCornerRadius(u(1.5f));
        bar.setBackground(track);
        progressFill = new View(this);
        GradientDrawable lit = new GradientDrawable();
        lit.setColor(Color.WHITE);
        lit.setCornerRadius(u(1.5f));
        progressFill.setBackground(lit);
        bar.addView(progressFill, new FrameLayout.LayoutParams(0, -1));
        progress = bar;
        LinearLayout.LayoutParams barl = new LinearLayout.LayoutParams(u(44), u(3));
        barl.leftMargin = u(10);
        metaRow.addView(bar, barl);
        chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams cpl = new LinearLayout.LayoutParams(-2, -2);
        cpl.leftMargin = u(4);
        metaRow.addView(chips, cpl);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-2, -2);
        ml.topMargin = u(8);
        text.addView(metaRow, ml);
        // The episode, then what it's about: two lines, under the times.
        subtitle = label(12, "medium", 0x99FFFFFF, 2);
        subtitle.setLineSpacing(u(15) - subtitle.getPaint().getFontMetrics(null), 1f);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.topMargin = u(6);
        text.addView(subtitle, sl);
        FrameLayout.LayoutParams textLp = new FrameLayout.LayoutParams(u(460), -2, Gravity.TOP | Gravity.START);
        textLp.leftMargin = u(40);
        textLp.topMargin = u(34);
        root.addView(text, textLp);

        // What OK does, in a glass capsule under the words (it isn't a button: OK is pressed on the grid).
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(u(11), 0, u(13), 0);
        pill.setBackground(new Glass(u(13), Math.max(1f, unit * 0.6f), Glass.REGULAR));
        actionIcon = new ImageView(this);
        actionIcon.setImageBitmap(Glyphs.get("play", u(10.5f), Color.WHITE));
        pill.addView(actionIcon, new LinearLayout.LayoutParams(u(10.5f), u(10.5f)));
        action = label(11.5f, "semibold", Color.WHITE, 1);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(-2, -2);
        al.leftMargin = u(5);
        pill.addView(action, al);
        actionPill = pill;
        // Straight under the words, wherever they end (one line of description, two, or none), as
        // Glassfin's buttons follow the text above them. When the words change length it glides
        // to its new place rather than jumping.
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-2, u(26));
        pl.topMargin = u(16);
        text.addView(pill, pl);
        pill.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (ot == 0 || ot == t || ob == ot) return;  // first layout, or no move
            v.animate().cancel();
            v.setTranslationY(v.getTranslationY() + ot - t);
            v.animate().translationY(0).setDuration(220).setInterpolator(MainActivity.EASE).start();
        });

        TextClock clock = new TextClock(this);
        clock.setFormat12Hour("HH:mm");
        clock.setFormat24Hour("HH:mm");
        clock.setTimeZone(GuideData.LONDON.getID());
        clock.setTextColor(Color.WHITE);
        clock.setTypeface(Ui.font(this, "semibold"));
        Ui.textSize(clock, 13);
        clock.setShadowLayer(u(6), 0, 0, 0x80000000);
        // The speakers muted: speaker.slash.fill before the time, where the corner pill would cover it.
        LinearLayout status = new LinearLayout(this);
        status.setOrientation(LinearLayout.HORIZONTAL);
        status.setGravity(Gravity.CENTER_VERTICAL);
        muteIcon = new ImageView(this);
        muteIcon.setScaleType(ImageView.ScaleType.CENTER);
        muteIcon.setVisibility(View.GONE);
        muteIcon.setContentDescription("Muted");
        LinearLayout.LayoutParams mutel = new LinearLayout.LayoutParams(-2, -2);
        mutel.rightMargin = u(5);
        status.addView(muteIcon, mutel);
        status.addView(clock);
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        cl.rightMargin = u(40);
        cl.topMargin = u(26);
        root.addView(status, cl);
    }

    ImageView muteIcon;

    final Runnable muteGlyph = () -> {
        if (muteIcon == null) return;
        boolean m = SpeakerMute.muted();
        if (m && muteIcon.getDrawable() == null) muteIcon.setImageBitmap(SpeakerMute.shadowed(this, u(12), u(2)));
        muteIcon.setVisibility(m ? View.VISIBLE : View.GONE);
    };

    TextView label(float size, String weight, int color, int lines) {
        TextView t = new TextView(this);
        t.setTypeface(Ui.font(this, weight));
        Ui.textSize(t, size);
        t.setTextColor(color);
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        return t;
    }

    void showLoading() {
        channelLine.setText("TV GUIDE");
        title.setText("What's On");
        meta.setText("Loading the guide\u2026");
        liveBadge.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);
        subtitle.setText("");
        subtitle.setVisibility(View.GONE);
        actionPill.setVisibility(View.INVISIBLE);
    }

    /** The header for the programme (or, with nothing listed, the channel) in focus. */
    void describe(GuideData.Show s, GuideData.Channel ch) {
        if (ch == null) return;
        long now = System.currentTimeMillis();
        channelLine.setText((ch.number + "  " + ch.name).toUpperCase(Locale.UK));
        if (s == null) {
            title.setText(ch.name);
            meta.setText("No listings");
            liveBadge.setVisibility(View.GONE);
            progress.setVisibility(View.GONE);
            chips.removeAllViews();
            subtitle.setText("");
            subtitle.setMinLines(0);
            subtitle.setVisibility(View.GONE);
            setAction(!installed(ch) ? "Get " + ch.app : startOnly(ch) ? "Open My5" : "Watch Live");
            showArt(null);
            return;
        }
        title.setText(s.title);
        StringBuilder m = new StringBuilder();
        m.append(dayWord(s.start, now)).append("  ").append(s.times);
        boolean live = s.onNow(now);
        liveBadge.setVisibility(live ? View.VISIBLE : View.GONE);
        if (live) {
            long left = (s.end - now + 59_999) / 60_000;
            m.append("  \u00b7  ").append(minutes(left)).append(" left");
        } else if (s.start > now && s.start - now < 12 * GuideData.HOUR) {
            long in = (s.start - now + 59_999) / 60_000;
            m.append("  \u00b7  Starts in ").append(minutes(in));
        } else {
            m.append("  \u00b7  ").append(minutes((s.end - s.start) / 60_000));
        }
        if (s.end <= now && s.watchable(now)) m.append("  \u00b7  Catch Up");
        meta.setText(m);
        progress.setVisibility(live ? View.VISIBLE : View.GONE);
        if (live) {
            float p = (now - s.start) / (float) (s.end - s.start);
            FrameLayout.LayoutParams fl = (FrameLayout.LayoutParams) progressFill.getLayoutParams();
            fl.width = Math.max(u(2), Math.round(u(44) * Math.min(1f, p)));
            progressFill.setLayoutParams(fl);
        }
        showChips(s);
        showAbout(s, false);
        ui.removeCallbacks(aboutFocus);
        ui.postDelayed(aboutFocus, 200);
        // What OK will really do: My5 can't be sent to a channel or a programme, only opened or searched.
        // A programme not on yet: the channel as it is now.
        boolean my5 = startOnly(ch);
        // Short, as Glassfin's and the Apple TV app's buttons are ("Play", "Resume"): the channel
        // is named over the title already. Later on, OK still opens the channel as it is now.
        if (!installed(ch)) setAction("Get " + ch.app);
        else if (s.end > now) setAction(my5 ? "Open My5" : "Watch Live");
        else setAction(s.watchable(now) && !my5 ? "Play" : "Find in " + ch.app);
        showArt(s.image);
    }

    /** Freeview's subject, as a word worth a badge (not plain "entertainment"). */
    static String genreWord(int g) {
        switch (g) {
            case 1: return "Film";
            case 4: return "Sport";
            case 5: return "Kids";
            case 8: return "Drama";
            default: return null;
        }
    }

    /** The badges after the times: the subject, then the access marks Freely has for it. */
    void showChips(GuideData.Show s) {
        chips.removeAllViews();
        if (s == null) return;
        List<String> tags = new ArrayList<>();
        String g = genreWord(s.genre);
        if (g != null) tags.add(g);
        String[] a = s.programId == null || s.channel == null ? null : ABOUT.get(aboutKey(s));
        if (a != null && a.length > 2 && !a[2].isEmpty()) {
            for (String m : a[2].split(",")) {
                String tag = "S".equals(m) ? "CC" : "AD".equals(m) || "SL".equals(m) || "HD".equals(m) ? m : null;
                if (tag != null && !tags.contains(tag)) tags.add(tag);
            }
        }
        for (String t : tags) {
            TextView c = label(10.5f, "semibold", 0x99FFFFFF, 1);
            c.setText(t);
            c.setPadding(u(4), u(1), u(4), u(1));
            GradientDrawable box = new GradientDrawable();
            box.setStroke(Math.max(1, u(1)), 0x45FFFFFF);
            box.setCornerRadius(u(2.5f));
            c.setBackground(box);
            LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
            l.leftMargin = u(6);
            chips.addView(c, l);
        }
    }

    // ---------------------------------------------------------------- what it's about

    static String aboutKey(GuideData.Show s) {
        return s.channel.id + " " + s.programId;
    }

    /**
     * The two lines under the times: the episode, then what it's about, in Freely's medium words when
     * they fit beside it, else its short ones. arrived: the words have just come, so they fade in.
     */
    void showAbout(GuideData.Show s, boolean arrived) {
        String ep = s.subtitle == null ? "" : s.subtitle;
        String[] a = s.programId == null || s.channel == null ? null : ABOUT.get(aboutKey(s));
        CharSequence text = a == null ? ep : aboutText(ep, a[0], a[1]);
        // Until its words are here, room for two lines is kept, so the button doesn't drop as they
        // arrive; once they're known, the box is as tall as they are (none: gone).
        boolean known = a != null || s.programId == null || s.channel == null;
        subtitle.setMinLines(known ? 0 : 2);
        subtitle.setVisibility(known && text.length() == 0 ? View.GONE : View.VISIBLE);
        subtitle.animate().cancel();
        subtitle.setText(text);
        subtitle.setAlpha(arrived ? 0f : 1f);
        if (arrived) subtitle.animate().alpha(1f).setDuration(200).setInterpolator(MainActivity.EASE).start();
    }

    /**
     * The medium words when they fit the two lines beside the episode, else as many of their whole
     * sentences as fit (when that says more than the short words), else the short ones, cut to fit.
     */
    CharSequence aboutText(String ep, String shortWords, String mediumWords) {
        if (!mediumWords.isEmpty()) {
            CharSequence all = withEpisode(ep, mediumWords);
            if (lines(all) <= 2) return all;
            String fit = null;
            for (int i = mediumWords.indexOf(". "); i > 0; i = mediumWords.indexOf(". ", i + 2)) {
                String part = mediumWords.substring(0, i + 1);
                if (lines(withEpisode(ep, part)) > 2) break;
                fit = part;
            }
            if (fit != null && fit.length() >= shortWords.length()) return withEpisode(ep, fit);
        }
        return withEpisode(ep, shortWords.isEmpty() ? mediumWords : shortWords);
    }

    /** The episode (brighter), then the words. */
    static CharSequence withEpisode(String ep, String words) {
        if (words.isEmpty() || ep.isEmpty()) return words.isEmpty() ? ep : words;
        SpannableStringBuilder b = new SpannableStringBuilder(ep);
        b.setSpan(new ForegroundColorSpan(0xCCFFFFFF), 0, ep.length(), 0);
        return b.append("  ·  ").append(words);
    }

    /** How many lines text takes in the box under the times. */
    int lines(CharSequence text) {
        return android.text.StaticLayout.Builder.obtain(text, 0, text.length(), subtitle.getPaint(), u(460))
                .setIncludePad(false).build().getLineCount();
    }

    /** Once focus rests: what the programme in focus is about, then the ones above and below it. */
    final Runnable aboutFocus = () -> {
        GuideData.Show f = grid.focus;
        if (f == null) return;
        long t = Math.max(f.start, System.currentTimeMillis());
        wantAbout(grid.showAt(grid.row + 1, t), true);
        wantAbout(grid.showAt(grid.row - 1, t), true);
        wantAbout(f, true);
    };

    /** first: before anything already waiting (the programme in focus). */
    void wantAbout(GuideData.Show s, boolean first) {
        if (s == null || s.programId == null || s.channel == null) return;
        String key = aboutKey(s);
        if (ABOUT.containsKey(key) || aboutAsked.contains(key)) return;
        aboutWanted.remove(s);
        if (first) aboutWanted.addFirst(s);
        else aboutWanted.addLast(s);
        nextAbout();
    }

    void nextAbout() {
        if (aboutBusy || aboutLane.isShutdown()) return;
        GuideData.Show s = aboutWanted.pollFirst();
        if (s == null) return;
        String key = aboutKey(s);
        if (ABOUT.containsKey(key) || !aboutAsked.add(key)) {
            nextAbout();
            return;
        }
        aboutBusy = true;
        aboutLane.execute(() -> {
            String[] got;
            try {
                got = GuideData.about(s);
            } catch (Exception e) {
                got = null;  // asked again when it's next in focus
            }
            String[] words = got;
            ui.post(() -> {
                aboutBusy = false;
                aboutAsked.remove(key);
                if (isDestroyed()) return;
                if (words != null) {
                    ABOUT.put(key, words);
                    if (grid.focus == s) {
                        showAbout(s, true);
                        showChips(s);
                    }
                }
                nextAbout();
            });
        });
    }

    /** OK down sinks the capsule saying what OK does, and its release brings it back, as Home's cards do. */
    void pressPill(boolean down) {
        if (actionPill.getVisibility() != View.VISIBLE) return;
        float s = down ? 0.94f : 1f;
        actionPill.animate().scaleX(s).scaleY(s).setDuration(MainActivity.PRESS_MS)
                .setInterpolator(down ? MainActivity.EASE_OUT_QUAD : MainActivity.EASE_IN_QUAD).start();
    }

    ImageView actionIcon;
    String actionGlyph = "play";

    void setAction(String text) {
        actionPill.setVisibility(text == null ? View.INVISIBLE : View.VISIBLE);
        if (text != null) action.setText(text);
        // A play mark for what plays; a magnifier for a search in the app.
        String glyph = text != null && text.startsWith("Find") ? "magnifier" : "play";
        if (!glyph.equals(actionGlyph)) {
            actionGlyph = glyph;
            actionIcon.setImageBitmap(Glyphs.get(glyph, u(10.5f), Color.WHITE));
        }
    }

    static String minutes(long min) {
        if (min < 60) return min + " min";
        long h = min / 60, m = min % 60;
        return m == 0 ? h + (h == 1 ? " hr" : " hrs") : h + " hr " + m + " min";
    }

    /** One, for the screen's thread only: the ruler's times are drawn every frame. */
    final SimpleDateFormat hm = GuideData.format("HH:mm");

    String time(long t) {
        return hm.format(new Date(t));
    }

    /** Today, Yesterday, Tomorrow, or the day's name and date. */
    static String dayWord(long t, long now) {
        long day = GuideData.dayStart(t), today = GuideData.dayStart(now);
        if (day == today) return "Today";
        if (day == GuideData.addDays(today, -1)) return "Yesterday";
        if (day == GuideData.addDays(today, 1)) return "Tomorrow";
        return GuideData.format("EEE d MMM").format(new Date(t));
    }

    /** The picture behind the header, a moment after focus settles (not for every programme passed). */
    void showArt(String url) {
        if (url == null ? artUrl == null : url.equals(artUrl)) return;
        artUrl = url;
        ui.removeCallbacks(artLoad);
        if (url == null) {
            // Both: this stops a fade-in that would have hidden the back one at its end.
            artFront.animate().alpha(0f).setDuration(300).start();
            artBack.animate().alpha(0f).setDuration(300).start();
            return;
        }
        ui.postDelayed(artLoad, 220);
    }

    final Runnable artLoad = () -> {
        String url = artUrl;
        if (url == null || images.isShutdown()) return;
        images.execute(() -> {
            Bitmap b = Suggestions.screenImage(this, GuideData.sized(url, 800), Math.round(screenW * 0.64f));
            ui.post(() -> {
                if (b == null || !url.equals(artUrl) || isFinishing()) return;
                // The new picture fades in over the one shown, which then becomes the back layer.
                // A fade-in still going on the one shown stops where it is: its end would hide the new picture.
                ImageView back = artFront;
                artFront = artBack;
                artBack = back;
                back.animate().cancel();
                artFront.bringToFront();
                ((View) artFront.getParent()).invalidate();
                artFront.setImageBitmap(b);
                artFront.setAlpha(0f);
                artFront.animate().alpha(1f).setDuration(350).setInterpolator(MainActivity.EASE)
                        .withEndAction(() -> back.setAlpha(0f)).start();
                // The shades stay on top of both pictures.
                FrameLayout box = (FrameLayout) artFront.getParent();
                for (int i = 0; i < box.getChildCount(); i++) {
                    View v = box.getChildAt(i);
                    if (v != artFront && v != artBack) v.bringToFront();
                }
            });
        });
    };

    // ---------------------------------------------------------------- data

    /** The channels and today's listings: on opening, and again when they're old (readIfOld). */
    void start() {
        try {
            long began = SystemClock.uptimeMillis();
            List<GuideData.Channel> list = GuideData.channels(this);
            // The logos as soon as the channels are known: under way while today's listings come.
            ui.post(() -> {
                for (GuideData.Channel ch : list) logo(ch);
            });
            long today = GuideData.dayStart(System.currentTimeMillis()), listed = SystemClock.uptimeMillis();
            java.util.Map<String, List<GuideData.Show>> day = GuideData.day(this, today, list);
            if (timing) {
                Log.d(TIMING, "Today: channels " + (listed - began) + " ms, listings " + (SystemClock.uptimeMillis() - listed)
                        + " ms, copy " + GuideData.dayFile(this, today).length() + " bytes");
            }
            GuideData.merge(list, day);
            ui.post(() -> {
                reading = false;
                if (isDestroyed()) return;  // left while it loaded
                if (timing && channels.isEmpty()) Log.d(TIMING, "First listing " + (SystemClock.uptimeMillis() - openedAt) + " ms after opening");
                // Read again: at now if it was there, else the same place on the new listings.
                boolean toNow = channels.isEmpty() || grid.atNow;
                channels.clear();
                channels.addAll(list);
                reads++;
                loaded.clear();
                loading.clear();
                loaded.add(today);
                readAt = System.currentTimeMillis();
                readDay = today;
                grid.reread(toNow);
                // What's on now is about, down the first screens of channels, before it's looked at.
                long at = System.currentTimeMillis();
                for (int r = 0; r < Math.min(channels.size(), 16); r++) wantAbout(grid.showAt(r, at), false);
                // The days either side, for scrolling there without a wait.
                need(GuideData.addDays(today, -1));
                need(GuideData.addDays(today, 1));
            });
            GuideData.prune(this);
        } catch (Exception e) {
            ui.post(() -> {
                reading = false;
                if (!channels.isEmpty()) return;  // read again, and failed: what's shown stays
                failed = true;
                channelLine.setText("TV GUIDE");
                title.setText("What's On");
                meta.setText("Can\u2019t load the guide. Check your internet connection.");
                liveBadge.setVisibility(View.GONE);
            });
        }
    }

    /** The listings read again once four hours old (as their copies on disk are) or on a new day. */
    void readIfOld() {
        long now = System.currentTimeMillis();
        if (reading || channels.isEmpty() || work.isShutdown()) return;
        if (now - readAt < GuideData.FRESH_MS && GuideData.dayStart(now) == readDay) return;
        reading = true;
        work.execute(this::start);
    }

    /** The days the window shows (and a little either side) are fetched, if they aren't yet. */
    void needAround(long from, long to) {
        for (long d = GuideData.dayStart(from - 3 * GuideData.HOUR); d <= to + 3 * GuideData.HOUR; d = GuideData.addDays(d, 1)) need(d);
    }

    void need(long midnight) {
        long today = GuideData.dayStart(System.currentTimeMillis());
        if (midnight < GuideData.addDays(today, -GuideData.DAYS_BACK) || midnight > GuideData.addDays(today, GuideData.DAYS_AHEAD)) return;
        if (loaded.contains(midnight) || loading.contains(midnight) || channels.isEmpty()) return;
        if (work.isShutdown()) return;  // the guide has closed
        loading.add(midnight);
        List<GuideData.Channel> list = new ArrayList<>(channels);
        int read = reads;
        work.execute(() -> {
            java.util.Map<String, List<GuideData.Show>> day;
            try {
                long began = SystemClock.uptimeMillis();
                day = GuideData.day(this, midnight, list);
                if (timing) {
                    Log.d(TIMING, dayWord(midnight, System.currentTimeMillis()) + ": listings " + (SystemClock.uptimeMillis() - began)
                            + " ms, copy " + GuideData.dayFile(this, midnight).length() + " bytes");
                }
            } catch (Exception e) {
                ui.post(() -> {
                    if (read == reads) loading.remove(midnight);  // asked for again when next needed
                });
                return;
            }
            ui.post(() -> {
                if (isDestroyed() || read != reads) return;  // the listings were read again meanwhile
                // Merged here, on the screen's thread, so a frame never draws a list mid-change.
                GuideData.merge(list, day);
                loading.remove(midnight);
                loaded.add(midnight);
                grid.landed();
            });
        });
    }

    /** The channel's logo if it's here; if not, fetched (from disk, once it has been seen) for the next frame. */
    Bitmap logo(GuideData.Channel ch) {
        if (ch.logo == null) return null;
        String url = GuideData.sized(ch.logo, LOGO_W);
        Bitmap b = LOGOS.get(url);
        if (b == null && !logoLane.isShutdown() && logosAsked.add(url)) {
            logoLane.execute(() -> {
                Bitmap got = Suggestions.image(this, url, "", LOGO_W);
                if (got == null) return;
                got.prepareToDraw();  // to the graphics chip now, not in the frame that first draws it
                ui.post(() -> {
                    LOGOS.put(url, got);
                    if (!isDestroyed()) grid.invalidate();
                });
            });
        }
        return b;
    }

    // ---------------------------------------------------------------- opening

    /** Its app can't be sent to a channel or a programme: My5, unless a link that does it was set for this TV. */
    static boolean startOnly(GuideData.Channel ch) {
        return "com.channel5.my5".equals(ch.pkg) && (ch.live == null || FireTv.live(ch.pkg, slug(ch), null) == null);
    }

    boolean installed(GuideData.Channel ch) {
        return Suggestions.installed(this, FireTv.real(ch.pkg));
    }

    /**
     * OK: on now or later, the channel live in its app; earlier, the programme in the app's catch-up.
     * The links are the ones each app answers on this TV: Freely's own TV-app
     * links where an app takes them (iPlayer, ITVX's catch-up), ITVX's channel links, Channel 4's web pages, and My5 (whose links go
     * through its server, and show an error) opened at its start, or searched, instead. My5's TV
     * app has no way in to a channel: it reads one from my5://watch/C7 and then never acts on it.
     */
    void open(GuideData.Show s, GuideData.Channel ch) {
        if (ch == null) return;
        if (!installed(ch)) {
            Suggestions.start(this, FireTv.store(ch.pkg, ch.app));
            return;
        }
        long now = System.currentTimeMillis();
        String app = FireTv.real(ch.pkg);
        boolean my5 = startOnly(ch);
        List<Intent> tries = new ArrayList<>();
        boolean live = s == null || s.end > now;
        if (live) {
            tries.addAll(liveLinks(ch));
        } else {
            String link = catchUpLink(s);
            if (link != null && !my5) tries.add(Suggestions.view(link, app));
            tries.add(new Intent(Intent.ACTION_SEARCH).setPackage(app).putExtra(SearchManager.QUERY, s.title));
        }
        android.content.pm.PackageManager pm = getPackageManager();
        for (Intent i : tries) {
            // Started afresh: an app already open (ITVX) only comes to the front with what it last
            // showed, and drops the link.
            if (Intent.ACTION_VIEW.equals(i.getAction())) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            if (i.resolveActivity(pm) != null && Suggestions.start(this, i)) {
                Suggestions.leftOnChannel(this, app, Intent.ACTION_VIEW.equals(i.getAction()));
                // Live on iPlayer: past "Select who's watching" without a press.
                if (live && KeysService.IPLAYER.equals(ch.pkg)) KeysService.pickIPlayerProfile();
                return;
            }
        }
        Intent launch = Suggestions.launchIntent(this, app);
        if (launch != null) Suggestions.start(this, launch);
    }

    /** The ways to open the channel live in its app, best first; none for an app that can only be opened at its start. */
    static List<Intent> liveLinks(GuideData.Channel ch) {
        List<Intent> out = new ArrayList<>();
        if (ch.live == null) return out;
        Intent set = FireTv.live(ch.pkg, slug(ch), iplayerId(ch));
        if (set != null) out.add(set);
        if (startOnly(ch)) return out;
        String link = liveLink(ch), app = FireTv.real(ch.pkg);
        if (link != null) out.add(Suggestions.view(link, app));
        // Fire TV's iPlayer may be another build of it: its web page too, if it takes that.
        if (FireTv.on) out.add(Suggestions.view(ch.live, app));
        return out;
    }

    /** iPlayer's channel ids, by the channel's page on bbc.co.uk (what Freely lists). */
    static final Map<String, String> IPLAYER = new HashMap<>();

    static {
        String[][] ids = {{"bbcone", "bbc_one_london"}, {"bbctwo", "bbc_two_england"}, {"bbcthree", "bbc_three"},
                {"bbcfour", "bbc_four"}, {"bbcnews", "bbc_news24"}, {"bbcparliament", "bbc_parliament"},
                {"cbbc", "cbbc"}, {"cbeebies", "cbeebies"}, {"bbcscotland", "bbc_scotland"}, {"bbcalba", "bbc_alba"}};
        for (String[] i : ids) IPLAYER.put(i[0], i[1]);
    }

    static final String IPLAYER_TV = "https://www.live.bbctvapps.co.uk/tap/iplayer/ait/launch/iplayer.aitx?deeplink=tv/playback/";

    /** The channel's name at the end of its live page's address (bbcone, itv2). */
    static String slug(GuideData.Channel ch) {
        return Uri.parse(ch.live).getLastPathSegment();
    }

    static String iplayerId(GuideData.Channel ch) {
        String slug = slug(ch);
        return slug == null ? null : IPLAYER.get(slug);
    }

    /** The channel live: iPlayer's TV link (its web page doesn't open the app), else the channel's page. */
    static String liveLink(GuideData.Channel ch) {
        if (ch.live == null) return null;
        if ("bbc.iplayer.android".equals(ch.pkg)) {
            String id = iplayerId(ch);
            return id == null ? null : IPLAYER_TV + id;
        }
        if ("air.ITVMobilePlayer".equals(ch.pkg)) {
            // ITVX opens a channel live for any itv.com link with ?channel= (its name, as Freely's
            // hub/itv, hub/itv2 ... end); the hub link itself only opens the app.
            String name = slug(ch);
            return name == null ? null : "https://www.itv.com/watch?channel=" + name;
        }
        return ch.live;
    }

    /** The programme's catch-up: Freely's link, or for Channel 4 (whose app takes only its web pages) the page. */
    static String catchUpLink(GuideData.Show s) {
        if (s.catchUp == null) return null;
        Uri u = Uri.parse(s.catchUp);
        if ("ait.channel4.com".equals(u.getHost())) {
            String brand = u.getQueryParameter("brand"), programme = u.getQueryParameter("programme");
            return brand == null || programme == null ? null
                    : "https://www.channel4.com/programmes/" + brand + "/on-demand/" + programme;
        }
        return s.catchUp;
    }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        MainActivity.navSound(this, ev, false);
        return super.dispatchKeyEvent(ev);
    }

    @Override
    public void onBackPressed() {
        // Away from now: back to it first, as Freely's guide does; at now, back to Home.
        if (!channels.isEmpty() && (grid.onDay || !grid.atHome())) {
            grid.dayFocus(false);
            grid.home(true);
            return;
        }
        // Kept, on a Fire TV: opened again (the remote's TV button) it's there at once.
        if (FireTv.on && isTaskRoot() && moveTaskToBack(true)) return;
        super.onBackPressed();
    }

    // ---------------------------------------------------------------- the grid

    /**
     * Channels down, time across, drawn in one view: a TV draws the whole guide in a pass, where
     * a view for every programme (hundreds) made each scroll a re-layout.
     */
    final class Grid extends View {
        // Layout, in design units (960 x 540).
        final float rulerY = 197, rowsY = 217, rowH = 40, pitch = 47, chanX = 40, chanW = 100, gridX = 148, right = 920;
        final int visibleRows = 6;

        /** The window: its first moment (left edge) and first row, where they're heading, and now. */
        long start, startTarget;
        float top, topTarget;
        /** The left edge as it moves: a double, as a float holds today's time only to two minutes. */
        double startF;
        int row;
        GuideData.Show focus, lastFocus;
        /** The time up and down keep to (Freely's: the programme you moved to across). */
        long anchor;
        float focusIn = 1f, focusOut;
        /** Focus on the day, over the channels (up from the first one), as Freely's day strip. */
        boolean onDay;
        /** At now and not moved from it since: the window keeps to now as time goes on (tick). */
        boolean atNow;
        /** OK went down here: it opens on the way up, so the app opened isn't handed the release. */
        boolean okDown;
        float dayFocus;
        ValueAnimator dayFade;
        ValueAnimator scroll, fade;
        long lastKey;
        /** The day over the channels, worked out when the window or the date moves, not every frame. */
        String dayText;
        long dayKey = Long.MIN_VALUE, dayUntil;

        android.graphics.Shader bottomFade, backing;
        float backingTop;
        int fadeH;
        final Paint shade = new Paint(), rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG),
                small = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG),
                bitmaps = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final RectF r = new RectF(), spare = new RectF();  // spare: a shadow, a logo's box (a frame makes none)
        final Path tri = new Path();
        final Typeface medium, semibold;

        Grid(Context c) {
            super(c);
            medium = Ui.font(c, "medium");
            semibold = Ui.font(c, "semibold");
            text.setTypeface(medium);
            text.setTextSize(11 * unit);
            small.setTypeface(medium);
            small.setTextSize(9 * unit);
            fill.setStyle(Paint.Style.FILL);
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(Math.max(1f, unit * 0.5f));
        }

        float px(float units) {
            return units * unit;
        }

        float pxPerMs() {
            return (right - gridX) * unit / SPAN;
        }

        float x(long t) {
            return px(gridX) + (float) ((t - startF) * pxPerMs());
        }

        GuideData.Channel focusChannel() {
            return row >= 0 && row < channels.size() ? channels.get(row) : null;
        }

        long earliest() {
            return GuideData.addDays(GuideData.dayStart(System.currentTimeMillis()), -GuideData.DAYS_BACK);
        }

        long latest() {
            return GuideData.addDays(GuideData.dayStart(System.currentTimeMillis()), GuideData.DAYS_AHEAD + 1) - SPAN;
        }

        long floor30(long t) {
            return t - Math.floorMod(t, HALF_HOUR);
        }

        /** The window at now: the half hour now is in at the left, focus on what's on. */
        void home(boolean animate) {
            long now = System.currentTimeMillis();
            long s = floor30(now);
            if (!animate) {
                start = startTarget = s;
                startF = s;
            }
            anchor = now;
            if (row >= channels.size()) row = 0;
            GuideData.Show at = showAt(row, now);
            go(row, at, s, animate);
            atNow = true;
        }

        /**
         * The listings were read again: at now, or where it was. What had focus is the same
         * programme in the new listings, so it's swapped in as it is, with no fade.
         */
        void reread(boolean toNow) {
            if (row >= channels.size()) row = 0;
            GuideData.Show same = focus == null ? null : showAt(row, focus.start + 1);
            if (same != null && same.start == focus.start && same.end == focus.end) {
                focus = same;
                lastFocus = null;
            }
            if (toNow) home(false);
            else go(row, same != null && same == focus ? same : showAt(row, anchor), startTarget, false);
        }

        boolean atHome() {
            long now = System.currentTimeMillis();
            GuideData.Show at = showAt(row, now);
            return startTarget == floor30(now) && (focus == at);
        }

        /** A day has arrived: what was empty may now have programmes, focus among them. */
        void landed() {
            if (focus == null) {
                GuideData.Show at = showAt(row, anchor);
                if (at != null) setFocus(at);
            } else if (atNow) {
                // Left at now: just after midnight, what's on now (begun yesterday) can arrive
                // after the day that has focus on what's next; focus goes back to what's on.
                long t = System.currentTimeMillis();
                GuideData.Show on = showAt(row, t);
                if (on != null && on != focus && on.onNow(t)) {
                    home(false);
                } else {
                    describe(focus, focusChannel());
                }
            } else {
                describe(focus, focusChannel());
            }
            invalidate();
        }

        /** The programme on the row at time t, or the nearest one to it. */
        GuideData.Show showAt(int rowIndex, long t) {
            if (rowIndex < 0 || rowIndex >= channels.size()) return null;
            GuideData.Show best = null;
            long bestD = Long.MAX_VALUE;
            for (GuideData.Show s : channels.get(rowIndex).shows) {
                if (s.start <= t && t < s.end) return s;
                long d = Math.min(Math.abs(s.start - t), Math.abs(s.end - t));
                if (d < bestD) {
                    bestD = d;
                    best = s;
                }
            }
            // Only a near one: far away (a day not fetched yet) is no answer.
            return bestD <= 3 * GuideData.HOUR ? best : null;
        }

        void setFocus(GuideData.Show s) {
            if (s == focus) return;
            // The one left fades out from as lit as it is now (half way in on a held arrow, or dimmed
            // under the day), all the way to nothing.
            float from = focus == null ? 0f : focusIn * (1f - 0.75f * dayFocus);
            lastFocus = focus;
            focus = s;
            if (fade != null) fade.cancel();
            focusOut = from;
            focusIn = 0f;
            fade = ValueAnimator.ofFloat(0f, 1f);
            fade.setDuration(170);
            fade.setInterpolator(MainActivity.EASE);
            fade.addUpdateListener(a -> {
                float f = (float) a.getAnimatedValue();
                focusIn = f;
                focusOut = from * (1f - f);
                invalidate();
            });
            fade.start();
            describe(s, focusChannel());
        }

        /** Focus to show s on row r, the window moved to startAt (and the row brought into view). */
        void go(int r, GuideData.Show s, long startAt, boolean animate) {
            row = r;
            startAt = Math.max(earliest(), Math.min(latest(), startAt));
            float topAt = topTarget;
            if (r < topAt) topAt = r;
            if (r > topAt + visibleRows - 1) topAt = r - visibleRows + 1;
            topAt = Math.max(0, Math.min(Math.max(0, channels.size() - visibleRows), topAt));
            // The same programme (or still none, on another row): only the header changes. Else
            // focus moves, fading off the one left even when there's nothing to go to.
            if (focus == s) describe(s, focusChannel());
            setFocus(s);
            scrollTo(startAt, topAt, animate);
            needAround(startAt, startAt + SPAN);
        }

        void scrollTo(long s, float t, boolean animate) {
            atNow = false;  // home() sets it again after
            startTarget = s;
            topTarget = t;
            if (scroll != null) scroll.cancel();
            if (!animate) {
                startF = s;
                start = s;
                top = t;
                invalidate();
                return;
            }
            double fromS = startF;
            float fromT = top;
            scroll = ValueAnimator.ofFloat(0f, 1f);
            scroll.setDuration(320);
            scroll.setInterpolator(MainActivity.EASE);
            scroll.addUpdateListener(a -> {
                float f = (float) a.getAnimatedValue();
                startF = fromS + (s - fromS) * f;
                start = (long) startF;
                top = fromT + (t - fromT) * f;
                invalidate();
            });
            scroll.start();
        }

        // ------------------------------------------------------------ moving

        @Override
        public boolean onKeyDown(int k, KeyEvent ev) {
            if (channels.isEmpty()) return super.onKeyDown(k, ev);
            // Held: one move each 90 ms, after tvOS's 0.3 s wait.
            if (ev.getRepeatCount() > 0) {
                long t = ev.getEventTime();
                if (t - ev.getDownTime() < 300 || t - lastKey < 90) return true;
            }
            lastKey = ev.getEventTime();
            boolean fast = ev.getRepeatCount() > 0;
            if (onDay) {
                switch (k) {
                    case KeyEvent.KEYCODE_DPAD_LEFT: return days(-1);
                    case KeyEvent.KEYCODE_DPAD_RIGHT: return days(1);
                    case KeyEvent.KEYCODE_DPAD_UP: return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                        dayFocus(false);
                        Clicks.move(getContext(), 0.5f, false);
                        return true;
                    default: break;
                }
            }
            switch (k) {
                case KeyEvent.KEYCODE_DPAD_UP: return rows(-1, fast);
                case KeyEvent.KEYCODE_DPAD_DOWN: return rows(1, fast);
                case KeyEvent.KEYCODE_CHANNEL_UP:
                case KeyEvent.KEYCODE_PAGE_UP: return rows(-visibleRows, fast);
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                case KeyEvent.KEYCODE_PAGE_DOWN: return rows(visibleRows, fast);
                case KeyEvent.KEYCODE_DPAD_LEFT: return across(-1, fast);
                case KeyEvent.KEYCODE_DPAD_RIGHT: return across(1, fast);
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                case KeyEvent.KEYCODE_MEDIA_NEXT: return days(1);
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return days(-1);
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    if (ev.getRepeatCount() == 0) {
                        okDown = true;
                        pressPill(true);
                    }
                    return true;
                default: return super.onKeyDown(k, ev);
            }
        }

        /**
         * OK opens on its release, as a button does. Opened on the press, the app came up in time
         * for the release: ITVX, already running, took it as OK on its own home screen and stayed
         * there instead of going to the channel.
         */
        @Override
        public boolean onKeyUp(int k, KeyEvent ev) {
            if (k != KeyEvent.KEYCODE_DPAD_CENTER && k != KeyEvent.KEYCODE_ENTER) return super.onKeyUp(k, ev);
            boolean down = okDown;
            okDown = false;
            if (down) pressPill(false);
            if (down && !ev.isCanceled() && !channels.isEmpty()) open(focus, focusChannel());
            return true;
        }

        boolean rows(int d, boolean fast) {
            int to = Math.max(0, Math.min(channels.size() - 1, row + d));
            if (to == row && d < 0 && !fast) {
                dayFocus(true);
                Clicks.move(getContext(), 0.5f, false);
                return true;
            }
            if (to == row) {
                Glass.dirY = d < 0 ? -1 : 1;
                return true;
            }
            go(to, showAt(to, anchor), startTarget, true);
            Clicks.move(getContext(), 0.5f, fast);
            return true;
        }

        boolean across(int d, boolean fast) {
            List<GuideData.Show> shows = focusChannel() == null ? null : focusChannel().shows;
            if (shows == null || shows.isEmpty()) return true;
            GuideData.Show next;
            if (focus == null) {
                next = showAt(row, anchor);
            } else {
                int i = shows.indexOf(focus) + d;
                next = i >= 0 && i < shows.size() ? shows.get(i) : null;
            }
            // The end of what's fetched: the window moves on and the next day comes in.
            if (next == null || next.start < earliest() || next.start >= latest() + SPAN) {
                long s = Math.max(earliest(), Math.min(latest(), startTarget + d * HALF_HOUR));
                if (s != startTarget) scrollTo(s, topTarget, true);
                needAround(s, s + SPAN);
                return true;
            }
            long s = startTarget;
            if (d < 0 && next.start < s && next.end - s < 45 * GuideData.MIN) s = floor30(next.start);
            else if (d < 0 && next.end <= s) s = floor30(next.start);
            if (d > 0 && next.start >= s + SPAN - 40 * GuideData.MIN) s = floor30(next.start) - HALF_HOUR;
            s = Math.max(earliest(), Math.min(latest(), s));
            anchor = Math.max(next.start, s) + GuideData.MIN;
            go(row, next, s, true);
            Clicks.move(getContext(), 0.5f, fast);
            return true;
        }

        void dayFocus(boolean on) {
            if (onDay == on) return;
            onDay = on;
            if (on) atNow = false;
            if (dayFade != null) dayFade.cancel();
            dayFade = ValueAnimator.ofFloat(dayFocus, on ? 1f : 0f);
            dayFade.setDuration(on ? 170 : 180);
            dayFade.setInterpolator(MainActivity.EASE);
            dayFade.addUpdateListener(a -> {
                dayFocus = (float) a.getAnimatedValue();
                invalidate();
            });
            dayFade.start();
            // The programme stays lit beneath, as where Down goes back to; dimmed while the day has focus.
            invalidate();
        }

        boolean days(int d) {
            long s = Math.max(earliest(), Math.min(latest(), startTarget + d * GuideData.DAY));
            if (s == startTarget) return true;
            Clicks.move(getContext(), 0.5f, false);
            anchor = Math.max(earliest(), anchor + d * GuideData.DAY);
            go(row, showAt(row, anchor), s, true);
            return true;
        }

        // ------------------------------------------------------------ drawing

        @Override
        protected void onDraw(Canvas c) {
            if (channels.isEmpty()) return;
            long now = System.currentTimeMillis();
            long end = (long) (startF + SPAN);
            float gx = px(gridX), gr = px(right);
            // The grid on black, the header's picture fading into it just above the times.
            if (backing == null || backingTop != px(rulerY)) {
                backingTop = px(rulerY);
                backing = new android.graphics.LinearGradient(0, backingTop - px(26), 0, backingTop - px(4), 0x00000000, 0xFF000000,
                        android.graphics.Shader.TileMode.CLAMP);
            }
            shade.setShader(backing);
            c.drawRect(0, backingTop - px(26), getWidth(), getHeight(), shade);

            // The day, over the channels; the times, over the grid.
            small.setTypeface(semibold);
            small.setTextSize(9.5f * unit);
            if (startTarget != dayKey || now >= dayUntil) {
                dayKey = startTarget;
                dayUntil = GuideData.addDays(GuideData.dayStart(now), 1);  // at midnight Today becomes Yesterday
                // The day the window starts in: at 23:00 it's still today, though most of it is tomorrow.
                dayText = dayWord(startTarget + GuideData.MIN, now);
            }
            String day = dayText;
            float dw = small.measureText(day) + px(20);
            r.set(px(chanX), px(rulerY) - px(2), px(chanX) + Math.max(dw, px(chanW)), px(rulerY) + px(16));
            float pillRight = r.right;
            c.save();
            float ds = 1f + 0.06f * dayFocus;
            c.scale(ds, ds, r.centerX(), r.centerY());
            fill.setColor(0x24FFFFFF);
            c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill);
            if (dayFocus > 0f) {
                fill.setColor(Color.argb(Math.round(255 * dayFocus), 255, 255, 255));
                c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill);
            }
            small.setColor(blend(Color.WHITE, 0xFF111114, dayFocus));
            small.setTextAlign(Paint.Align.CENTER);
            c.drawText(day, r.centerX(), r.centerY() + small.getTextSize() * 0.36f, small);
            if (dayFocus > 0f) {
                // Left and right change the day: chevrons either side say so.
                small.setColor(blend(0x00111114, 0x99111114, dayFocus));
                c.drawText("\u2039", r.left + px(8), r.centerY() + small.getTextSize() * 0.36f, small);
                c.drawText("\u203a", r.right - px(8), r.centerY() + small.getTextSize() * 0.36f, small);
            }
            c.restore();
            small.setTextAlign(Paint.Align.LEFT);
            small.setTypeface(medium);
            small.setTextSize(9 * unit);
            float nx = x(now);
            boolean nowShown = nx >= gx && nx <= gr;
            String nowText = time(now);
            float nowHalf = (small.measureText(nowText) + px(12)) / 2f;
            // Its capsule keeps clear of the day (now, just after a half hour, is close to it); the
            // stem stays at now, still under the capsule.
            float cx = Math.max(nx, pillRight + nowHalf + px(4));
            line.setColor(0x33FFFFFF);
            line.setStrokeWidth(Math.max(1f, px(0.6f)));
            for (long t = floor30((long) startF); t < end; t += HALF_HOUR) {
                float tx = x(t);
                if (tx < gx - px(1)) continue;
                // Each half hour: a short tick down to the rows, its time beside it (not under now's).
                c.drawLine(tx, px(rulerY) + px(9), tx, px(rulerY) + px(15), line);
                String label = time(t);
                float lw = small.measureText(label);
                if (nowShown && tx + px(4) < cx + nowHalf + px(4) && tx + px(4) + lw > cx - nowHalf - px(4)) continue;
                small.setColor(0x8CFFFFFF);
                c.drawText(label, tx + px(4), px(rulerY) + px(12), small);
            }

            // The rows, from just under the times to the bottom of the screen.
            c.save();
            c.clipRect(0, px(rowsY) - px(4), getWidth(), getHeight());
            int first = Math.max(0, (int) Math.floor(top)), last = Math.min(channels.size() - 1, (int) Math.ceil(top) + visibleRows + 1);
            // The programmes' glass first, then their words over every row's glass.
            for (int pass = BODY; pass <= WORDS; pass++) {
                for (int i = first; i <= last; i++) {
                    GuideData.Channel ch = channels.get(i);
                    float y = px(rowsY) + (i - top) * px(pitch);
                    if (pass == BODY) channelCard(c, ch, y, i == row);
                    c.save();
                    // Room for the programme focus just left, still lifted and shadowed as it settles
                    // (3 px wider, 2 taller and its shadow 4 lower): the focused one's own clip.
                    c.clipRect(gx - px(2), y - px(4), gr + px(8), y + px(rowH) + px(8));
                    for (GuideData.Show s : ch.shows) {
                        if (s.end <= startF || s.start >= end) continue;
                        if (s == focus) continue;  // drawn last, over its neighbours
                        float f = s == lastFocus ? focusOut : 0f;
                        cell(c, s, y, f, now, gx, pass);
                    }
                    c.restore();
                }
            }
            if (focus != null && focus.channel != null) {
                int fi = channels.indexOf(focus.channel);
                if (fi >= 0) {
                    float y = px(rowsY) + (fi - top) * px(pitch);
                    c.save();
                    // Its row's right edge too: a programme running on past the window stops there
                    // with the rest, not at the screen's edge.
                    c.clipRect(gx - px(2), px(rowsY) - px(4), gr + px(8), getHeight());
                    cell(c, focus, y, focusIn * (1f - 0.75f * dayFocus), now, gx);
                    c.restore();
                }
            }
            c.restore();
            // The rows fade out at the bottom of the screen rather than stop at its edge.
            if (bottomFade == null || fadeH != getHeight()) {
                fadeH = getHeight();
                bottomFade = new android.graphics.LinearGradient(0, fadeH - px(46), 0, fadeH, 0x00000000, 0xE6000000,
                        android.graphics.Shader.TileMode.CLAMP);
            }
            shade.setShader(bottomFade);
            c.drawRect(0, fadeH - px(46), getWidth(), fadeH, shade);
            // Now, on the time row: the time in a red capsule, as the Apple TV app marks live, with a
            // short stem down to the rows. Below, what's on now is lit up to now (cell): Fraser
            // preferred that to a red line down the guide (2026-12-16).
            if (nowShown) {
                line.setColor(0xFFFF453A);
                line.setStrokeWidth(Math.max(2f, px(1f)));
                c.drawLine(nx, px(rulerY) + px(14), nx, px(rowsY) - px(2), line);
                r.set(cx - nowHalf, px(rulerY) - px(1), cx + nowHalf, px(rulerY) + px(15));
                fill.setColor(0xFFFF453A);
                c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill);
                small.setTypeface(semibold);
                small.setColor(Color.WHITE);
                small.setTextAlign(Paint.Align.CENTER);
                c.drawText(nowText, cx, r.centerY() + small.getTextSize() * 0.36f, small);
                small.setTextAlign(Paint.Align.LEFT);
            }
        }

        void channelCard(Canvas c, GuideData.Channel ch, float y, boolean current) {
            r.set(px(chanX), y, px(chanX + chanW), y + px(rowH));
            if (current) {
                fill.setColor(0x1FFFFFFF);
                c.drawRoundRect(r, px(8), px(8), fill);
            }
            small.setTypeface(semibold);
            small.setTextSize(9 * unit);
            small.setColor(current ? 0xE6FFFFFF : 0x73FFFFFF);
            String n = String.valueOf(ch.number);
            c.drawText(n, r.left + px(9), r.centerY() + small.getTextSize() * 0.36f, small);
            Bitmap b = logo(ch);
            float lx = r.left + px(30), lw = r.right - px(8) - lx, lh = px(26);
            if (b != null) {
                float scale = Math.min(lw / b.getWidth(), lh / b.getHeight());
                float w = b.getWidth() * scale, h = b.getHeight() * scale;
                float bx = lx + (lw - w) / 2f, by = r.centerY() - h / 2f;
                bitmaps.setAlpha(current ? 255 : 190);
                spare.set(bx, by, bx + w, by + h);
                c.drawBitmap(b, null, spare, bitmaps);
            } else {
                text.setTypeface(medium);
                text.setTextSize(9 * unit);
                text.setColor(0xB3FFFFFF);
                c.drawText(fit(ch.name, text, lw), lx, r.centerY() + text.getTextSize() * 0.36f, text);
            }
        }

        /** One programme: glass, its title and times; f (0..1) is focus, a white plate and a lift. */
        static final int BODY = 1, WORDS = 2, BOTH = 3;

        void cell(Canvas c, GuideData.Show s, float y, float f, long now, float gx) {
            cell(c, s, y, f, now, gx, BOTH);
        }

        /** pass: BODY (glass, plate, progress), WORDS (title, times), or BOTH. */
        void cell(Canvas c, GuideData.Show s, float y, float f, long now, float gx, int pass) {
            float x0 = x(s.start) + px(3), x1 = x(s.end) - px(3);
            if (x1 - x0 < px(2)) return;
            // Too short for its name (a five-minute slot): left as a gap in the row, not an empty
            // pill, unless focus is on it. Measured on its whole length, so a long programme cut
            // at the window's edge still shows its end.
            if (f <= 0f && x1 - x0 < px(46)) return;
            boolean past = s.end <= now, live = s.onNow(now);
            c.save();
            r.set(x0, y, x1, y + px(rowH));
            if ((pass & BODY) != 0) {
            // Lifted: the plate grows by a few pixels all round, as the Glass pills do. Scaled
            // instead, a film's ends grew past the grid's edge and were cut flat there.
            if (f > 0f) r.inset(-px(3) * f, -px(2) * f);
            if (f > 0f) {
                fill.setColor(Color.argb(Math.round(70 * f), 0, 0, 0));
                spare.set(r);
                spare.offset(0, px(4) * f);
                c.drawRoundRect(spare, px(10), px(10), fill);
            }
            float rad = px(10);
            fill.setColor(past ? 0x0DFFFFFF : live ? 0x26FFFFFF : 0x17FFFFFF);
            c.drawRoundRect(r, rad, rad, fill);
            // A hairline edge, lighter on what's on now: glass, not grey blocks.
            float hw = rim.getStrokeWidth() / 2f;
            rim.setColor(past ? 0x0FFFFFFF : live ? 0x2EFFFFFF : 0x1AFFFFFF);
            c.drawRoundRect(r.left + hw, r.top + hw, r.right - hw, r.bottom - hw, rad - hw, rad - hw, rim);
            if (live) {
                // What has played of it: a lighter tint up to now, which lines up down the guide.
                c.save();
                c.clipRect(r.left, r.top, Math.min(r.right, x(now)), r.bottom);
                fill.setColor(0x1AFFFFFF);
                c.drawRoundRect(r, rad, rad, fill);
                c.restore();
            }
            if (f > 0f) {
                fill.setColor(Color.argb(Math.round(255 * f), 255, 255, 255));
                c.drawRoundRect(r, rad, rad, fill);
            }
            if (live) {
                // How far through it is: a thin bar along the bottom.
                float p = (now - s.start) / (float) (s.end - s.start);
                float bx0 = r.left + px(9), bx1 = r.right - px(9);
                fill.setColor(blend(0x33FFFFFF, 0x26000000, f));
                c.drawRoundRect(bx0, r.bottom - px(5), bx1, r.bottom - px(3), px(1), px(1), fill);
                fill.setColor(blend(0xCCFFFFFF, 0xB3000000, f));
                c.drawRoundRect(bx0, r.bottom - px(5), bx0 + (bx1 - bx0) * p, r.bottom - px(3), px(1), px(1), fill);
            }
            }  // body
            if ((pass & WORDS) == 0) {
                c.restore();
                return;
            }
            // The words start just inside the grid's edge when the programme began before it, and
            // end inside its right edge when it runs on past (cut there, a letter was sliced). A
            // slot too narrow for a word shows none, rather than a letter and dots.
            float tx = Math.max(x0, gx) + px(10), room = Math.min(x1, px(right)) - px(10) - tx;
            if (room > px(26)) {
                text.setTypeface(medium);
                text.setTextSize(11.5f * unit);  // Glassfin's Caption2 (23 px)
                text.setColor(blend(past ? 0x99FFFFFF : 0xFFFFFFFF, 0xFF111114, f));
                c.drawText(fit(s.title, text, room), tx, y + px(17), text);
                small.setTypeface(medium);
                small.setTextSize(9.5f * unit);  // Glassfin's Caption3 (21 px) at its secondary 50 %
                small.setColor(blend(0x80FFFFFF, 0xA6111114, f));
                float sx = tx;
                if (past && s.watchable(now)) {
                    // Catch-up: a small play mark, as Freely's.
                    float h = px(6.5f), by = y + px(31.5f) - h * 0.9f;
                    tri.reset();
                    tri.moveTo(sx, by);
                    tri.lineTo(sx + h * 0.87f, by + h / 2f);
                    tri.lineTo(sx, by + h);
                    tri.close();
                    fill.setColor(small.getColor());
                    c.drawPath(tri, fill);
                    sx += px(10);
                }
                // Both times when they fit, else when it starts, else nothing: never a time cut short.
                String when = s.times;
                float left = room - (sx - tx);
                if (small.measureText(when) > left) when = s.startText;
                if (small.measureText(when) <= left) c.drawText(when, sx, y + px(31.5f), small);
            }
            c.restore();
        }

        int blend(int a, int b, float f) {
            if (f <= 0f) return a;
            if (f >= 1f) return b;
            int aa = a >>> 24, ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
            int ba = b >>> 24, br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
            return Color.argb(Math.round(aa + (ba - aa) * f), Math.round(ar + (br - ar) * f),
                    Math.round(ag + (bg - ag) * f), Math.round(ab + (bb - ab) * f));
        }

        /** The words cut to the room there is, with an ellipsis. */
        String fit(String s, Paint p, float w) {
            if (s == null) return "";
            if (p.measureText(s) <= w) return s;
            float dots = p.measureText("\u2026");
            int n = p.breakText(s, true, Math.max(0f, w - dots), null);
            return n <= 0 ? "" : s.substring(0, n).trim() + "\u2026";
        }
    }
}
