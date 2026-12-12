package com.brunomendessm.cleanlauncher;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.Collator;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The whole launcher: clock, favourite apps row, shortcuts, an all-apps grid and a background picker.
 * Layout is designed on a 1920x1080 canvas and scaled to the real screen with px().
 */
public class MainActivity extends Activity {
    private static final String PREFS = "clean";
    private static final String KEY_FAVORITES = "favorites", KEY_PALETTE = "palette", KEY_BRIGHTNESS = "brightness", KEY_ROWS = "rows",
            KEY_CONTINUE = "continue", KEY_ASKED_TV = "asked_tv";
    private static final String TV_LISTINGS = "android.permission.READ_TV_LISTINGS";
    private static final int REQ_TV = 7;
    /** "Continue watching" cards: five per screen width. */
    private static final int CONT_W = (1920 - 2 * 96 - 4 * 32) / 5, CONT_H = CONT_W * 9 / 16;

    /** First-run favourites: shown only if installed. Users change them from the app menu. */
    private static final String[] DEFAULT_FAVORITES = {
            "com.google.android.youtube.tv", "com.netflix.ninja", "com.amazon.amazonvideo.livingroom",
            "com.disney.disneyplus", "com.wbd.stream", "com.globo.globotv", "com.stremio.one",
            "com.crunchyroll.crunchyroid", "com.spotify.tv.android", "com.google.android.youtube.tvmusic",
    };

    private static final int MARGIN = 96, GAP = 32, COLS = 6,
            // Six 16:9 cards plus five gaps fill the width between the side margins exactly: 6*261 + 5*32 = 1726.
            CARD_W = (1920 - 2 * MARGIN - (COLS - 1) * GAP) / COLS, CARD_H = CARD_W * 9 / 16, RADIUS = 18, BAR_H = 76, SIDE_W = 640,
            /** Space from the clock to "Apps", and from the app cards to "Continue watching". */
            HEADER_GAP = 88, SECTION_GAP = 40,
            /** Space between a section title and its cards. */
            TITLE_GAP = 22;
    private static final int GRID_COLS = 6, GRID_W = 258, GRID_H = 145;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final Interpolator EASE = new DecelerateInterpolator(2f);

    private float scale;
    private Typeface regular, medium, bold;
    private FrameLayout root, home;
    private AuroraView aurora;
    private TextView clock, date, appsTitle;
    private HorizontalScrollView favScroll;
    private LinearLayout favRow;
    private LineIcon netIcon;
    private ScrollView homeScroll;
    private LinearLayout contSection, contRow;
    private HorizontalScrollView contScroll;
    private ArtLoader artLoader;
    private String contSignature = null;
    private boolean userAskedTv;
    private String movingPkg;
    private int swallowKeyUp;
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private FrameLayout sidePages;
    private View sidePage;
    private Runnable sideBack;
    private ConnectivityManager connectivity;
    private boolean tickRegistered;

    private final ArrayDeque<Overlay> overlays = new ArrayDeque<>();
    private final Map<String, Drawable> art = new HashMap<>();
    private final Map<String, String> labels = new HashMap<>();

    private static final class Overlay {
        final ViewGroup view;
        final View returnFocus;
        final Runnable onClose;
        final boolean hidesHome;

        Overlay(ViewGroup view, View returnFocus, Runnable onClose, boolean hidesHome) {
            this.view = view;
            this.returnFocus = returnFocus;
            this.onClose = onClose;
            this.hidesHome = hidesHome;
        }
    }

