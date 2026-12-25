package com.android.quickstep;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import com.android.quickstep.OverviewRuntime.TaskEntry;
import com.sec.android.app.launcher.R;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optimized 60fps Recents carousel.
 * Preserves the exact One UI card layout, light/dark themes, and English strings.
 */
public class RecentsActivity extends Activity {
    private static final String TAG = "SCROverview";
    private static final String EXTRA_TOGGLE = "toggle";

    private static final int PORTRAIT_CARD_WIDTH_DP = 264;
    private static final int CARD_GAP_DP = 16;
    private static final int CARD_ELEVATION_DP = 6;
    private static final int CARD_RADIUS_DP = 20;
    private static final long SNAPSHOT_RETRY_DELAY_MS = 220L;
    private static final long LOADING_FLASH_DELAY_MS = 120L;
    private static final long DISMISS_DURATION_MS = 150L;
    private static final long SETTLE_DURATION_MS = 150L;

    private static final PathInterpolator SETTLE_INTERPOLATOR =
            new PathInterpolator(0.22f, 0.61f, 0.36f, 1.0f);
    private static final PathInterpolator DISMISS_INTERPOLATOR =
            new PathInterpolator(0.2f, 0.61f, 0.61f, 1.0f);
    private static final DecelerateInterpolator SNAP_INTERPOLATOR =
            new DecelerateInterpolator(1.6f);

    private static final Object VISIBLE_INSTANCE_LOCK = new Object();
    private static WeakReference<RecentsActivity> visibleInstance = new WeakReference<>(null);

    private OverviewRuntime runtime;
    private boolean nightMode;
    private float density;
    private int cardWidthPx;
    private int cardGapPx;
    private int stridePx;
    private int cardRadiusPx;
    private int cardElevationPx;
    private int dismissDistThresholdPx;
    private int dismissOffscreenPx;
    private int swipeFadeRangePx;
    private int dp1, dp2, dp3, dp4, dp5, dp6, dp8, dp10, dp12, dp16, dp22, dp24, dp38, dp40, dp44, dp46, dp48, dp52, dp62, dp68, dp70, dp132;

    private FrameLayout rootLayout;
    private View scrimView;
    private LinearLayout contentColumn;
    private LinearLayout searchBarInner;
    private EditText searchInput;
    private TextView moreButton;
    private SnapScrollView carousel;
    private LinearLayout cardTrack;
    private TextView closeAllButton;
    private TextView emptyView;

    private final AtomicInteger renderGeneration = new AtomicInteger(0);
    private final List<TaskEntry> taskEntries = new ArrayList<>();
    private final Runnable showLoadingRunnable = this::showLoadingStateIfEmpty;

    private volatile boolean openingTask;
    private boolean resumed;
    private int lastSnapshotCenterPage = -1;
    private String currentQuery = "";
    private boolean layoutBuilt;
    private int lastOrientation = Configuration.ORIENTATION_UNDEFINED;

    public static boolean isCurrentlyVisible() {
        synchronized (VISIBLE_INSTANCE_LOCK) {
            RecentsActivity inst = visibleInstance.get();
            return inst != null && !inst.isFinishing() && !inst.isDestroyed();
        }
    }

    private static RecentsActivity currentVisibleInstance() {
        synchronized (VISIBLE_INSTANCE_LOCK) {
            return visibleInstance.get();
        }
    }

