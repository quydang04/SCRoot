package com.scr01.overview;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import com.sec.android.app.launcher.R;

import java.text.Collator;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class AllAppsActivity extends Activity {
    private static final String TAG = "SCROverview";
    private static final int REQUEST_UNINSTALL = 1001;
    private static final int ICON_CACHE_BYTES = 6 * 1024 * 1024;

    private static final LruCache<String, Bitmap> ICON_CACHE =
            new LruCache<String, Bitmap>(ICON_CACHE_BYTES) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value == null ? 0 : value.getAllocationByteCount();
                }
            };

    public static void trimIconCache() {
        ICON_CACHE.evictAll();
    }

    public static void show(Context context) {
        Intent intent = new Intent(context, AllAppsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        context.startActivity(intent);
    }

    private final ExecutorService appLoader = Executors.newSingleThreadExecutor(r ->
            new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
                r.run();
            }, "scr-apps-loader"));
    private final AtomicInteger loadGeneration = new AtomicInteger(0);
    private final Set<String> selectedPackages = new HashSet<>();
    private final Deque<AppEntry> uninstallQueue = new ArrayDeque<>();

    private boolean nightMode;
    private float density;
    private boolean selectionMode;
    private boolean dismissing;

    private FrameLayout rootScrim;
    private DrawerRoot drawerRoot;
    private LinearLayout normalHeader;
    private LinearLayout selectionHeader;
    private TextView selectionTitle;
    private TextView uninstallAction;
    private EditText searchInput;
    private GridView gridView;
    private TextView emptyView;
    private AppsAdapter adapter;
    private PopupWindow activePopup;

    static final class AppEntry {
        final String label;
        final String packageName;
        final ComponentName component;
        final Bitmap icon;
        final boolean uninstallable;

        AppEntry(String label, String packageName, ComponentName component, Bitmap icon, boolean uninstallable) {
            this.label = label;
            this.packageName = packageName;
            this.component = component;
            this.icon = icon;
            this.uninstallable = uninstallable;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Configuration cfg = getResources().getConfiguration();
        nightMode = isNightMode(cfg);
        density = getResources().getDisplayMetrics().density;
        configureWindow();
        buildUi();
        playOpenAnimation();
        loadApps();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        loadApps();
    }

    @Override
    protected void onPause() {
        dismissPopup();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        dismissPopup();
        loadGeneration.incrementAndGet();
        appLoader.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        trimIconCache();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        nightMode = isNightMode(newConfig);
        density = getResources().getDisplayMetrics().density;
        configureWindow();
        buildUi();
        loadApps();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applySystemBars();
        }
    }

    @Override
    public void onBackPressed() {
        if (activePopup != null && activePopup.isShowing()) {
            dismissPopup();
            return;
        }
        if (selectionMode) {
            exitSelectionMode();
            return;
        }
        closeDrawer();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_UNINSTALL) {
            if (!uninstallQueue.isEmpty()) {
                requestNextUninstall();
            } else {
                exitSelectionMode();
                loadApps();
            }
        }
    }

    private static boolean isNightMode(Configuration cfg) {
        return (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private int dp(int value) {
        return Math.round(value * density);
    }

    private int primaryTextColor() {
        return nightMode ? Color.rgb(245, 245, 248) : Color.rgb(34, 34, 38);
    }

    private int secondaryTextColor() {
        return nightMode ? Color.rgb(178, 178, 186) : Color.rgb(104, 104, 112);
    }

    private int surfaceColor() {
        return nightMode ? Color.rgb(30, 30, 34) : Color.rgb(246, 246, 248);
    }

    private int mutedSurfaceColor() {
        return nightMode ? Color.rgb(46, 46, 52) : Color.rgb(232, 232, 236);
    }

    private GradientDrawable rounded(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private void configureWindow() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        applySystemBars();
    }

    @SuppressWarnings("deprecation")
    private void applySystemBars() {
        View decor = getWindow().getDecorView();
        int vis = decor.getSystemUiVisibility();
        int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(nightMode ? (vis & ~lightFlags) : (vis | lightFlags));
        WindowInsetsController ctrl = decor.getWindowInsetsController();
        if (ctrl != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ctrl.setSystemBarsAppearance(nightMode ? 0 : mask, mask);
        }
    }

    private void buildUi() {
        rootScrim = new FrameLayout(this);
        rootScrim.setBackgroundColor(Color.argb(nightMode ? 120 : 80, 0, 0, 0));

        drawerRoot = new DrawerRoot(this);
        drawerRoot.setOrientation(LinearLayout.VERTICAL);
        drawerRoot.setBackground(rounded(surfaceColor(), dp(24)));

        View handle = new View(this);
        handle.setBackground(rounded(secondaryTextColor(), dp(2)));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(40), dp(4));
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        hp.topMargin = dp(10);
        hp.bottomMargin = dp(8);
        drawerRoot.addView(handle, hp);

        normalHeader = createNormalHeader();
        selectionHeader = createSelectionHeader();
        selectionHeader.setVisibility(View.GONE);
        drawerRoot.addView(normalHeader, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        drawerRoot.addView(selectionHeader, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)));

        FrameLayout gridContainer = new FrameLayout(this);
        gridView = new GridView(this);
        gridView.setNumColumns(4);
        gridView.setVerticalSpacing(dp(12));
        gridView.setHorizontalSpacing(dp(6));
        gridView.setPadding(dp(12), dp(8), dp(12), dp(24));
        gridView.setClipToPadding(false);
        gridView.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        gridView.setSelector(android.R.color.transparent);
        adapter = new AppsAdapter();
        gridView.setAdapter(adapter);
        gridContainer.addView(gridView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        emptyView = new TextView(this);
        emptyView.setText(R.string.no_apps);
        emptyView.setTextColor(secondaryTextColor());
        emptyView.setTextSize(15f);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(View.GONE);
        gridContainer.addView(emptyView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        drawerRoot.addView(gridContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout.LayoutParams dpParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        dpParams.topMargin = dp(24);
        rootScrim.addView(drawerRoot, dpParams);
        setContentView(rootScrim);
    }

    private LinearLayout createNormalHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(16), dp(4), dp(16), dp(8));

        LinearLayout searchPill = new LinearLayout(this);
        searchPill.setGravity(Gravity.CENTER_VERTICAL);
        searchPill.setPadding(dp(14), 0, dp(14), 0);
        searchPill.setBackground(rounded(mutedSurfaceColor(), dp(22)));

        searchPill.addView(new SearchIconView(this, secondaryTextColor(), density),
                new LinearLayout.LayoutParams(dp(20), dp(20)));

        searchInput = new EditText(this);
        searchInput.setSingleLine(true);
        searchInput.setHint(R.string.search_apps);
        searchInput.setTextColor(primaryTextColor());
        searchInput.setHintTextColor(secondaryTextColor());
        searchInput.setTextSize(15f);
        searchInput.setBackgroundColor(Color.TRANSPARENT);
        searchInput.setPadding(dp(10), 0, 0, 0);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                adapter.filter(s == null ? "" : s.toString());
                updateEmptyState();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        searchPill.addView(searchInput, new LinearLayout.LayoutParams(0, dp(42), 1f));
        header.addView(searchPill, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        return header;
    }

    private LinearLayout createSelectionHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(16), 0);

        TextView cancel = new TextView(this);
        cancel.setText(R.string.cancel);
        cancel.setTextColor(primaryTextColor());
        cancel.setTextSize(15f);
        cancel.setPadding(dp(8), dp(8), dp(12), dp(8));
        cancel.setOnClickListener(v -> exitSelectionMode());
        bar.addView(cancel);

        selectionTitle = new TextView(this);
        selectionTitle.setTextColor(primaryTextColor());
        selectionTitle.setTextSize(16f);
        selectionTitle.setGravity(Gravity.CENTER);
        bar.addView(selectionTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        uninstallAction = new TextView(this);
        uninstallAction.setText(R.string.uninstall);
        uninstallAction.setTextColor(Color.rgb(217, 48, 37));
        uninstallAction.setTextSize(15f);
        uninstallAction.setPadding(dp(12), dp(8), dp(8), dp(8));
        uninstallAction.setOnClickListener(v -> uninstallSelection());
        bar.addView(uninstallAction);
        return bar;
    }

    private void playOpenAnimation() {
        int h = getResources().getDisplayMetrics().heightPixels;
        drawerRoot.setTranslationY(h * 0.14f);
        drawerRoot.setAlpha(0f);
        drawerRoot.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .withLayer()
                .start();
    }

    private void closeDrawer() {
        if (dismissing) {
            return;
        }
        dismissing = true;
        int h = getResources().getDisplayMetrics().heightPixels;
        drawerRoot.animate()
                .translationY(h * 0.25f)
                .alpha(0f)
                .setDuration(140L)
                .withLayer()
                .withEndAction(() -> {
                    finish();
                    overridePendingTransition(0, 0);
                })
                .start();
    }

    private void loadApps() {
        final int gen = loadGeneration.incrementAndGet();
        appLoader.execute(() -> {
            List<AppEntry> apps = queryLaunchableApps();
            runOnUiThread(() -> {
                if (gen != loadGeneration.get() || isFinishing() || isDestroyed()) {
                    return;
                }
                adapter.setItems(apps);
                updateEmptyState();
            });
        });
    }

    private List<AppEntry> queryLaunchableApps() {
        PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(main, 0);
        int iconSize = dp(48);
        String ownPkg = getPackageName();
        List<AppEntry> result = new ArrayList<>(resolved.size());
        for (ResolveInfo ri : resolved) {
            ActivityInfo ai = ri.activityInfo;
            if (ai == null || ownPkg.equals(ai.packageName)) {
                continue;
            }
            ComponentName cn = new ComponentName(ai.packageName, ai.name);
            CharSequence rawLabel = ri.loadLabel(pm);
            String label = rawLabel != null ? rawLabel.toString() : ai.packageName;
            String key = cn.flattenToShortString() + "@" + ai.applicationInfo.flags;
            Bitmap icon = ICON_CACHE.get(key);
            if (icon == null) {
                icon = renderIcon(ri.loadIcon(pm), iconSize);
                if (icon != null) {
                    ICON_CACHE.put(key, icon);
                }
            }
            boolean uninstallable = AppActionPolicy.isUninstallable(ai.applicationInfo.flags);
            result.add(new AppEntry(label, ai.packageName, cn, icon, uninstallable));
        }
        Collator collator = Collator.getInstance(Locale.getDefault());
        collator.setStrength(Collator.SECONDARY);
        Collections.sort(result, (a, b) -> collator.compare(a.label, b.label));
        return result;
    }

    private static Bitmap renderIcon(Drawable drawable, int size) {
        if (drawable == null || size <= 0) {
            return null;
        }
        try {
            Bitmap bm = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            drawable.setBounds(0, 0, size, size);
            drawable.draw(c);
            return bm;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void updateEmptyState() {
        boolean empty = adapter.getCount() == 0;
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        emptyView.setText(adapter.isFiltered() ? R.string.no_search_results : R.string.no_apps);
    }

    private void launch(AppEntry entry) {
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(entry.component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(intent);
            finish();
            overridePendingTransition(0, 0);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to launch " + entry.packageName, t);
            Toast.makeText(this, R.string.unable_to_open, Toast.LENGTH_SHORT).show();
        }
    }

    private void enterSelectionMode(AppEntry initial) {
        selectionMode = true;
        selectedPackages.clear();
        if (initial != null && initial.uninstallable) {
            selectedPackages.add(initial.packageName);
        }
        normalHeader.setVisibility(View.GONE);
        selectionHeader.setVisibility(View.VISIBLE);
        updateSelectionHeader();
        adapter.notifyDataSetChanged();
    }

    private void exitSelectionMode() {
        selectionMode = false;
        selectedPackages.clear();
        uninstallQueue.clear();
        selectionHeader.setVisibility(View.GONE);
        normalHeader.setVisibility(View.VISIBLE);
        adapter.notifyDataSetChanged();
    }

    private void toggleSelection(AppEntry entry) {
        if (!entry.uninstallable) {
            Toast.makeText(this, R.string.uninstall_not_available, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!selectedPackages.remove(entry.packageName)) {
            selectedPackages.add(entry.packageName);
        }
        updateSelectionHeader();
        adapter.notifyDataSetChanged();
    }

    private void updateSelectionHeader() {
        int count = selectedPackages.size();
        selectionTitle.setText(getResources().getQuantityString(R.plurals.selected_count, count, count));
        uninstallAction.setEnabled(count > 0);
        uninstallAction.setAlpha(count > 0 ? 1f : 0.4f);
    }

    private void uninstallSelection() {
        uninstallQueue.clear();
        for (AppEntry e : adapter.source) {
            if (selectedPackages.contains(e.packageName) && e.uninstallable) {
                uninstallQueue.addLast(e);
            }
        }
        requestNextUninstall();
    }

    private void requestNextUninstall() {
        AppEntry next = uninstallQueue.pollFirst();
        if (next == null) {
            exitSelectionMode();
            loadApps();
            return;
        }
        requestUninstall(next);
    }

    private void requestUninstall(AppEntry entry) {
        if (!entry.uninstallable) {
            Toast.makeText(this, R.string.uninstall_not_available, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + entry.packageName));
            intent.putExtra(Intent.EXTRA_RETURN_RESULT, true);
            startActivityForResult(intent, REQUEST_UNINSTALL);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to uninstall " + entry.packageName, t);
        }
    }

    private boolean showAppActions(View anchor, AppEntry entry) {
        dismissPopup();
        LinearLayout menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setBackground(rounded(surfaceColor(), dp(14)));
        menu.setElevation(dp(8));
        menu.setPadding(dp(8), dp(6), dp(8), dp(6));

        final PopupWindow popup = new PopupWindow(
                menu, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setElevation(dp(8));
        popup.setOnDismissListener(() -> {
            if (activePopup == popup) {
                activePopup = null;
            }
        });

        menu.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                popup.dismiss();
                return true;
            }
            return false;
        });

        menu.addView(createMenuRow(R.string.app_info, () -> {
            popup.dismiss();
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + entry.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored) {
            }
        }));
        if (entry.uninstallable) {
            menu.addView(createMenuRow(R.string.uninstall, () -> {
                popup.dismiss();
                requestUninstall(entry);
            }));
            menu.addView(createMenuRow(R.string.select, () -> {
                popup.dismiss();
                enterSelectionMode(entry);
            }));
        }

        activePopup = popup;
        popup.showAsDropDown(anchor, 0, -dp(8));
        return true;
    }

    private TextView createMenuRow(int labelRes, Runnable action) {
        TextView tv = new TextView(this);
        tv.setText(labelRes);
        tv.setTextColor(primaryTextColor());
        tv.setTextSize(15f);
        tv.setPadding(dp(16), dp(12), dp(20), dp(12));
        tv.setOnClickListener(v -> action.run());
        return tv;
    }

    private void dismissPopup() {
        if (activePopup != null) {
            try {
                activePopup.dismiss();
            } catch (Throwable ignored) {
            }
            activePopup = null;
        }
    }

    private final class AppsAdapter extends BaseAdapter {
        final List<AppEntry> source = new ArrayList<>();
        private final List<AppEntry> visible = new ArrayList<>();
        private String query = "";

        void setItems(List<AppEntry> items) {
            source.clear();
            source.addAll(items);
            filter(query);
        }

        void filter(String q) {
            query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
            visible.clear();
            for (AppEntry e : source) {
                if (query.isEmpty()
                        || e.label.toLowerCase(Locale.ROOT).contains(query)
                        || e.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                    visible.add(e);
                }
            }
            notifyDataSetChanged();
        }

        boolean isFiltered() {
            return !query.isEmpty();
        }

        @Override
        public int getCount() {
            return visible.size();
        }

        @Override
        public AppEntry getItem(int position) {
            return visible.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            AppCell cell = convertView instanceof AppCell
                    ? (AppCell) convertView
                    : new AppCell(AllAppsActivity.this);
            cell.bind(visible.get(position));
            return cell;
        }
    }

    private final class AppCell extends LinearLayout {
        private final ImageView icon;
        private final TextView badge;
        private final TextView label;

        AppCell(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setPadding(dp(4), dp(8), dp(4), dp(8));

            FrameLayout iconFrame = new FrameLayout(context);
            icon = new ImageView(context);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iconFrame.addView(icon, new FrameLayout.LayoutParams(dp(50), dp(50), Gravity.CENTER));

            badge = new TextView(context);
            badge.setGravity(Gravity.CENTER);
            badge.setTextSize(11f);
            badge.setTextColor(Color.WHITE);
            badge.setBackground(rounded(Color.rgb(10, 120, 227), dp(10)));
            badge.setVisibility(GONE);
            iconFrame.addView(badge, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP | Gravity.END));

            addView(iconFrame, new LayoutParams(dp(56), dp(56)));

            label = new TextView(context);
            label.setTextColor(primaryTextColor());
            label.setTextSize(12f);
            label.setGravity(Gravity.CENTER_HORIZONTAL);
            label.setMaxLines(2);
            label.setEllipsize(TextUtils.TruncateAt.END);
            LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            addView(label, lp);
        }

        void bind(AppEntry entry) {
            icon.setImageBitmap(entry.icon);
            label.setText(entry.label);
            if (selectionMode && entry.uninstallable) {
                boolean checked = selectedPackages.contains(entry.packageName);
                badge.setVisibility(VISIBLE);
                badge.setText(checked ? "\u2713" : "");
                badge.setBackground(rounded(
                        checked ? Color.rgb(10, 120, 227) : Color.argb(120, 120, 120, 128), dp(10)));
            } else {
                badge.setVisibility(GONE);
            }
            setOnClickListener(v -> {
                if (selectionMode) {
                    toggleSelection(entry);
                } else {
                    launch(entry);
                }
            });
            setOnLongClickListener(v -> showAppActions(v, entry));
        }
    }

    private final class DrawerRoot extends LinearLayout {
        private final int touchSlop;
        private float downY;
        private boolean dragging;
        private VelocityTracker vt;

        DrawerRoot(Context context) {
            super(context);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downY = ev.getY();
                dragging = false;
            } else if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
                float dy = ev.getY() - downY;
                if (dy > touchSlop && (gridView == null || !gridView.canScrollVertically(-1))) {
                    dragging = true;
                    return true;
                }
            }
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!dragging && ev.getActionMasked() != MotionEvent.ACTION_DOWN) {
                return super.onTouchEvent(ev);
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downY = ev.getY();
                if (vt != null) {
                    vt.recycle();
                }
                vt = VelocityTracker.obtain();
                vt.addMovement(ev);
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (vt != null) {
                    vt.addMovement(ev);
                }
                float dy = Math.max(0f, ev.getY() - downY);
                setTranslationY(dy);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                float dy = Math.max(0f, ev.getY() - downY);
                float velY = 0f;
                if (vt != null) {
                    vt.addMovement(ev);
                    vt.computeCurrentVelocity(1000);
                    velY = vt.getYVelocity();
                    vt.recycle();
                    vt = null;
                }
                dragging = false;
                if (DrawerMotionMath.shouldDismiss(dy, velY, dp(120), 1200f)) {
                    closeDrawer();
                } else {
                    long dur = DrawerMotionMath.settleDurationMs(
                            dy, velY, Math.max(1f, getHeight() * 0.4f), 120L, 220L);
                    animate().translationY(0f).setDuration(dur).withLayer().start();
                }
                return true;
            }
            return super.onTouchEvent(ev);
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
            float c = 8.2f * density;
            canvas.drawCircle(c, c, 5.2f * density, paint);
            canvas.drawLine(12.2f * density, 12.2f * density, 16.5f * density, 16.5f * density, paint);
        }
    }
}