    private final BroadcastReceiver tick = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { updateClock(); }
    };

    private final BroadcastReceiver packagesChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            art.clear();
            labels.clear();
            View f = getCurrentFocus();
            fillFavorites(f != null && f.getTag() instanceof String ? (String) f.getTag() : null);
        }
    };

    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) { postNetwork(); }
        @Override public void onLost(Network n) { postNetwork(); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { postNetwork(); }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        scale = Math.max(dm.widthPixels, dm.heightPixels) / 1920f;
        regular = Typeface.create("sans-serif", Typeface.NORMAL);
        medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        bold = Build.VERSION.SDK_INT >= 28 ? Typeface.create(Typeface.SANS_SERIF, 700, false)
                : Typeface.create("sans-serif", Typeface.BOLD);

        root = new FrameLayout(this);
        aurora = new AuroraView(this);
        aurora.setMode(savedPalette());
        aurora.setBrightness(savedBrightness());
        root.addView(aurora, new FrameLayout.LayoutParams(MATCH, MATCH));
        // The home screen scrolls vertically only when it doesn't fit (two app rows + continue watching).
        homeScroll = new ScrollView(this);
        homeScroll.setVerticalScrollBarEnabled(false);
        homeScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        homeScroll.setFillViewport(true);
        homeScroll.setClipChildren(false);
        home = new FrameLayout(this);
        home.setClipChildren(false);
        home.setClipToPadding(false);
        homeScroll.addView(home, new FrameLayout.LayoutParams(MATCH, WRAP));
        root.addView(homeScroll, new FrameLayout.LayoutParams(MATCH, MATCH));

        artLoader = new ArtLoader(this);
        buildHeader();
        buildContinue();
        buildFavorites();
        // The background is its own hardware layer below the window (AuroraView); the window needs alpha to show it.
        getWindow().setFormat(PixelFormat.TRANSLUCENT);
        setContentView(root);
        // Continue-watching row focused: show the bottom of the page; anything else: the top.
        root.getViewTreeObserver().addOnGlobalFocusChangeListener((oldFocus, newFocus) -> {
            if (newFocus == null || !isInside(newFocus, home)) return;
            boolean bottom = isInside(newFocus, contSection);
            int max = Math.max(0, home.getHeight() - homeScroll.getHeight());
            homeScroll.post(() -> homeScroll.smoothScrollTo(0, bottom ? max : 0));
        });

        IntentFilter pf = new IntentFilter();
        pf.addAction(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pf.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pf.addDataScheme("package");
        registerReceiver(packagesChanged, pf);

        connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        try { connectivity.registerDefaultNetworkCallback(networkCallback); } catch (Exception ignored) { }

        root.post(this::focusFirst);
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(packagesChanged); } catch (Exception ignored) { }
        try { connectivity.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) { }
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter tf = new IntentFilter(Intent.ACTION_TIME_TICK);
        tf.addAction(Intent.ACTION_TIME_CHANGED);
        tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(tick, tf);
        tickRegistered = true;
        updateClock();
        refreshNetwork();
        askTvPermissionOnce();
        refreshContinue();
        aurora.start();
    }

    @Override
    protected void onPause() {
        if (tickRegistered) {
            unregisterReceiver(tick);
            tickRegistered = false;
        }
        aurora.stop();
        super.onPause();
    }

    /** Home pressed while already home: close everything and go back to the first app. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        while (popOverlay()) { }
        if (movingPkg != null) {
            movingPkg = null;
            appsTitle.setText(R.string.apps);
            fillFavorites(null);
        }
        favScroll.scrollTo(0, 0);
        contScroll.scrollTo(0, 0);
        homeScroll.scrollTo(0, 0);
        focusFirst();
    }

    @Override
    public void onBackPressed() {
        // Inside a side panel sub-page, Back goes to the previous page; otherwise it closes the top overlay.
        if (sideBack != null && sidePages != null) {
            Runnable back = sideBack;
            back.run();
            return;
        }
        popOverlay(); // a launcher has nothing to go back to
    }

    // ---------------------------------------------------------------- home screen

    private void buildHeader() {
        date = text(34, 0xB3FFFFFF, medium);
        shadow(date, 10);
        home.addView(date, at(px(MARGIN + 4), px(86), WRAP, WRAP));

        clock = text(200, Color.WHITE, bold);
        clock.setIncludeFontPadding(false);
        clock.setLetterSpacing(-0.03f);
        shadow(clock, 28);
        home.addView(clock, at(px(MARGIN - 6), px(140), WRAP, WRAP));

        // Top-right bar: "Apps", settings (opens the side panel) and the network indicator.
        // All bare and monochrome with a soft shadow; the focused one gets a white backdrop.
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setClipChildren(false);
        bar.setClipToPadding(false);
        bar.addView(pill(getString(R.string.apps), v -> showAllApps()), new LinearLayout.LayoutParams(WRAP, px(BAR_H)));
        bar.addView(roundButton(new LineIcon(LineIcon.GEAR, 0xE6FFFFFF), getString(R.string.settings), v -> showSidePanel()),
                barGap());
        netIcon = new LineIcon(LineIcon.WIFI, 0xE6FFFFFF);
        bar.addView(roundButton(netIcon, getString(R.string.network), v -> openSettings(Settings.ACTION_WIFI_SETTINGS)),
                barGap());
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(WRAP, px(BAR_H), Gravity.TOP | Gravity.RIGHT);
        bl.topMargin = px(84);
        bl.rightMargin = px(MARGIN - 12);
        home.addView(bar, bl);
    }

    private LinearLayout.LayoutParams barGap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(BAR_H), px(BAR_H));
        lp.leftMargin = px(8);
        return lp;
    }

    /** A bare text button with a soft shadow; white pill with dark text when focused. */
    private View pill(String label, View.OnClickListener click) {
        final TextView t = text(32, 0xF2FFFFFF, medium);
        t.setText(label);
        t.setGravity(Gravity.CENTER);
        t.setPadding(px(26), 0, px(26), 0);
        shadow(t, 10);
        final GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(BAR_H / 2));
        bg.setColor(Color.TRANSPARENT);
        t.setBackground(bg);
        t.setFocusable(true);
        t.setOnClickListener(click);
        t.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : Color.TRANSPARENT);
            t.setTextColor(has ? 0xFF111118 : 0xF2FFFFFF);
            if (has) t.setShadowLayer(0, 0, 0, 0);
            else shadow(t, 10);
            pop(v, has, 1.08f);
        });
        return t;
    }

    /** A bare round icon button with a soft shadow; white circle with a dark icon when focused. */
    private View roundButton(final LineIcon icon, String desc, View.OnClickListener click) {
        FrameLayout b = new FrameLayout(this);
        final GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.TRANSPARENT);
        b.setBackground(bg);
        icon.setShadow(true);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(icon);
        b.addView(iv, new FrameLayout.LayoutParams(px(40), px(40), Gravity.CENTER));
        b.setFocusable(true);
        b.setContentDescription(desc);
        b.setOnClickListener(click);
        b.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : Color.TRANSPARENT);
            icon.setColor(has ? 0xFF111118 : 0xE6FFFFFF);
            icon.setShadow(!has);
            pop(v, has, 1.12f);
        });
        return b;
    }

    /** Scrolls a horizontal row so the focused card sits inside the screen margins (not at the edge). */
    private void keepInView(final View card, final HorizontalScrollView scroll, final View container) {
        scroll.post(() -> {
            int left = 0;
            for (View v = card; v != null && v != container; v = (View) v.getParent()) left += v.getLeft();
            int right = left + card.getWidth();
            int sx = scroll.getScrollX(), w = scroll.getWidth(), m = px(MARGIN);
            int target = sx;
            if (right - sx > w - m) target = right - (w - m);
            else if (left - sx < m) target = left - m;
            target = Math.max(0, target);
            if (target != sx) scroll.smoothScrollTo(target, 0);
        });
    }

    private void keepInView(View card) {
        keepInView(card, favScroll, favRow);
    }

    private static boolean isInside(View v, View ancestor) {
        for (View p = v; p != null; p = p.getParent() instanceof View ? (View) p.getParent() : null) {
            if (p == ancestor) return true;
        }
        return false;
    }

    /** Positions the app rows and the continue-watching section; the page grows (and scrolls) if needed. */
    private void layoutHome() {
        boolean cont = contSection.getVisibility() == View.VISIBLE;
        int rows = savedRows();
        // The clock has no font padding: its view top + ascent is the baseline, i.e. the bottom of the digits.
        int clockBottom = px(140) + Math.round(-clock.getPaint().getFontMetrics().ascent);
        // Same integer metrics TextView uses for its own height, so both sections line up to the pixel.
        Paint.FontMetricsInt tf = appsTitle.getPaint().getFontMetricsInt();
        int titleToCards = (tf.bottom - tf.top) + px(TITLE_GAP);
        int appsTitleTop = clockBottom + px(HEADER_GAP);
        int cardsTop = appsTitleTop + titleToCards;
        int cardsBottom = cardsTop + rows * px(CARD_H) + (rows - 1) * px(GAP);
        int contTop = cardsBottom + px(SECTION_GAP);
        setTop(appsTitle, appsTitleTop);
        setTop(favScroll, cardsTop - px(30));   // favRow has 30 px of padding for the focus zoom
        setTop(contSection, contTop);

        int bottom = cont ? contTop + titleToCards + px(CONT_H) + px(16 + 36 + 30) + px(48) : 0;
        home.setMinimumHeight(Math.max(getResources().getDisplayMetrics().heightPixels, bottom));
        home.requestLayout();
    }

    private static void setTop(View v, int top) {
        ((FrameLayout.LayoutParams) v.getLayoutParams()).topMargin = top;
    }

    // ---------------------------------------------------------------- continue watching

    private void buildContinue() {
        contSection = new LinearLayout(this);
        contSection.setOrientation(LinearLayout.VERTICAL);
        contSection.setClipChildren(false);
        contSection.setClipToPadding(false);
        TextView title = sectionTitle(R.string.continue_watching);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(WRAP, WRAP);
        tl.leftMargin = px(MARGIN);
        contSection.addView(title, tl);

        contScroll = new HorizontalScrollView(this);
        contScroll.setHorizontalScrollBarEnabled(false);
        contScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        contScroll.setClipChildren(false);
        contScroll.setClipToPadding(false);
        contRow = new LinearLayout(this);
        contRow.setOrientation(LinearLayout.HORIZONTAL);
        contRow.setClipChildren(false);
        contRow.setClipToPadding(false);
        contRow.setPadding(px(MARGIN), px(TITLE_GAP), px(MARGIN), px(22));
        contScroll.addView(contRow, new FrameLayout.LayoutParams(WRAP, WRAP));
        contSection.addView(contScroll, new LinearLayout.LayoutParams(MATCH, WRAP));
        contSection.setVisibility(View.GONE);
        home.addView(contSection, at(0, 0, MATCH, WRAP));
    }

    private boolean continueEnabled() {
        return prefs().getBoolean(KEY_CONTINUE, true);
    }

    private boolean hasTvPermission() {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(TV_LISTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** First launch: Android asks once whether the launcher may read the continue-watching list. */
    private void askTvPermissionOnce() {
        if (Build.VERSION.SDK_INT < 26 || !continueEnabled() || hasTvPermission()) return;
        if (prefs().getBoolean(KEY_ASKED_TV, false)) return;
        prefs().edit().putBoolean(KEY_ASKED_TV, true).apply();
        requestPermissions(new String[] {TV_LISTINGS}, REQ_TV);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != REQ_TV) return;
        boolean denied = results.length > 0 && results[0] != PackageManager.PERMISSION_GRANTED;
        // Android refused without asking ("don't ask again"): open this app's settings so it can be allowed there.
        if (userAskedTv && denied && !shouldShowRequestPermissionRationale(TV_LISTINGS)) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) { }
        }
        userAskedTv = false;
        contSignature = null;
        refreshContinue();
    }

    /** Reloads the list in the background; rebuilds the row only if something changed. */
    private void refreshContinue() {
        if (!continueEnabled() || Build.VERSION.SDK_INT < 26) {
            showContinue(java.util.Collections.<WatchNext.Item>emptyList());
            return;
        }
        if (!hasTvPermission()) {
            showPermissionTile();
            return;
        }
        final Context app = getApplicationContext();
        worker.execute(() -> {
            final List<WatchNext.Item> items = WatchNext.load(app);
            runOnUiThread(() -> showContinue(items));
        });
    }

    private void showContinue(List<WatchNext.Item> all) {
        List<WatchNext.Item> items = new ArrayList<>();
        for (WatchNext.Item it : all) if (launchIntent(it.pkg) != null) items.add(it);
        String sig = WatchNext.signature(items);
        if (sig.equals(contSignature)) return;
        contSignature = sig;

        View focused = getCurrentFocus();
        int focusIndex = -1;
        if (focused != null && isInside(focused, contRow)) {
            for (int i = 0; i < contRow.getChildCount(); i++) {
                if (isInside(focused, contRow.getChildAt(i))) focusIndex = i;
            }
        }
        contRow.removeAllViews();
        for (int i = 0; i < items.size(); i++) {
            View tile = continueTile(items.get(i), i == items.size() - 1);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
            if (i > 0) lp.leftMargin = px(GAP);
            contRow.addView(tile, lp);
        }
        contSection.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        layoutHome();
        if (focusIndex >= 0 && contRow.getChildCount() > 0) {
            View f = firstFocusable((ViewGroup) contRow.getChildAt(Math.min(focusIndex, contRow.getChildCount() - 1)));
            if (f != null) f.requestFocus();
        } else if (focused == null || !focused.isAttachedToWindow()) {
            focusFirst();
        }
    }

    /** Without permission the section shows a single card that asks for it (or opens app info if blocked). */
    private void showPermissionTile() {
        if ("permission".equals(contSignature)) return;
        contSignature = "permission";
        contRow.removeAllViews();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        View card = shortcut(LineIcon.PLAY, getString(R.string.allow_access), v -> {
            prefs().edit().putBoolean(KEY_ASKED_TV, true).apply();
            userAskedTv = true;
            requestPermissions(new String[] {TV_LISTINGS}, REQ_TV);
        });
        card.setId(View.generateViewId());
        card.setNextFocusRightId(card.getId());
        col.addView(card, new LinearLayout.LayoutParams(px(CONT_W), px(CONT_H)));
        TextView hint = text(22, 0xB3FFFFFF, regular);
        hint.setText(R.string.allow_continue_hint);
        shadow(hint, 8);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(px(CONT_W * 2), WRAP);
        hl.topMargin = px(16);
        col.addView(hint, hl);
        contRow.addView(col, new LinearLayout.LayoutParams(WRAP, WRAP));
        contSection.setVisibility(View.VISIBLE);
        layoutHome();
    }

    /** Cover image with app badge and progress bar; title and episode underneath. OK resumes playback. */
    private View continueTile(final WatchNext.Item it, boolean last) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);
        col.setClipToPadding(false);
        int w = px(CONT_W), h = px(CONT_H);

        FrameLayout card = new FrameLayout(this);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(px(RADIUS));
        shape.setColor(0xFF15151C);
        card.setBackground(shape);
        card.setClipToOutline(true);

        // While the cover loads: the app icon, dimmed, in the middle.
        ImageView placeholder = new ImageView(this);
        placeholder.setImageDrawable(icon(it.pkg));
        placeholder.setAlpha(0.35f);
        card.addView(placeholder, new FrameLayout.LayoutParams(px(64), px(64), Gravity.CENTER));
        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.FIT_XY);
        card.addView(cover, new FrameLayout.LayoutParams(MATCH, MATCH));
        artLoader.load(it.art, w, h, cover);

        // Bottom fade so the badge and progress bar read on bright covers.
        View fade = new View(this);
        fade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0x00000000, 0x99000000}));
        card.addView(fade, new FrameLayout.LayoutParams(MATCH, h / 2, Gravity.BOTTOM));

        ImageView badge = new ImageView(this);
        badge.setImageDrawable(icon(it.pkg));
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(px(34), px(34), Gravity.TOP | Gravity.LEFT);
        bl.leftMargin = px(12);
        bl.topMargin = px(12);
        badge.setElevation(px(2));
        card.addView(badge, bl);

        float progress = it.progress();
        if (progress > 0.01f && progress < 0.99f) {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            GradientDrawable track = new GradientDrawable();
            track.setCornerRadius(px(3));
            track.setColor(0x59FFFFFF);
            bar.setBackground(track);
            View fill = new View(this);
            GradientDrawable fg = new GradientDrawable();
            fg.setCornerRadius(px(3));
            fg.setColor(Color.WHITE);
            fill.setBackground(fg);
            bar.addView(fill, new LinearLayout.LayoutParams(0, MATCH, progress));
            bar.addView(new View(this), new LinearLayout.LayoutParams(0, MATCH, 1f - progress));
            FrameLayout.LayoutParams pl = new FrameLayout.LayoutParams(MATCH, px(6), Gravity.BOTTOM);
            pl.leftMargin = pl.rightMargin = px(14);
            pl.bottomMargin = px(12);
            card.addView(bar, pl);
        }

        final View ring = new View(this);
        GradientDrawable rg = new GradientDrawable();
        rg.setCornerRadius(px(RADIUS));
        rg.setColor(Color.TRANSPARENT);
        rg.setStroke(px(4), Color.WHITE);
        ring.setBackground(rg);
        ring.setAlpha(0f);
        card.addView(ring, new FrameLayout.LayoutParams(MATCH, MATCH));

        TextView title = text(26, Color.WHITE, medium);
        title.setText(it.title);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        shadow(title, 8);
        TextView sub = text(22, 0xB3FFFFFF, regular);
        sub.setText(subtitle(it));
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        shadow(sub, 8);

        card.setFocusable(true);
        card.setContentDescription(it.title);
        if (last) {
            card.setId(View.generateViewId());
            card.setNextFocusRightId(card.getId());
        }
        card.setOnFocusChangeListener((v, has) -> {
            if (has) keepInView(v, contScroll, contRow);
            pop(v, has, 1.08f);
            ring.animate().alpha(has ? 1f : 0f).setDuration(160).start();
        });
        card.setOnClickListener(v -> resume(it));

        col.addView(card, new LinearLayout.LayoutParams(w, h));
        LinearLayout.LayoutParams ttl = new LinearLayout.LayoutParams(w, WRAP);
        ttl.topMargin = px(16);
        col.addView(title, ttl);
        col.addView(sub, new LinearLayout.LayoutParams(w, WRAP));
        return col;
    }

    /** "S3 · E7 · Episode title", or just the episode title, or the app name. */
    private String subtitle(WatchNext.Item it) {
        StringBuilder sb = new StringBuilder();
        if (it.season != null && it.episode != null) sb.append(getString(R.string.season_episode, it.season, it.episode));
        if (it.episodeTitle != null && !it.episodeTitle.equals(it.title)) {
            if (sb.length() > 0) sb.append(" \u00B7 ");
            sb.append(it.episodeTitle);
        }
        return sb.length() > 0 ? sb.toString() : label(it.pkg);
    }

    /** Opens the item where it was left, always inside the app that published it. */
    private void resume(WatchNext.Item it) {
        Intent i = null;
        try {
            if (it.intentUri != null) {
                if (it.intentUri.startsWith("intent:") || it.intentUri.startsWith("#Intent")) {
                    i = Intent.parseUri(it.intentUri, Intent.URI_INTENT_SCHEME);
                    i.setSelector(null);
                    if (i.getComponent() != null && !it.pkg.equals(i.getComponent().getPackageName())) i.setComponent(null);
                } else {
                    i = new Intent(Intent.ACTION_VIEW, Uri.parse(it.intentUri));
                }
                i.setPackage(it.pkg);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
        } catch (Exception ignored) {
            i = null;
        }
        if (i != null) {
            try {
                startActivity(i);
                return;
            } catch (Exception ignored) { }
        }
        launch(it.pkg);
    }

    // ---------------------------------------------------------------- favourites

    private void buildFavorites() {
        appsTitle = sectionTitle(R.string.apps);
        home.addView(appsTitle, at(px(MARGIN), 0, WRAP, WRAP));
        favScroll = new HorizontalScrollView(this);
        favScroll.setHorizontalScrollBarEnabled(false);
        favScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        favScroll.setClipChildren(false);
        favScroll.setClipToPadding(false);
        // favRow holds one or two horizontal rows that scroll together.
        favRow = new LinearLayout(this);
        favRow.setOrientation(LinearLayout.VERTICAL);
        favRow.setClipChildren(false);
        favRow.setClipToPadding(false);
        int pad = px(30);
        favRow.setPadding(px(MARGIN), pad, px(MARGIN), pad);
        favScroll.addView(favRow, new FrameLayout.LayoutParams(WRAP, WRAP));
        home.addView(favScroll, at(0, 0, MATCH, WRAP));
        fillFavorites(null);
    }

    /** Lays out the favourites (plus the trailing "All apps" card) in the saved number of rows. */
    private void fillFavorites(String focusPkg) {
        favRow.removeAllViews();
        int rows = savedRows();
        layoutHome();

        List<String> favs = favorites();
        int total = favs.size() + 1;
        // Two rows: six columns that fill the width; longer lists make both rows longer (and scroll).
        int cols = rows == 2 ? Math.max(COLS, (total + 1) / 2) : total;
        LinearLayout row = null;
        View focus = null;
        for (int i = 0; i < total; i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setClipChildren(false);
                row.setClipToPadding(false);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(WRAP, WRAP);
                if (i > 0) rl.topMargin = px(GAP);
                favRow.addView(row, rl);
            }
            View tile, card;
            LinearLayout.LayoutParams lp;
            if (i < favs.size()) {
                String pkg = favs.get(i);
                tile = appTile(pkg, CARD_W, CARD_H, false);
                card = tile.findViewWithTag(pkg);
                lp = new LinearLayout.LayoutParams(WRAP, WRAP);
                if (pkg.equals(focusPkg)) focus = card;
            } else {
                tile = card = shortcut(LineIcon.GRID, getString(R.string.all_apps), v -> showAllApps());
                card.setOnFocusChangeListener(chain(card.getOnFocusChangeListener(), (v, has) -> {
                    if (has) keepInView(v);
                }));
                lp = new LinearLayout.LayoutParams(px(CARD_W), px(CARD_H));
            }
            if (i % cols > 0) lp.leftMargin = px(GAP);
            // Right at the end of a row stays put instead of jumping up to the top bar.
            if (i % cols == cols - 1 || i == total - 1) {
                card.setId(View.generateViewId());
                card.setNextFocusRightId(card.getId());
            }
            row.addView(tile, lp);
        }
        if (focus != null) focus.requestFocus();
    }

    /** A banner card with the app name under it. The card itself is the focusable view, tagged with the package. */
    private View appTile(final String pkg, int w, int h, final boolean inGrid) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);
        col.setClipToPadding(false);

        FrameLayout card = new FrameLayout(this);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(px(RADIUS));
        Drawable banner = banner(pkg, px(w), px(h));
        if (banner != null) {
            shape.setColor(0xFF15151C);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setImageDrawable(banner);
            card.addView(iv, new FrameLayout.LayoutParams(MATCH, MATCH));
        } else {
            Drawable icon = icon(pkg);
            shape.setColor(tint(icon));
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            int s = Math.round(px(h) * 0.48f);
            card.addView(iv, new FrameLayout.LayoutParams(s, s, Gravity.CENTER));
        }
        card.setBackground(shape);
        card.setClipToOutline(true);

        final View ring = new View(this);
        GradientDrawable rg = new GradientDrawable();
        rg.setCornerRadius(px(RADIUS));
        rg.setColor(Color.TRANSPARENT);
        rg.setStroke(px(4), Color.WHITE);
        ring.setBackground(rg);
        ring.setAlpha(0f);
        card.addView(ring, new FrameLayout.LayoutParams(MATCH, MATCH));

        final TextView name = text(inGrid ? 26 : 28, Color.WHITE, medium);
        name.setText(label(pkg));
        shadow(name, 10);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        final float idle = inGrid ? 0.7f : 0f;
        name.setAlpha(idle);

        card.setTag(pkg);
        card.setFocusable(true);
        card.setContentDescription(label(pkg));
        card.setOnFocusChangeListener((v, has) -> {
            if (has && !inGrid) keepInView(v);
            pop(v, has, 1.1f);
            ring.animate().alpha(has ? 1f : 0f).setDuration(160).start();
        });
        card.setOnClickListener(v -> launch(pkg));
        card.setOnLongClickListener(v -> {
            showAppMenu(pkg, v, inGrid);
            return true;
        });

        if (!inGrid && pkg.equals(movingPkg)) {
            FrameLayout holder = new FrameLayout(this);
            holder.setClipChildren(false);
            holder.setClipToPadding(false);
            holder.addView(card, new FrameLayout.LayoutParams(MATCH, MATCH));
            decorateMoving(holder, card, pkg);
            col.addView(holder, new LinearLayout.LayoutParams(px(w), px(h)));
        } else {
            col.addView(card, new LinearLayout.LayoutParams(px(w), px(h)));
        }
        if (inGrid) {
            LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(px(w), WRAP);
            nl.topMargin = px(16);
            col.addView(name, nl);
        }
        return col;
    }

    /** A glassy tile with a line icon and a label; turns solid white when focused. */
    private View shortcut(int kind, String label, View.OnClickListener click) {
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER);
        final GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(RADIUS));
        bg.setColor(0x14FFFFFF);
        bg.setStroke(Math.max(1, px(2)), 0x1FFFFFFF);
        t.setBackground(bg);

        final LineIcon icon = new LineIcon(kind, 0xE6FFFFFF);
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(icon);
        t.addView(iv, new LinearLayout.LayoutParams(px(40), px(40)));

        final TextView name = text(28, 0xE6FFFFFF, medium);
        name.setText(label);
        shadow(name, 10);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(WRAP, WRAP);
        nl.topMargin = px(12);
        t.addView(name, nl);

        t.setFocusable(true);
        t.setContentDescription(label);
        t.setOnClickListener(click);
        t.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : 0x14FFFFFF);
            icon.setColor(has ? 0xFF111118 : 0xE6FFFFFF);
            name.setTextColor(has ? 0xFF111118 : 0xE6FFFFFF);
            if (has) name.setShadowLayer(0, 0, 0, 0);
            else shadow(name, 10);
            pop(v, has, 1.1f);
        });
        return t;
    }

    // ---------------------------------------------------------------- overlays

    private void showAllApps() {
        FrameLayout ov = new FrameLayout(this);
        ov.setBackgroundColor(0xB308080E);
        ov.setClickable(true);

        TextView title = text(48, Color.WHITE, bold);
        title.setText(R.string.all_apps);
        shadow(title, 16);
        ov.addView(title, at(px(MARGIN), px(64), WRAP, WRAP));

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setClipChildren(false);
        sv.setClipToPadding(false);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        grid.setPadding(px(MARGIN), px(30), px(MARGIN), px(90));

        List<String> apps = allApps();
        LinearLayout row = null;
        for (int i = 0; i < apps.size(); i++) {
            if (i % GRID_COLS == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setClipChildren(false);
                row.setClipToPadding(false);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(WRAP, WRAP);
                if (i > 0) rl.topMargin = px(28);
                grid.addView(row, rl);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
            if (i % GRID_COLS > 0) lp.leftMargin = px(36);
            row.addView(appTile(apps.get(i), GRID_W, GRID_H, true), lp);
        }
        sv.addView(grid, new FrameLayout.LayoutParams(MATCH, WRAP));
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(MATCH, MATCH);
        sl.topMargin = px(150);
        ov.addView(sv, sl);

        pushOverlay(ov, null, null, true);
        View first = firstFocusable(grid);
        if (first != null) first.requestFocus();
    }

    private void showAppMenu(final String pkg, View from, final boolean inGrid) {
        final List<String> favs = favorites();
        final int idx = favs.indexOf(pkg);
        List<String> names = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (idx >= 0 && !inGrid && favs.size() > 1) {
            names.add(getString(R.string.reorder));
            actions.add(() -> startReorder(pkg));
        }
        if (idx >= 0) {
            names.add(getString(R.string.remove_from_home));
            actions.add(() -> {
                favs.remove(pkg);
                saveFavorites(favs);
                fillFavorites(null);
                if (!inGrid) focusFirst();
            });
        } else {
            names.add(getString(R.string.add_to_home));
            actions.add(() -> {
                favs.add(pkg);
                saveFavorites(favs);
                fillFavorites(null);
            });
        }
        names.add(getString(R.string.app_info));
        actions.add(() -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) { }
        });

        FrameLayout ov = new FrameLayout(this);
        ov.setBackgroundColor(0x99000000);
        ov.setClickable(true);
        LinearLayout panel = panel();
        TextView title = text(36, Color.WHITE, bold);
        title.setText(label(pkg));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(MATCH, WRAP);
        tl.bottomMargin = px(16);
        tl.leftMargin = px(20);
        panel.addView(title, tl);
        View first = null;
        for (int i = 0; i < names.size(); i++) {
            final Runnable action = actions.get(i);
            View option = option(names.get(i), null, v -> {
                popOverlay();
                action.run();
            });
            panel.addView(option, new LinearLayout.LayoutParams(MATCH, WRAP));
            if (first == null) first = option;
        }
        ov.addView(panel, new FrameLayout.LayoutParams(px(640), WRAP, Gravity.CENTER));
        pushOverlay(ov, from);
        first.requestFocus();
    }

    /** Dark panel sliding in from the right. Its pages (main, background, interface) swap with a soft slide. */
    private void showSidePanel() {
        View from = getCurrentFocus();
        FrameLayout ov = new FrameLayout(this);
        ov.setClickable(true);
        ov.setBackgroundColor(0x59000000);

        FrameLayout side = new FrameLayout(this);
        side.setBackgroundColor(0xFF111117);
        side.setElevation(px(24));
        side.setClipChildren(true);
        sidePages = side;
        sidePage = null;

        int w = px(SIDE_W);
        ov.addView(side, new FrameLayout.LayoutParams(w, MATCH, Gravity.RIGHT));
        pushOverlay(ov, from, () -> {
            // Closing (Back, Home) always drops any unsaved preview.
            aurora.setMode(savedPalette());
            aurora.setBrightness(savedBrightness());
            sidePages = null;
            sidePage = null;
            sideBack = null;
        }, false);
        side.setTranslationX(w);
        side.animate().translationX(0f).setInterpolator(EASE).setDuration(220).start();
        showMainPage(0, 0);
    }

    /** Swaps the side panel page: dir 1 slides forward, -1 back, 0 just cross-fades. */
    private void showSidePage(LinearLayout page, View focus, int dir) {
        if (sidePages == null) return;
        final View old = sidePage;
        sidePage = page;
        sidePages.addView(page, new FrameLayout.LayoutParams(MATCH, MATCH));
        int d = px(56) * dir;
        page.setAlpha(0f);
        page.setTranslationX(d);
        page.animate().alpha(1f).translationX(0f).setInterpolator(EASE).setDuration(220).start();
        if (old != null) {
            ((ViewGroup) old).setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            old.animate().alpha(0f).translationX(-d).setDuration(160).withEndAction(() -> {
                ViewGroup parent = (ViewGroup) old.getParent();
                if (parent != null) parent.removeView(old);
            }).start();
        }
        focus.requestFocus();
    }

    private LinearLayout sidePageLayout(String title) {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(px(40), px(84), px(40), px(40));
        TextView t = text(44, Color.WHITE, bold);
        t.setText(title);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(MATCH, WRAP);
        tl.leftMargin = px(20);
        tl.bottomMargin = px(28);
        page.addView(t, tl);
        return page;
    }

    private void showMainPage(int focusIndex, int dir) {
        sideBack = null;
        LinearLayout page = sidePageLayout(getString(R.string.settings));
        List<View> items = new ArrayList<>();
        items.add(option(getString(R.string.interface_title), new LineIcon(LineIcon.GRID, 0xE6FFFFFF),
                v -> showInterfacePage(savedRows() - 1, 1)));
        items.add(option(getString(R.string.background), new LineIcon(LineIcon.PALETTE, 0xE6FFFFFF),
                v -> showBackgroundPage(1)));
        items.add(option(getString(R.string.android_settings), new LineIcon(LineIcon.SLIDERS, 0xE6FFFFFF), v -> {
            popOverlay();
            openSettings(Settings.ACTION_SETTINGS);
        }));
        for (View item : items) page.addView(item, new LinearLayout.LayoutParams(MATCH, WRAP));
        showSidePage(page, items.get(Math.max(0, Math.min(focusIndex, items.size() - 1))), dir);
    }

    /**
     * Brightness slider plus palettes. Left/right on the slider and moving through palettes preview live;
     * OK saves what is on screen, Back restores the saved look. Both return to the main page.
     */
    private void showBackgroundPage(int dir) {
        String[] names = getResources().getStringArray(R.array.palette_names);
        int count = Math.min(names.length, AuroraView.paletteCount());
        final int saved = savedPalette();
        final float[] bright = {savedBrightness()};
        sideBack = () -> showMainPage(1, -1);

        LinearLayout page = sidePageLayout(getString(R.string.background));
        // Brightness first and focused: adjusting it never passes through other palettes.
        View brightness = slider(getString(R.string.brightness), bright, v -> {
            aurora.setBrightness(v);
            prefs().edit().putFloat(KEY_BRIGHTNESS, v).apply();
        }, () -> showMainPage(1, -1));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(MATCH, WRAP);
        sl.bottomMargin = px(12);
        page.addView(brightness, sl);

        final List<View> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final int m = i;
            GradientDrawable dot = new GradientDrawable(GradientDrawable.Orientation.TL_BR, AuroraView.previewColors(i));
            dot.setShape(GradientDrawable.OVAL);
            dot.setStroke(Math.max(1, px(2)), 0x33FFFFFF);
            final View option = option(names[i], dot, i == saved, true, v -> showMainPage(1, -1));
            option.setOnFocusChangeListener(chain(option.getOnFocusChangeListener(), (v, has) -> {
                if (!has) return;
                // Selecting a palette applies and saves it; the check follows.
                aurora.setMode(m);
                prefs().edit().putInt(KEY_PALETTE, m).apply();
                for (View r : rows) ((View) r.getTag()).setVisibility(r == option ? View.VISIBLE : View.GONE);
            }));
            rows.add(option);
            page.addView(option, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        showSidePage(page, brightness, dir);
    }

    /** Interface options: rows of apps and the continue-watching row. Applies immediately. */
    private void showInterfacePage(int focusIndex, int dir) {
        sideBack = () -> showMainPage(0, -1);
        LinearLayout page = sidePageLayout(getString(R.string.interface_title));
        List<View> items = new ArrayList<>();

        sideSection(page, R.string.app_rows, false);
        int rows = savedRows();
        int[] labels = {R.string.one_row, R.string.two_rows};
        for (int i = 0; i < 2; i++) {
            final int value = i + 1;
            final int index = i;
            View option = option(getString(labels[i]), null, rows == value, v -> {
                prefs().edit().putInt(KEY_ROWS, value).apply();
                fillFavorites(null);
                showInterfacePage(index, 0);
            });
            items.add(option);
            page.addView(option, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        sideSection(page, R.string.continue_watching, true);
        final boolean on = continueEnabled();
        View toggle = option(getString(R.string.show_on_home), null, on, v -> {
            boolean enable = !on;
            prefs().edit().putBoolean(KEY_CONTINUE, enable).apply();
            if (enable && !hasTvPermission() && Build.VERSION.SDK_INT >= 23) {
                requestPermissions(new String[] {TV_LISTINGS}, REQ_TV);
            }
            contSignature = null;
            refreshContinue();
            showInterfacePage(2, 0);
        });
        items.add(toggle);
        page.addView(toggle, new LinearLayout.LayoutParams(MATCH, WRAP));

        showSidePage(page, items.get(Math.max(0, Math.min(focusIndex, items.size() - 1))), dir);
    }

    private void sideSection(LinearLayout page, int text, boolean spaced) {
        TextView section = text(26, 0x99FFFFFF, medium);
        section.setText(text);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(MATCH, WRAP);
        hl.leftMargin = px(20);
        hl.topMargin = spaced ? px(28) : 0;
        hl.bottomMargin = px(8);
        page.addView(section, hl);
    }

    private LinearLayout panel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int p = px(24);
        panel.setPadding(p, px(28), p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(28));
        bg.setColor(0xFF17171F);
        bg.setStroke(Math.max(1, px(2)), 0x1FFFFFFF);
        panel.setBackground(bg);
        panel.setElevation(px(24));
        return panel;
    }

    private View option(String label, Drawable dot, View.OnClickListener click) {
        return option(label, dot, false, click);
    }

    private View option(String label, Drawable dot, boolean checked, View.OnClickListener click) {
        return option(label, dot, checked, checked, click);
    }

    /**
     * A focusable list row: optional colour dot, text, optional check mark. White background when focused.
     * With checkable, the check always exists (hidden unless checked) and is kept in the row's tag.
     */
    private View option(String label, final Drawable dot, boolean checked, boolean checkable, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(20), px(16), px(20), px(16));
        final GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(14));
        bg.setColor(Color.TRANSPARENT);
        row.setBackground(bg);
        if (dot != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(dot);
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(px(36), px(36));
            dl.rightMargin = px(20);
            row.addView(iv, dl);
        }
        final TextView t = text(30, 0xE6FFFFFF, medium);
        t.setText(label);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));
        final LineIcon check = checkable ? new LineIcon(LineIcon.CHECK, 0xE6FFFFFF) : null;
        if (check != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(check);
            iv.setVisibility(checked ? View.VISIBLE : View.GONE);
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(px(32), px(32));
            cl.leftMargin = px(16);
            row.addView(iv, cl);
            row.setTag(iv);
        }
        row.setFocusable(true);
        row.setOnClickListener(click);
        row.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : Color.TRANSPARENT);
            t.setTextColor(has ? 0xFF111118 : 0xE6FFFFFF);
            if (check != null) check.setColor(has ? 0xFF111118 : 0xE6FFFFFF);
            if (dot instanceof LineIcon) ((LineIcon) dot).setColor(has ? 0xFF111118 : 0xE6FFFFFF);
        });
        return row;
    }

    interface FloatListener {
        void onChange(float value);
    }

    /**
     * A remote-friendly slider: left/right change value[0] in 5% steps (5%..100%), OK runs onOk.
     * Highlighted with a soft background (not white) so the white bar stays visible.
     */
    private View slider(String label, final float[] value, final FloatListener onChange, final Runnable onOk) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(px(20), px(16), px(20), px(20));
        final GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(14));
        bg.setColor(Color.TRANSPARENT);
        box.setBackground(bg);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(30, 0xE6FFFFFF, medium);
        name.setText(label);
        top.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1f));
        final TextView pct = text(28, 0xB3FFFFFF, medium);
        top.addView(pct, new LinearLayout.LayoutParams(WRAP, WRAP));
        box.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        final LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable rest = new GradientDrawable();
        rest.setCornerRadius(px(5));
        rest.setColor(0x33FFFFFF);
        track.setBackground(rest);
        final View fill = new View(this);
        GradientDrawable fg = new GradientDrawable();
        fg.setCornerRadius(px(5));
        fg.setColor(Color.WHITE);
        fill.setBackground(fg);
        final View empty = new View(this);
        track.addView(fill, new LinearLayout.LayoutParams(0, MATCH, value[0]));
        track.addView(empty, new LinearLayout.LayoutParams(0, MATCH, 1f - value[0]));
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(MATCH, px(10));
        tl.topMargin = px(14);
        box.addView(track, tl);

        final Runnable refresh = () -> {
            pct.setText(String.format(Locale.getDefault(), "\u2039  %d%%  \u203A", Math.round(value[0] * 100)));
            ((LinearLayout.LayoutParams) fill.getLayoutParams()).weight = value[0];
            ((LinearLayout.LayoutParams) empty.getLayoutParams()).weight = 1f - value[0];
            track.requestLayout();
        };
        refresh.run();

        box.setFocusable(true);
        box.setContentDescription(label);
        box.setOnClickListener(v -> onOk.run());
        box.setOnFocusChangeListener((v, has) -> bg.setColor(has ? 0x26FFFFFF : Color.TRANSPARENT));
        box.setOnKeyListener((v, code, ev) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
            if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                float step = code == KeyEvent.KEYCODE_DPAD_RIGHT ? 0.05f : -0.05f;
                float next = Math.round((value[0] + step) * 20f) / 20f;
                value[0] = Math.max(AuroraView.MIN_BRIGHTNESS, Math.min(1f, next));
                refresh.run();
                onChange.onChange(value[0]);
            }
            return true; // keep focus on the slider
        });
        return box;
    }

    private static View.OnFocusChangeListener chain(final View.OnFocusChangeListener a, final View.OnFocusChangeListener b) {
        return (v, has) -> {
            if (a != null) a.onFocusChange(v, has);
            b.onFocusChange(v, has);
        };
    }

    private void pushOverlay(ViewGroup view, View returnFocus) {
        pushOverlay(view, returnFocus, null, false);
    }

    /**
     * Shows an overlay and blocks focus from reaching anything underneath it.
     * Full-screen overlays hide the home screen, so only the animated background shows behind them.
     */
    private void pushOverlay(ViewGroup view, View returnFocus, Runnable onClose, boolean hidesHome) {
        if (returnFocus == null) returnFocus = getCurrentFocus();
        topLayer().setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        if (hidesHome) home.setVisibility(View.INVISIBLE);
        root.addView(view, new FrameLayout.LayoutParams(MATCH, MATCH));
        view.setAlpha(0f);
        view.animate().alpha(1f).setDuration(160).start();
        overlays.push(new Overlay(view, returnFocus, onClose, hidesHome));
    }

    private boolean popOverlay() {
        Overlay o = overlays.poll();
        if (o == null) return false;
        root.removeView(o.view);
        if (o.hidesHome) home.setVisibility(View.VISIBLE);
        topLayer().setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        if (o.onClose != null) o.onClose.run();
        if (o.returnFocus != null && o.returnFocus.isAttachedToWindow()) o.returnFocus.requestFocus();
        else if (overlays.isEmpty()) focusFirst();
        return true;
    }

    private ViewGroup topLayer() {
        Overlay top = overlays.peek();
        return top != null ? top.view : home;
    }

    // ---------------------------------------------------------------- data

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private int savedRows() {
        return prefs().getInt(KEY_ROWS, 1) == 2 ? 2 : 1;
    }

    private float savedBrightness() {
        return prefs().getFloat(KEY_BRIGHTNESS, AuroraView.DEFAULT_BRIGHTNESS);
    }

    private int savedPalette() {
        return prefs().getInt(KEY_PALETTE, AuroraView.AUTO);
    }

    private List<String> favorites() {
        String saved = prefs().getString(KEY_FAVORITES, null);
        List<String> src = saved == null ? Arrays.asList(DEFAULT_FAVORITES)
                : saved.isEmpty() ? Collections.<String>emptyList() : Arrays.asList(saved.split(","));
        List<String> out = new ArrayList<>();
        for (String p : src) {
            if (!out.contains(p) && launchIntent(p) != null) out.add(p);
        }
        return out;
    }

    private void saveFavorites(List<String> favs) {
        prefs().edit().putString(KEY_FAVORITES, TextUtils.join(",", favs)).apply();
    }

    // ---------------------------------------------------------------- reorder mode

    /** Enters reorder mode: left/right move this app through the list, OK or Back finish. */
    private void startReorder(String pkg) {
        movingPkg = pkg;
        android.text.SpannableString t = new android.text.SpannableString(
                getString(R.string.apps) + "   " + getString(R.string.reorder_hint));
        int from = getString(R.string.apps).length();
        t.setSpan(new android.text.style.RelativeSizeSpan(0.8f), from, t.length(), 0);
        t.setSpan(new android.text.style.ForegroundColorSpan(0x99FFFFFF), from, t.length(), 0);
        appsTitle.setText(t);
        fillFavorites(pkg);
    }

    private void stopReorder() {
        if (movingPkg == null) return;
        String pkg = movingPkg;
        movingPkg = null;
        appsTitle.setText(R.string.apps);
        fillFavorites(pkg);
    }

    /** While reordering, the remote's arrows move the app instead of the focus. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (e.getAction() == KeyEvent.ACTION_UP && code == swallowKeyUp) {
            swallowKeyUp = 0;
            return true;
        }
        if (movingPkg != null) {
            boolean ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                    || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BACK;
            boolean arrow = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN;
            if (ok || arrow) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) {
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) move(movingPkg, -1);
                    else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) move(movingPkg, 1);
                    else if (ok && e.getRepeatCount() == 0) {
                        swallowKeyUp = code; // don't let the release open the app or go back
                        stopReorder();
                    }
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    /** Dark layer on the cover with a chevron on each edge (mostly inside), only where the app can still go. */
    private void decorateMoving(FrameLayout holder, FrameLayout card, String pkg) {
        View shade = new View(this);
        shade.setBackgroundColor(0x8C000000);
        card.addView(shade, new FrameLayout.LayoutParams(MATCH, MATCH));
        List<String> favs = favorites();
        int i = favs.indexOf(pkg);
        if (i > 0) holder.addView(chevron(LineIcon.CHEVRON_LEFT), chevronParams(Gravity.LEFT));
        if (i >= 0 && i < favs.size() - 1) holder.addView(chevron(LineIcon.CHEVRON_RIGHT), chevronParams(Gravity.RIGHT));
    }

    private View chevron(int kind) {
        ImageView v = new ImageView(this);
        v.setImageDrawable(new LineIcon(kind, 0xFF111118));
        int p = px(8);
        v.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xF2FFFFFF);
        v.setBackground(bg);
        v.setElevation(px(30)); // above the zoomed card
        return v;
    }

    private FrameLayout.LayoutParams chevronParams(int side) {
        int size = px(44);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.CENTER_VERTICAL | side);
        // The focused card is zoomed 10% (its edges move ~13 px out); sit ~10 px past that edge, the rest inside.
        int out = Math.round(px(CARD_W) * 0.05f) + px(10);
        if (side == Gravity.LEFT) lp.leftMargin = -out;
        else lp.rightMargin = -out;
        return lp;
    }

    private void move(String pkg, int delta) {
        List<String> favs = favorites();
        int i = favs.indexOf(pkg), j = i + delta;
        if (i < 0 || j < 0 || j >= favs.size()) return;
        Collections.swap(favs, i, j);
        saveFavorites(favs);
        fillFavorites(pkg);
    }

    /** Every launchable app (TV and phone style), sorted by name in the user's language. */
    private List<String> allApps() {
        PackageManager pm = getPackageManager();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String cat : new String[] {Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(cat), 0)) {
                set.add(r.activityInfo.packageName);
            }
        }
        set.remove(getPackageName());
        List<String> apps = new ArrayList<>(set);
        final Collator collator = Collator.getInstance();
        Collections.sort(apps, (a, b) -> collator.compare(label(a), label(b)));
        return apps;
    }

    private String label(String pkg) {
        String l = labels.get(pkg);
        if (l == null) {
            try {
                PackageManager pm = getPackageManager();
                l = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (Exception e) {
                l = pkg;
            }
            labels.put(pkg, l);
        }
        return l;
    }

    private Intent launchIntent(String pkg) {
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        return i != null ? i : pm.getLaunchIntentForPackage(pkg);
    }

    private void launch(String pkg) {
        Intent i = launchIntent(pkg);
        if (i == null) return;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); } catch (Exception ignored) { }
    }

    private void openSettings(String action) {
        try {
            startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (Exception ignored) { }
        }
    }

    /** The app's TV banner, drawn once at card size (centre-cropped), or null if it has none. */
    private Drawable banner(String pkg, int w, int h) {
        String key = pkg + "@" + w + "x" + h;
        if (art.containsKey(key)) return art.get(key);
        PackageManager pm = getPackageManager();
        Drawable d = null;
        try {
            Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i != null) d = pm.getActivityBanner(i);
        } catch (Exception ignored) { }
        if (d == null) {
            try { d = pm.getApplicationBanner(pkg); } catch (Exception ignored) { }
        }
        Drawable out = d == null ? null : fit(d, w, h);
        art.put(key, out);
        return out;
    }

    private Drawable icon(String pkg) {
        try { return getPackageManager().getApplicationIcon(pkg); }
        catch (Exception e) { return getPackageManager().getDefaultActivityIcon(); }
    }

    /** A dark card colour taken from the icon's average colour, for apps without a banner. */
    private static int tint(Drawable icon) {
        try {
            Bitmap b = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
            Rect saved = new Rect(icon.getBounds());
            icon.setBounds(0, 0, 24, 24);
            icon.draw(new Canvas(b));
            icon.setBounds(saved);
            long r = 0, g = 0, bl = 0, n = 0;
            for (int y = 0; y < 24; y++) {
                for (int x = 0; x < 24; x++) {
                    int c = b.getPixel(x, y);
                    if ((c >>> 24) < 160) continue;
                    r += (c >> 16) & 0xFF;
                    g += (c >> 8) & 0xFF;
                    bl += c & 0xFF;
                    n++;
                }
            }
            b.recycle();
            if (n == 0) return 0xFF24242E;
            float k = 0.45f;
            return Color.rgb(Math.round(r / n * k + 16 * (1 - k)), Math.round(g / n * k + 16 * (1 - k)),
                    Math.round(bl / n * k + 24 * (1 - k)));
        } catch (Throwable t) {
            return 0xFF24242E;
        }
    }

    // Draws a banner into a card-sized bitmap, centre-cropped. Some apps ship huge banners that old
    // Android versions refuse to draw, and this also saves memory. (Same approach as tv-detox, MIT.)
    private Drawable fit(Drawable d, int w, int h) {
        try {
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0) {
                iw = w;
                ih = h;
            }
            float s = Math.max((float) w / iw, (float) h / ih);
            int dw = Math.round(iw * s), dh = Math.round(ih * s);
            d.setBounds((w - dw) / 2, (h - dh) / 2, (w - dw) / 2 + dw, (h - dh) / 2 + dh);
            d.draw(new Canvas(b));
            return new BitmapDrawable(getResources(), b);
        } catch (Throwable t) {
            return d;
        }
    }

    // ---------------------------------------------------------------- clock & network

    private void updateClock() {
        Locale loc = Locale.getDefault();
        Date now = new Date();
        String time = DateFormat.getBestDateTimePattern(loc, DateFormat.is24HourFormat(this) ? "Hm" : "hm");
        clock.setText(new SimpleDateFormat(withoutAmPm(time), loc).format(now));
        String d = new SimpleDateFormat(DateFormat.getBestDateTimePattern(loc, "EEEEdMMMM"), loc).format(now);
        date.setText(d.isEmpty() ? d : d.substring(0, 1).toUpperCase(loc) + d.substring(1));
    }

    /** Removes the AM/PM field (unquoted 'a') from a date pattern: the big clock reads better without it. */
    private static String withoutAmPm(String pattern) {
        StringBuilder sb = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\'') quoted = !quoted;
            if (c == 'a' && !quoted) continue;
            sb.append(c);
        }
        return sb.toString().trim();
    }

    private void postNetwork() {
        runOnUiThread(this::refreshNetwork);
    }

    private void refreshNetwork() {
        int kind = LineIcon.WIFI_OFF, level = 0;
        try {
            Network n = connectivity.getActiveNetwork();
            NetworkCapabilities nc = n == null ? null : connectivity.getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                kind = LineIcon.ETHERNET;
            } else if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                kind = LineIcon.WIFI;
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                @SuppressWarnings("deprecation")
                int lvl = WifiManager.calculateSignalLevel(wm.getConnectionInfo().getRssi(), 4);
                level = Math.max(1, lvl);
            } else if (nc != null) {
                kind = LineIcon.WIFI;
                level = 3;
            }
        } catch (Exception ignored) { }
        netIcon.set(kind, level);
    }

    // ---------------------------------------------------------------- helpers

    private void focusFirst() {
        if (!overlays.isEmpty()) return;
        View first = firstFocusable(favRow);
        if (first != null) first.requestFocus();
    }

    private static View firstFocusable(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.isFocusable()) return c;
            if (c instanceof ViewGroup) {
                View f = firstFocusable((ViewGroup) c);
                if (f != null) return f;
            }
        }
        return null;
    }

    private void pop(View v, boolean focused, float s) {
        v.animate().scaleX(focused ? s : 1f).scaleY(focused ? s : 1f)
                .translationZ(focused ? px(18) : 0f).setInterpolator(EASE).setDuration(180).start();
    }

    /** Soft drop shadow so text stays readable on any background colour. */
    private void shadow(TextView t, int blur) {
        t.setShadowLayer(px(blur), 0, px(Math.max(2, blur / 6)), 0x8C000000);
    }

    /** Section heading ("Apps", "Continue watching"): same style everywhere. */
    private TextView sectionTitle(int text) {
        TextView t = text(30, 0xD9FFFFFF, medium);
        t.setText(text);
        shadow(t, 10);
        return t;
    }

    private TextView text(int size, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        t.setTextColor(color);
        t.setTypeface(tf);
        return t;
    }

    private int px(int v) {
        return Math.round(v * scale);
    }

    private static FrameLayout.LayoutParams at(int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x;
        lp.topMargin = y;
        return lp;
    }
}