    public static void show(Context context) {
        Intent intent = new Intent(context, RecentsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        context.startActivity(intent);
    }

    public static void toggle(Context context) {
        RecentsActivity inst = currentVisibleInstance();
        if (inst != null && !inst.isFinishing() && !inst.isDestroyed()) {
            inst.runOnUiThread(inst::finishWithoutAnimation);
            return;
        }
        Intent intent = new Intent(context, RecentsActivity.class);
        intent.putExtra(EXTRA_TOGGLE, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        context.startActivity(intent);
    }

    public static void hide() {
        RecentsActivity inst = currentVisibleInstance();
        if (inst != null && !inst.isFinishing() && !inst.isDestroyed()) {
            inst.runOnUiThread(inst::finishWithoutAnimation);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        runtime = OverviewRuntime.get(this);
        Configuration cfg = getResources().getConfiguration();
        nightMode = (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        lastOrientation = cfg.orientation;
        cacheMetrics(cfg);
        configureWindow();
        buildLayoutOnce();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openingTask = false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        openingTask = false;
        markVisible();
        overridePendingTransition(0, 0);
        refreshTasks();
    }

    @Override
    protected void onPause() {
        resumed = false;
        clearVisible();
        renderGeneration.incrementAndGet();
        runtime.cancelPendingSnapshots();
        if (rootLayout != null) {
            rootLayout.removeCallbacks(showLoadingRunnable);
        }
        if (carousel != null) {
            carousel.stopMotion();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        clearVisible();
        renderGeneration.incrementAndGet();
        runtime.cancelPendingSnapshots();
        if (rootLayout != null) {
            rootLayout.removeCallbacks(showLoadingRunnable);
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        finishWithoutAnimation();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applySystemBarAppearance();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean newNight = (newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        boolean orientationChanged = newConfig.orientation != lastOrientation;
        lastOrientation = newConfig.orientation;
        if (newNight != nightMode || orientationChanged) {
            nightMode = newNight;
            cacheMetrics(newConfig);
            configureWindow();
            buildLayoutOnce();
            if (resumed) {
                refreshTasks();
            }
        }
    }

    private void cacheMetrics(Configuration cfg) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        density = dm.density;
        dp1 = dpCalc(1);
        dp2 = dpCalc(2);
        dp3 = dpCalc(3);
        dp4 = dpCalc(4);
        dp5 = dpCalc(5);
        dp6 = dpCalc(6);
        dp8 = dpCalc(8);
        dp10 = dpCalc(10);
        dp12 = dpCalc(12);
        dp16 = dpCalc(16);
        dp22 = dpCalc(22);
        dp24 = dpCalc(24);
        dp38 = dpCalc(38);
        dp40 = dpCalc(40);
        dp44 = dpCalc(44);
        dp46 = dpCalc(46);
        dp48 = dpCalc(48);
        dp52 = dpCalc(52);
        dp62 = dpCalc(62);
        dp68 = dpCalc(68);
        dp70 = dpCalc(70);
        dp132 = dpCalc(132);

        if (cfg.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            // Keep cards proportional in landscape on SCR01's 1480x720 display
            int targetW = Math.min(dpCalc(264), Math.round(dm.widthPixels * 0.34f));
            cardWidthPx = Math.max(dpCalc(180), targetW);
        } else {
            cardWidthPx = dpCalc(PORTRAIT_CARD_WIDTH_DP);
        }
        cardGapPx = dpCalc(CARD_GAP_DP);
        stridePx = cardWidthPx + cardGapPx;
        cardRadiusPx = dpCalc(CARD_RADIUS_DP);
        cardElevationPx = dpCalc(CARD_ELEVATION_DP);
        dismissDistThresholdPx = dpCalc(92);
        dismissOffscreenPx = dpCalc(520);
        swipeFadeRangePx = Math.max(1, dpCalc(420));
    }

    private int dpCalc(int value) {
        return Math.round(value * density);
    }

    private void markVisible() {
        synchronized (VISIBLE_INSTANCE_LOCK) {
            visibleInstance = new WeakReference<>(this);
        }
    }

    private void clearVisible() {
        synchronized (VISIBLE_INSTANCE_LOCK) {
            if (visibleInstance.get() == this) {
                visibleInstance.clear();
            }
        }
    }

    private void configureWindow() {
        Window window = getWindow();
        window.setBackgroundDrawable(createOverviewBackground());
        int barColor = nightMode ? Color.rgb(24, 24, 28) : Color.rgb(231, 229, 231);
        window.setStatusBarColor(barColor);
        window.setNavigationBarColor(barColor);
        window.setNavigationBarDividerColor(barColor);
        applySystemBarAppearance();
    }

    @SuppressWarnings("deprecation")
    private void applySystemBarAppearance() {
        View decor = getWindow().getDecorView();
        int vis = decor.getSystemUiVisibility();
        int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(nightMode ? (vis & ~lightFlags) : (vis | lightFlags));
        WindowInsetsController controller = decor.getWindowInsetsController();
        if (controller != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(nightMode ? 0 : mask, mask);
        }
    }

    private void buildLayoutOnce() {
        rootLayout = new FrameLayout(this);
        rootLayout.setBackground(createOverviewBackground());

        scrimView = new View(this);
        scrimView.setBackgroundColor(nightMode
                ? Color.argb(42, 0, 0, 0)
                : Color.argb(74, 255, 255, 255));
        rootLayout.addView(scrimView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        contentColumn.setFocusableInTouchMode(true);
        rootLayout.addView(contentColumn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        contentColumn.addView(createSearchBar(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp62));

        carousel = new SnapScrollView(this);
        carousel.setHorizontalScrollBarEnabled(false);
        carousel.setOverScrollMode(View.OVER_SCROLL_NEVER);
        carousel.setFillViewport(true);
        carousel.setClipToPadding(false);
        carousel.configure(stridePx, this::updateCardDepth);

        cardTrack = new LinearLayout(this);
        cardTrack.setOrientation(LinearLayout.HORIZONTAL);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int sidePad = Math.max(dp22, (dm.widthPixels - cardWidthPx) / 2);
        int endPad = Math.max(dp22, sidePad - cardGapPx);
        cardTrack.setPadding(sidePad, 0, endPad, 0);
        carousel.addView(cardTrack, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT));

        contentColumn.addView(carousel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        FrameLayout footer = new FrameLayout(this);
        closeAllButton = createCloseAllButton();
        FrameLayout.LayoutParams btnParams = new FrameLayout.LayoutParams(
                dp132, dp48, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        btnParams.topMargin = dp5;
        footer.addView(closeAllButton, btnParams);
        contentColumn.addView(footer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp70));

        setContentView(rootLayout);
        contentColumn.requestFocus();
        layoutBuilt = true;
    }

    private void refreshTasks() {
        if (!layoutBuilt || isFinishing() || isDestroyed()) {
            return;
        }
        final int gen = renderGeneration.incrementAndGet();
        lastSnapshotCenterPage = -1;
        rootLayout.removeCallbacks(showLoadingRunnable);

        if (searchInput != null && !TextUtils.isEmpty(searchInput.getText())) {
            searchInput.setText("");
        }
        currentQuery = "";
        closeAllButton.setAlpha(1.0f);

        // Frame 0: show cached task list immediately (zero flash!).
        List<TaskEntry> cached = runtime.getLastLoadedTasks();
        if (!cached.isEmpty()) {
            applyTaskList(cached, gen, false);
        } else {
            rootLayout.postDelayed(showLoadingRunnable, LOADING_FLASH_DELAY_MS);
        }

        // Consume speculative prefetch from TouchInteractionService or fetch fresh list.
        CompletableFuture<List<TaskEntry>> future = runtime.consumeOrLoadRecentTasks();
        future.whenComplete((tasks, error) -> runOnUiThread(() -> {
            rootLayout.removeCallbacks(showLoadingRunnable);
            if (gen != renderGeneration.get() || isFinishing() || isDestroyed()) {
                return;
            }
            if (error != null || tasks == null) {
                Log.e(TAG, "Unable to load recent tasks", error);
                if (taskEntries.isEmpty()) {
                    showUnavailableState();
                }
                return;
            }
            applyTaskList(tasks, gen, true);
        }));
    }

    private void applyTaskList(List<TaskEntry> fresh, int gen, boolean refreshTopSnapshot) {
        if (sameTaskOrder(taskEntries, fresh) && cardTrack.getChildCount() > 0 && emptyView == null) {
            // Fast path: reuse existing card views without relayout!
            if (refreshTopSnapshot && !fresh.isEmpty()) {
                TaskPage first = firstVisibleTaskPage();
                if (first != null) {
                    loadSnapshotAsync(first, gen, true);
                }
            }
            updateCloseAllState();
            return;
        }

        taskEntries.clear();
        taskEntries.addAll(fresh);
        populateCards(fresh, gen, refreshTopSnapshot);
    }

    private static boolean sameTaskOrder(List<TaskEntry> a, List<TaskEntry> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).task.taskId != b.get(i).task.taskId) {
                return false;
            }
        }
        return true;
    }

    private TaskPage firstVisibleTaskPage() {
        for (int i = 0; i < cardTrack.getChildCount(); i++) {
            View child = cardTrack.getChildAt(i);
            if (child instanceof TaskPage && child.getVisibility() == View.VISIBLE) {
                return (TaskPage) child;
            }
        }
        return null;
    }

    private void populateCards(List<TaskEntry> entries, int gen, boolean refreshTopSnapshot) {
        cardTrack.removeAllViews();
        emptyView = null;
        lastSnapshotCenterPage = -1;

        for (TaskEntry entry : entries) {
            TaskPage page = createTaskPage(entry);
            cardTrack.addView(page, new LinearLayout.LayoutParams(
                    stridePx, LinearLayout.LayoutParams.MATCH_PARENT));
            // Bind cached snapshot synchronously for instant frame-0 previews!
            Bitmap cachedSnap = runtime.getCachedSnapshot(entry.task.taskId);
            if (cachedSnap != null && !cachedSnap.isRecycled()) {
                bindSnapshotBitmap(page, cachedSnap);
            }
        }

        updateCloseAllState();
        updateEmptyState();

        carousel.post(() -> {
            if (gen != renderGeneration.get() || isFinishing() || isDestroyed()) {
                return;
            }
            carousel.scrollTo(0, 0);
            updateCardDepth(0);
            if (refreshTopSnapshot && !entries.isEmpty()) {
                TaskPage first = firstVisibleTaskPage();
                if (first != null) {
                    loadSnapshotAsync(first, gen, true);
                }
            }
        });
    }

    private void updateCloseAllState() {
        boolean hasTasks = !taskEntries.isEmpty();
        closeAllButton.setEnabled(hasTasks);
        closeAllButton.setAlpha(hasTasks ? 1.0f : 0.38f);
    }

    private void showLoadingStateIfEmpty() {
        if (!resumed || isFinishing() || isDestroyed() || !taskEntries.isEmpty()) {
            return;
        }
        cardTrack.removeAllViews();
        emptyView = createEmptyView(R.string.loading_recent_apps);
        cardTrack.addView(emptyView, new LinearLayout.LayoutParams(
                cardWidthPx, LinearLayout.LayoutParams.MATCH_PARENT));
        closeAllButton.setEnabled(false);
        closeAllButton.setAlpha(0.38f);
    }

    private void showUnavailableState() {
        cardTrack.removeAllViews();
        emptyView = createEmptyView(R.string.recents_unavailable);
        cardTrack.addView(emptyView, new LinearLayout.LayoutParams(
                cardWidthPx, LinearLayout.LayoutParams.MATCH_PARENT));
        closeAllButton.setEnabled(false);
        closeAllButton.setAlpha(0.38f);
    }

    private void updateEmptyState() {
        int visibleCount = 0;
        for (int i = 0; i < cardTrack.getChildCount(); i++) {
            View child = cardTrack.getChildAt(i);
            if (child instanceof TaskPage && child.getVisibility() == View.VISIBLE) {
                visibleCount++;
            }
        }
        if (visibleCount == 0) {
            if (emptyView == null) {
                emptyView = createEmptyView(taskEntries.isEmpty()
                        ? R.string.no_recent_apps
                        : R.string.no_search_results);
                cardTrack.addView(emptyView, new LinearLayout.LayoutParams(
                        cardWidthPx, LinearLayout.LayoutParams.MATCH_PARENT));
            } else {
                emptyView.setText(taskEntries.isEmpty()
                        ? R.string.no_recent_apps
                        : R.string.no_search_results);
                emptyView.setVisibility(View.VISIBLE);
            }
        } else if (emptyView != null) {
            cardTrack.removeView(emptyView);
            emptyView = null;
        }
    }

    private GradientDrawable createOverviewBackground() {
        int top = nightMode ? Color.rgb(33, 33, 38) : Color.rgb(238, 236, 238);
        int bottom = nightMode ? Color.rgb(20, 20, 24) : Color.rgb(220, 219, 222);
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
    }

    private GradientDrawable rounded(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private int primaryTextColor() {
        return nightMode ? Color.rgb(245, 245, 248) : Color.rgb(35, 35, 38);
    }

    private int secondaryTextColor() {
        return nightMode ? Color.rgb(178, 178, 186) : Color.rgb(104, 104, 111);
    }

    private TextView createEmptyView(int textRes) {
        TextView tv = new TextView(this);
        tv.setText(textRes);
        tv.setTextColor(secondaryTextColor());
        tv.setTextSize(16f);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private View createSearchBar() {
        LinearLayout outer = new LinearLayout(this);
        outer.setGravity(Gravity.CENTER);
        outer.setPadding(dp24, dp8, dp24, dp8);

        searchBarInner = new LinearLayout(this);
        searchBarInner.setGravity(Gravity.CENTER_VERTICAL);
        searchBarInner.setPadding(dp16, 0, dp8, 0);
        int bg = nightMode ? Color.argb(235, 43, 43, 48) : Color.argb(216, 249, 249, 250);
        searchBarInner.setBackground(rounded(bg, dp24));
        outer.addView(searchBarInner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp46));

        SearchIconView icon = new SearchIconView(this, secondaryTextColor(), density);
        searchBarInner.addView(icon, new LinearLayout.LayoutParams(dp22, dp22));

        searchInput = new EditText(this);
        searchInput.setSingleLine(true);
        searchInput.setTextSize(16f);
        searchInput.setTextColor(primaryTextColor());
        searchInput.setHintTextColor(secondaryTextColor());
        searchInput.setHint(R.string.search_recent_apps);
        searchInput.setBackgroundColor(Color.TRANSPARENT);
        searchInput.setPadding(dp12, 0, dp8, 0);
        searchBarInner.addView(searchInput, new LinearLayout.LayoutParams(0, dp46, 1.0f));

        moreButton = new TextView(this);
        moreButton.setText("\u22ee");
        moreButton.setGravity(Gravity.CENTER);
        moreButton.setTextSize(22f);
        moreButton.setTextColor(secondaryTextColor());
        moreButton.setContentDescription(getString(R.string.more_options));
        moreButton.setOnClickListener(this::showOverviewMenu);
        searchBarInner.addView(moreButton, new LinearLayout.LayoutParams(dp40, dp44));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                filterCards(s == null ? "" : s.toString());
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        return outer;
    }

    private TextView createCloseAllButton() {
        TextView btn = new TextView(this);
        btn.setText(R.string.close_all);
        btn.setTextColor(primaryTextColor());
        btn.setTextSize(14f);
        btn.setGravity(Gravity.CENTER);
        int bg = nightMode ? Color.argb(232, 63, 63, 69) : Color.argb(215, 205, 209, 209);
        btn.setBackground(rounded(bg, dp24));
        btn.setElevation(dp2);
        btn.setOnClickListener(v -> closeAllTasks());
        return btn;
    }

    private TaskPage createTaskPage(TaskEntry entry) {
        TaskPage page = new TaskPage(this, entry);
        page.setPadding(0, dp16, cardGapPx, dp12);

        LinearLayout cardColumn = new LinearLayout(this);
        cardColumn.setOrientation(LinearLayout.VERTICAL);
        cardColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        page.addView(cardColumn, new FrameLayout.LayoutParams(
                cardWidthPx, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER);
        header.setPadding(dp8, 0, dp8, dp8);
        cardColumn.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp52));

        ImageView iconView = new ImageView(this);
        iconView.setImageDrawable(entry.icon);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iconView.setContentDescription(entry.label);
        iconView.setOnClickListener(v -> showTaskMenu(v, entry));
        header.addView(iconView, new LinearLayout.LayoutParams(dp38, dp38));

        TextView labelView = new TextView(this);
        labelView.setText(entry.label);
        labelView.setTextColor(primaryTextColor());
        labelView.setTextSize(14f);
        labelView.setSingleLine(true);
        labelView.setEllipsize(TextUtils.TruncateAt.END);
        labelView.setPadding(dp10, 0, 0, 0);
        header.addView(labelView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp40));

        FrameLayout cardFrame = new FrameLayout(this);
        cardFrame.setClipToOutline(true);
        cardFrame.setOutlineProvider(new RoundedOutlineProvider(cardRadiusPx));
        // Static elevation once — never mutate translationZ during scroll!
        cardFrame.setElevation(cardElevationPx);
        cardFrame.setBackground(rounded(entry.backgroundColor, cardRadiusPx));
        cardColumn.addView(cardFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        preview.setBackgroundColor(entry.backgroundColor);
        preview.setContentDescription(entry.label);
        cardFrame.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        ImageView placeholder = new ImageView(this);
        placeholder.setImageDrawable(entry.icon);
        placeholder.setAlpha(0.25f);
        placeholder.setScaleType(ImageView.ScaleType.FIT_CENTER);
        placeholder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        cardFrame.addView(placeholder, new FrameLayout.LayoutParams(dp68, dp68, Gravity.CENTER));

        page.preview = preview;
        page.snapshotPlaceholder = placeholder;
        page.swipeTarget = cardColumn;
        page.setContentDescription(entry.label);
        page.installGestureHandler();
        return page;
    }

    /**
     * RenderThread-friendly depth transform:
     *  - NO setTranslationZ() (avoids shadow re-rasterization per frame)
     *  - NO setAlpha() on FrameLayout (avoids offscreen saveLayer per card per frame)
     *  - Pure GPU matrix scaleX/scaleY only on cards near the viewport
     *  - Snapshot loading gated by center page index change (not every pixel)
     */
    private void updateCardDepth(int scrollX) {
        if (cardTrack == null || carousel == null) {
            return;
        }
        int viewW = carousel.getWidth();
        if (viewW <= 0) {
            return;
        }
        float centerX = scrollX + viewW * 0.5f;
        int minVisible = scrollX - stridePx;
        int maxVisible = scrollX + viewW + stridePx;
        int childCount = cardTrack.getChildCount();

        for (int i = 0; i < childCount; i++) {
            View child = cardTrack.getChildAt(i);
            if (!(child instanceof TaskPage) || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            int left = child.getLeft();
            int width = child.getWidth();
            if (left + width < minVisible || left > maxVisible) {
                continue;
            }
            float cardCenter = left + width * 0.5f;
            float dist = Math.abs(cardCenter - centerX) / Math.max(1f, width);
            if (dist > 1f) {
                dist = 1f;
            }
            float scale = 1.0f - 0.055f * dist;
            child.setScaleX(scale);
            child.setScaleY(scale);
        }

        int centerPage = stridePx > 0 ? Math.round(scrollX / (float) stridePx) : 0;
        if (centerPage != lastSnapshotCenterPage) {
            lastSnapshotCenterPage = centerPage;
            updateVisibleSnapshots(scrollX, renderGeneration.get());
        }
    }

    private void updateVisibleSnapshots(int scrollX, int gen) {
        if (cardTrack == null || carousel == null || gen != renderGeneration.get()) {
            return;
        }
        int viewW = carousel.getWidth();
        if (viewW <= 0) {
            return;
        }
        int preloadMargin = stridePx * 2;
        int rangeStart = scrollX - preloadMargin;
        int rangeEnd = scrollX + viewW + preloadMargin;

        int childCount = cardTrack.getChildCount();
        for (int i = 0; i < childCount; i++) {
            View child = cardTrack.getChildAt(i);
            if (!(child instanceof TaskPage)) {
                continue;
            }
            TaskPage page = (TaskPage) child;
            boolean inRange = page.getVisibility() == View.VISIBLE
                    && page.getRight() >= rangeStart
                    && page.getLeft() <= rangeEnd;
            if (inRange) {
                page.snapshotWanted = true;
                if (!page.snapshotLoaded && !page.snapshotRequested) {
                    Bitmap cached = runtime.getCachedSnapshot(page.entry.task.taskId);
                    if (cached != null && !cached.isRecycled()) {
                        bindSnapshotBitmap(page, cached);
                    } else {
                        loadSnapshotAsync(page, gen, false);
                    }
                }
            } else {
                // Cancel pending request when scrolled far away, but keep bitmap in LruCache!
                cancelSnapshotRequest(page);
            }
        }
    }

    private void loadSnapshotAsync(TaskPage page, int gen, boolean forceRefresh) {
        if (!forceRefresh && page.snapshotRequested) {
            return;
        }
        page.snapshotWanted = true;
        page.snapshotRequested = true;
        final int token = ++page.snapshotRequestToken;
        if (page.snapshotRetry != null) {
            page.preview.removeCallbacks(page.snapshotRetry);
            page.snapshotRetry = null;
        }
        loadSnapshotAttempt(page, gen, token, 0);
    }

    private void loadSnapshotAttempt(TaskPage page, int gen, int token, int attempt) {
        if (!snapshotRequestIsCurrent(page, gen, token)) {
            return;
        }
        final int taskId = page.entry.task.taskId;
        boolean submitted = runtime.submitSnapshot(() -> {
            if (Thread.currentThread().isInterrupted() || gen != renderGeneration.get()) {
                return;
            }
            Bitmap bitmap = runtime.getTaskBridge().loadTaskSnapshot(taskId);
            if (bitmap != null) {
                runtime.putCachedSnapshot(taskId, bitmap);
            }
            runOnUiThread(() -> {
                if (!snapshotRequestIsCurrent(page, gen, token)) {
                    return;
                }
                if (bitmap != null) {
                    bindSnapshotBitmap(page, bitmap);
                    page.snapshotRequested = false;
                    page.snapshotRetry = null;
                    // CRITICAL FIX: return immediately on success — no 520ms double-fetch!
                    return;
                }
                if (attempt == 0) {
                    page.snapshotRetry = () -> loadSnapshotAttempt(page, gen, token, 1);
                    page.preview.postDelayed(page.snapshotRetry, 180L);
                } else if (attempt == 1) {
                    page.snapshotRetry = () -> loadSnapshotAttempt(page, gen, token, 2);
                    page.preview.postDelayed(page.snapshotRetry, 350L);
                } else {
                    page.snapshotRequested = false;
                    page.snapshotRetry = null;
                }
            });
        });
        if (!submitted) {
            page.snapshotRequested = false;
        }
    }

    private void bindSnapshotBitmap(TaskPage page, Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return;
        }
        ImageView preview = page.preview;
        int vw = preview.getWidth();
        int vh = preview.getHeight();
        ImageView.ScaleType desired = (vw > 0 && vh > 0
                && RecentsMath.shouldFitCenter(bitmap.getWidth(), bitmap.getHeight(), vw, vh))
                ? ImageView.ScaleType.FIT_CENTER
                : ImageView.ScaleType.CENTER_CROP;
        if (preview.getScaleType() != desired) {
            preview.setScaleType(desired);
        }
        preview.setImageBitmap(bitmap);
        page.snapshotLoaded = true;
        if (page.snapshotPlaceholder != null && page.snapshotPlaceholder.getVisibility() != View.GONE) {
            page.snapshotPlaceholder.setVisibility(View.GONE);
        }
    }

    private void cancelSnapshotRequest(TaskPage page) {
        page.snapshotWanted = false;
        page.snapshotRequested = false;
        page.snapshotRequestToken++;
        if (page.snapshotRetry != null) {
            page.preview.removeCallbacks(page.snapshotRetry);
            page.snapshotRetry = null;
        }
    }

    private boolean snapshotRequestIsCurrent(TaskPage page, int gen, int token) {
        return gen == renderGeneration.get()
                && !isFinishing()
                && !isDestroyed()
                && page.snapshotWanted
                && page.snapshotRequestToken == token
                && page.isAttachedToWindow();
    }

    private void filterCards(String query) {
        String lower = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        currentQuery = lower;
        int count = cardTrack.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = cardTrack.getChildAt(i);
            if (!(child instanceof TaskPage)) {
                continue;
            }
            TaskPage page = (TaskPage) child;
            boolean match = RecentsMath.matchesQuery(
                    page.entry.label, page.entry.component.getPackageName(), lower);
            page.setVisibility(match ? View.VISIBLE : View.GONE);
            if (!match) {
                cancelSnapshotRequest(page);
            }
        }
        updateEmptyState();
        lastSnapshotCenterPage = -1;
        carousel.post(() -> {
            carousel.scrollTo(0, 0);
            updateCardDepth(0);
        });
    }

    private void openTask(TaskEntry entry) {
        if (openingTask || isFinishing() || isDestroyed()) {
            return;
        }
        openingTask = true;
        runtime.cancelPendingSnapshots();
        boolean submitted = runtime.submitCommand(() -> {
            boolean ok = runtime.getTaskBridge().startActivityFromRecents(entry.task.taskId);
            if (!ok) {
                try {
                    runtime.getActivityManager().moveTaskToFront(entry.task.taskId, 0);
                    ok = true;
                } catch (Throwable t) {
                    Log.w(TAG, "moveTaskToFront failed for " + entry.task.taskId, t);
                }
            }
            final boolean started = ok;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (started) {
                    overridePendingTransition(0, 0);
                } else {
                    openingTask = false;
                    openTaskFallback(entry);
                }
            });
        });
        if (!submitted) {
            openingTask = false;
            openTaskFallback(entry);
        }
    }

    private void openTaskFallback(TaskEntry entry) {
        try {
            Intent intent = new Intent(entry.baseIntent);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(intent);
            overridePendingTransition(0, 0);
        } catch (Throwable t) {
            Log.e(TAG, "Unable to open recent task " + entry.task.taskId, t);
            Toast.makeText(this, R.string.unable_to_open, Toast.LENGTH_SHORT).show();
        }
    }

    private void dismissTask(final TaskPage page) {
        if (page.dismissing) {
            return;
        }
        page.dismissing = true;
        final int gen = renderGeneration.get();
        final int taskId = page.entry.task.taskId;
        cancelSnapshotRequest(page);
        runtime.removeCachedTask(taskId);

        // Fire removeTask to broker IMMEDIATELY in parallel with the swipe animation!
        final CompletableFuture<Boolean> removeFuture = new CompletableFuture<>();
        if (!runtime.submitCommand(() ->
                removeFuture.complete(runtime.getTaskBridge().removeTask(taskId)))) {
            removeFuture.complete(Boolean.FALSE);
        }

        int travel = -Math.max(page.getHeight(), dismissOffscreenPx);
        page.swipeTarget.animate()
                .translationY(travel)
                .alpha(0f)
                .scaleX(0.96f)
                .scaleY(0.96f)
                .setDuration(DISMISS_DURATION_MS)
                .setInterpolator(DISMISS_INTERPOLATOR)
                .withLayer()
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        removeFuture.whenComplete((ok, err) -> runOnUiThread(() -> {
                            if (gen != renderGeneration.get() || isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (Boolean.TRUE.equals(ok)) {
                                if (page.getParent() == cardTrack) {
                                    taskEntries.remove(page.entry);
                                    cardTrack.removeView(page);
                                    updateCloseAllState();
                                    updateEmptyState();
                                    lastSnapshotCenterPage = -1;
                                    carousel.post(carousel::snapToNearest);
                                }
                            } else {
                                page.dismissing = false;
                                page.swipeTarget.animate()
                                        .translationY(0f)
                                        .alpha(1f)
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(SETTLE_DURATION_MS)
                                        .setInterpolator(SETTLE_INTERPOLATOR)
                                        .setListener(null)
                                        .start();
                                Toast.makeText(RecentsActivity.this,
                                        R.string.unable_to_close, Toast.LENGTH_SHORT).show();
                            }
                        }));
                    }
                })
                .start();
    }

    private void closeAllTasks() {
        closeAllButton.setEnabled(false);
        closeAllButton.animate().alpha(0.55f).setDuration(100L).start();
        runtime.cancelPendingSnapshots();

        int childCount = cardTrack.getChildCount();
        int travel = -dpCalc(220);
        for (int i = 0; i < childCount; i++) {
            View child = cardTrack.getChildAt(i);
            child.animate()
                    .translationY(travel)
                    .alpha(0f)
                    .setStartDelay(Math.min(i, 4) * 16L)
                    .setDuration(150L)
                    .withLayer()
                    .start();
        }

        final int gen = renderGeneration.get();
        final List<TaskEntry> snapshot = new ArrayList<>(taskEntries);
        runtime.clearCachedTasks();

        boolean submitted = runtime.submitCommand(() -> {
            boolean ok = runtime.getTaskBridge().removeAllVisibleRecentTasks();
            if (!ok) {
                for (TaskEntry e : snapshot) {
                    runtime.getTaskBridge().removeTask(e.task.taskId);
                }
            }
            runOnUiThread(() -> {
                if (gen != renderGeneration.get() || isFinishing() || isDestroyed()) {
                    return;
                }
                if (ok) {
                    goHome();
                } else {
                    Toast.makeText(RecentsActivity.this,
                            R.string.unable_to_close_all, Toast.LENGTH_SHORT).show();
                    refreshTasks();
                }
            });
        });
        if (!submitted) {
            closeAllButton.setEnabled(true);
            closeAllButton.animate().alpha(1.0f).setDuration(100L).start();
        }
    }

    private void goHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(home);
            overridePendingTransition(0, 0);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to return Home", t);
        }
        finishWithoutAnimation();
    }

    private void finishWithoutAnimation() {
        finish();
        overridePendingTransition(0, 0);
    }

    private void showTaskMenu(View anchor, TaskEntry entry) {
        PopupMenu popup = new PopupMenu(this, anchor);
        popup.getMenu().add(R.string.app_info);
        popup.setOnMenuItemClickListener(item -> {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + entry.component.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable t) {
                Log.w(TAG, "Unable to open app info", t);
            }
            return true;
        });
        popup.show();
    }

    private void showOverviewMenu(View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        popup.getMenu().add(R.string.recents_settings);
        popup.setOnMenuItemClickListener(item -> {
            try {
                startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
            } catch (Throwable t) {
                Log.w(TAG, "Unable to open Home settings", t);
                Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        popup.show();
    }

    private static final class RoundedOutlineProvider extends ViewOutlineProvider {
        private final float radius;

        RoundedOutlineProvider(float radius) {
            this.radius = radius;
        }

        @Override
        public void getOutline(View view, Outline outline) {
            outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
        }
    }

    private static final class SearchIconView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;

        SearchIconView(Context context, int color, float density) {
            super(context);
            this.density = density;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float c = 9.0f * density;
            canvas.drawCircle(c, c, 5.7f * density, paint);
            float s = 13.2f * density;
            float e = 18.0f * density;
            canvas.drawLine(s, s, e, e, paint);
        }
    }

    interface IntScrollListener {
        void onScroll(int scrollX);
    }

    private static final class SnapScrollView extends HorizontalScrollView {
        private final GestureAxisLock gestureLock = new GestureAxisLock();
        private final int touchSlop;
        private final int minFlingVelocity;
        private int stride = 1;
        private int gestureStartPage;
        private float gestureDownX;
        private float gestureDownY;
        private boolean flingHandled;
        private ValueAnimator snapAnimator;
        private IntScrollListener scrollListener;

        SnapScrollView(Context context) {
            super(context);
            ViewConfiguration vc = ViewConfiguration.get(context);
            touchSlop = vc.getScaledTouchSlop();
            int densityMin = Math.round(500f * context.getResources().getDisplayMetrics().density);
            minFlingVelocity = Math.max(vc.getScaledMinimumFlingVelocity(), densityMin);
        }

        void configure(int stridePx, IntScrollListener listener) {
            this.stride = Math.max(1, stridePx);
            this.scrollListener = listener;
        }

        private int maxScrollX() {
            if (getChildCount() == 0) {
                return 0;
            }
            return Math.max(0, getChildAt(0).getWidth() - getWidth());
        }

        private void cancelSnapAnimation() {
            if (snapAnimator != null) {
                snapAnimator.cancel();
                snapAnimator = null;
            }
        }

        void stopMotion() {
            cancelSnapAnimation();
        }

        void snapToNearest() {
            int target = RecentsMath.snapTarget(
                    getScrollX(), stride, maxScrollX(), gestureStartPage, 0, minFlingVelocity);
            animateTo(target, 0);
        }

        private void animateTo(int targetX, int velocityX) {
            int clamped = RecentsMath.clamp(targetX, 0, maxScrollX());
            int start = getScrollX();
            int distance = Math.abs(clamped - start);
            cancelSnapAnimation();
            if (distance <= 1) {
                scrollTo(clamped, 0);
                return;
            }
            ValueAnimator anim = ValueAnimator.ofInt(start, clamped);
            snapAnimator = anim;
            anim.setDuration(RecentsMath.snapDurationMs(distance, velocityX));
            anim.setInterpolator(SNAP_INTERPOLATOR);
            anim.addUpdateListener(a -> {
                int val = RecentsMath.clamp((Integer) a.getAnimatedValue(), 0, maxScrollX());
                scrollTo(val, 0);
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (snapAnimator == animation) {
                        snapAnimator = null;
                    }
                }

                @Override
                public void onAnimationCancel(Animator animation) {
                    if (snapAnimator == animation) {
                        snapAnimator = null;
                    }
                }
            });
            anim.start();
        }

        @Override
        public void fling(int velocityX) {
            flingHandled = true;
            int target = RecentsMath.snapTarget(
                    getScrollX(), stride, maxScrollX(), gestureStartPage, velocityX, minFlingVelocity);
            animateTo(target, velocityX);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                cancelSnapAnimation();
                gestureDownX = ev.getX();
                gestureDownY = ev.getY();
                gestureLock.reset();
                flingHandled = false;
                gestureStartPage = Math.round(getScrollX() / (float) stride);
            } else if (action == MotionEvent.ACTION_MOVE) {
                int axis = gestureLock.update(ev.getX() - gestureDownX, ev.getY() - gestureDownY, touchSlop);
                if (axis == RecentsMath.AXIS_VERTICAL) {
                    return false;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                gestureLock.reset();
            }
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                cancelSnapAnimation();
                gestureLock.reset();
                gestureDownX = ev.getX();
                gestureDownY = ev.getY();
                flingHandled = false;
                gestureStartPage = Math.round(getScrollX() / (float) stride);
            }
            boolean handled = super.onTouchEvent(ev);
            if (action == MotionEvent.ACTION_UP) {
                // Zero-delay immediate snap when fling() didn't trigger!
                if (!flingHandled) {
                    snapToNearest();
                }
                performClick();
            } else if (action == MotionEvent.ACTION_CANCEL) {
                if (!flingHandled) {
                    snapToNearest();
                }
            }
            return handled;
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }

        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            if (scrollListener != null) {
                scrollListener.onScroll(l);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            stopMotion();
            super.onDetachedFromWindow();
        }
    }

    private final class TaskPage extends FrameLayout {
        final TaskEntry entry;
        private final GestureAxisLock gestureLock = new GestureAxisLock();
        private final int touchSlop;
        private final int maxFlingVelocity;

        ImageView preview;
        ImageView snapshotPlaceholder;
        View swipeTarget;
        boolean dismissing;
        boolean snapshotWanted;
        boolean snapshotRequested;
        boolean snapshotLoaded;
        int snapshotRequestToken;
        Runnable snapshotRetry;

        private float downX;
        private float downY;
        private VelocityTracker velocityTracker;

        TaskPage(Context context, TaskEntry entry) {
            super(context);
            this.entry = entry;
            ViewConfiguration vc = ViewConfiguration.get(context);
            touchSlop = vc.getScaledTouchSlop();
            maxFlingVelocity = vc.getScaledMaximumFlingVelocity();
            setFocusable(true);
        }

        void installGestureHandler() {
            setOnTouchListener((v, ev) -> handleTouch(ev));
        }

        private boolean handleTouch(MotionEvent ev) {
            if (dismissing) {
                return true;
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = ev.getX();
                downY = ev.getY();
                gestureLock.reset();
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                }
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(ev);
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (velocityTracker != null) {
                    velocityTracker.addMovement(ev);
                }
                float dx = ev.getX() - downX;
                float dy = ev.getY() - downY;
                int axis = gestureLock.update(dx, dy, touchSlop);
                if (axis == RecentsMath.AXIS_VERTICAL) {
                    ViewParent parent = getParent();
                    if (parent != null) {
                        parent.requestDisallowInterceptTouchEvent(true);
                    }
                    float clampedDy = dy < 0f ? dy : dy * 0.18f;
                    float progress = Math.min(1f, Math.max(0f, Math.abs(clampedDy) / swipeFadeRangePx));
                    swipeTarget.setTranslationY(clampedDy);
                    swipeTarget.setAlpha(1f - 0.62f * progress);
                    float scale = 1f - 0.035f * progress;
                    swipeTarget.setScaleX(scale);
                    swipeTarget.setScaleY(scale);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                float dx = ev.getX() - downX;
                float dy = ev.getY() - downY;
                float velY = 0f;
                if (velocityTracker != null) {
                    velocityTracker.addMovement(ev);
                    velocityTracker.computeCurrentVelocity(1000, maxFlingVelocity);
                    velY = velocityTracker.getYVelocity();
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
                if (gestureLock.axis() == RecentsMath.AXIS_VERTICAL
                        && RecentsMath.shouldDismiss(dy, velY, dismissDistThresholdPx, 1100f)) {
                    dismissTask(this);
                } else if (Math.abs(dx) < touchSlop && Math.abs(dy) < touchSlop) {
                    performClick();
                } else {
                    resetSwipe();
                }
                ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
                resetSwipe();
                ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
                return true;
            }
            return false;
        }

        private void resetSwipe() {
            if (swipeTarget == null) {
                return;
            }
            long duration = Math.max(120L, Math.min(180L,
                    Math.round(Math.abs(swipeTarget.getTranslationY()) * 0.22f) + 120L));
            swipeTarget.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(duration)
                    .setInterpolator(SETTLE_INTERPOLATOR)
                    .withLayer()
                    .setListener(null)
                    .start();
        }

        @Override
        public boolean performClick() {
            super.performClick();
            openTask(entry);
            return true;
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS);
        }

        @Override
        public boolean performAccessibilityAction(int action, Bundle arguments) {
            if (action == AccessibilityNodeInfo.ACTION_DISMISS) {
                dismissTask(this);
                return true;
            }
            return super.performAccessibilityAction(action, arguments);
        }

        @Override
        protected void onDetachedFromWindow() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
            gestureLock.reset();
            if (swipeTarget != null) {
                swipeTarget.animate().setListener(null).cancel();
            }
            super.onDetachedFromWindow();
        }
    }
}
