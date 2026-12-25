package com.android.quickstep;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Process-wide singleton runtime for SCROverview.
 * Keeps thread pools warm at display-friendly priority, caches icons/labels & snapshots,
 * and supports speculative prefetch from {@link com.scr01.overview.TouchInteractionService}.
 */
public final class OverviewRuntime {
    private static final String TAG = "SCROverview";
    static final int MAX_PENDING_TASKS = 48;
    static final int MAX_TASKS = 24;
    private static final int ICON_CACHE_MAX_ENTRIES = 64;
    private static final int SNAPSHOT_CACHE_BYTES = 10 * 1024 * 1024; // 10 MB (~16-20 RGB_565 thumbs)
    private static final long PREFETCH_FRESH_MS = 1200L;

    private static volatile OverviewRuntime instance;

    static final class CachedAppInfo {
        final CharSequence label;
        final Drawable icon;

        CachedAppInfo(CharSequence label, Drawable icon) {
            this.label = label;
            this.icon = icon;
        }
    }

    static final class TaskEntry {
        final ActivityManager.RecentTaskInfo task;
        final Intent baseIntent;
        final ComponentName component;
        final CharSequence label;
        final Drawable icon;
        final int backgroundColor;

        TaskEntry(
                ActivityManager.RecentTaskInfo task,
                Intent baseIntent,
                ComponentName component,
                CharSequence label,
                Drawable icon,
                int backgroundColor) {
            this.task = task;
            this.baseIntent = baseIntent;
            this.component = component;
            this.label = label;
            this.icon = icon;
            this.backgroundColor = backgroundColor;
        }
    }

    private final Context appContext;
    private final ActivityManager activityManager;
    private final ThreadPoolExecutor commandExecutor;
    private final ThreadPoolExecutor snapshotExecutor;
    private final LruCache<ComponentName, CachedAppInfo> appInfoCache;
    private final LruCache<Integer, Bitmap> snapshotCache;

    private volatile TaskSystemBridge taskBridge;
    private final Object bridgeLock = new Object();

    private volatile ComponentName cachedHomeComponent;
    private volatile List<TaskEntry> lastLoadedTasks = Collections.emptyList();

    private final Object prefetchLock = new Object();
    private CompletableFuture<List<TaskEntry>> pendingPrefetch;
    private long pendingPrefetchTimeMs;

    private OverviewRuntime(Context context) {
        this.appContext = context.getApplicationContext();
        this.activityManager = (ActivityManager) appContext.getSystemService(Context.ACTIVITY_SERVICE);

        AtomicInteger cmdIdx = new AtomicInteger(1);
        this.commandExecutor = new ThreadPoolExecutor(
                2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(32),
                r -> new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
                    r.run();
                }, "scr-cmd-" + cmdIdx.getAndIncrement()),
                new ThreadPoolExecutor.DiscardOldestPolicy());

        AtomicInteger snapIdx = new AtomicInteger(1);
        this.snapshotExecutor = new ThreadPoolExecutor(
                2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(48),
                r -> new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
                    r.run();
                }, "scr-snap-" + snapIdx.getAndIncrement()),
                new ThreadPoolExecutor.DiscardOldestPolicy());

        this.appInfoCache = new LruCache<>(ICON_CACHE_MAX_ENTRIES);
        this.snapshotCache = new LruCache<Integer, Bitmap>(SNAPSHOT_CACHE_BYTES) {
            @Override
            protected int sizeOf(Integer key, Bitmap value) {
                return value == null ? 0 : value.getAllocationByteCount();
            }
            // IMPORTANT: Do NOT call bitmap.recycle() on eviction because an ImageView
            // on RenderThread may still reference the evicted Bitmap briefly.
            // ART automatically frees native pixel memory on GC.
        };
    }

    public static OverviewRuntime get(Context context) {
        OverviewRuntime local = instance;
        if (local == null) {
            synchronized (OverviewRuntime.class) {
                local = instance;
                if (local == null) {
                    local = new OverviewRuntime(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    public void warmUpAsync() {
        submitCommand(() -> {
            getTaskBridge();
            refreshHomeComponent();
        });
    }

    TaskSystemBridge getTaskBridge() {
        TaskSystemBridge local = taskBridge;
        if (local == null) {
            synchronized (bridgeLock) {
                local = taskBridge;
                if (local == null) {
                    local = new TaskSystemBridge(appContext);
                    taskBridge = local;
                }
            }
        }
        return local;
    }

    ActivityManager getActivityManager() {
        return activityManager;
    }

    boolean submitCommand(Runnable task) {
        try {
            commandExecutor.execute(task);
            return true;
        } catch (RuntimeException e) {
            Log.d(TAG, "Ignoring command task", e);
            return false;
        }
    }

    boolean submitSnapshot(Runnable task) {
        try {
            snapshotExecutor.execute(task);
            return true;
        } catch (RuntimeException e) {
            Log.d(TAG, "Ignoring snapshot task", e);
            return false;
        }
    }

    void cancelPendingSnapshots() {
        snapshotExecutor.getQueue().clear();
    }

    Bitmap getCachedSnapshot(int taskId) {
        return snapshotCache.get(taskId);
    }

    void putCachedSnapshot(int taskId, Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            snapshotCache.put(taskId, bitmap);
        }
    }

    void removeCachedTask(int taskId) {
        snapshotCache.remove(taskId);
        List<TaskEntry> current = lastLoadedTasks;
        if (!current.isEmpty()) {
            List<TaskEntry> updated = new ArrayList<>(current.size());
            for (TaskEntry e : current) {
                if (e.task.taskId != taskId) {
                    updated.add(e);
                }
            }
            lastLoadedTasks = updated;
        }
    }

    void clearCachedTasks() {
        snapshotCache.evictAll();
        lastLoadedTasks = Collections.emptyList();
    }

    List<TaskEntry> getLastLoadedTasks() {
        return lastLoadedTasks;
    }

    public void invalidatePackageCaches() {
        appInfoCache.evictAll();
        refreshHomeComponent();
    }

    public void onTrimMemory(int level) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            snapshotCache.evictAll();
            appInfoCache.evictAll();
        } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            snapshotCache.trimToSize(SNAPSHOT_CACHE_BYTES / 3);
        }
    }

    /**
     * Speculatively kicks off recent-task loading before RecentsActivity finishes resuming.
     */
    public void prefetchRecentTasks() {
        synchronized (prefetchLock) {
            long now = SystemClock.uptimeMillis();
            if (pendingPrefetch != null && !pendingPrefetch.isDone()) {
                return;
            }
            if (pendingPrefetch != null && (now - pendingPrefetchTimeMs) < 180L) {
                return;
            }
            final CompletableFuture<List<TaskEntry>> future = new CompletableFuture<>();
            pendingPrefetch = future;
            pendingPrefetchTimeMs = now;
            if (!submitCommand(() -> {
                try {
                    List<TaskEntry> tasks = loadRecentTasksBlocking();
                    future.complete(tasks);
                    // Also warm snapshot for the top-most visible card if absent
                    if (!tasks.isEmpty()) {
                        int firstId = tasks.get(0).task.taskId;
                        submitSnapshot(() -> {
                            Bitmap bm = getTaskBridge().loadTaskSnapshot(firstId);
                            if (bm != null) {
                                putCachedSnapshot(firstId, bm);
                            }
                        });
                    }
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            })) {
                future.complete(lastLoadedTasks);
            }
        }
    }

    /**
     * Returns an in-flight or freshly completed speculative prefetch if available,
     * otherwise starts a new load on the command executor.
     */
    CompletableFuture<List<TaskEntry>> consumeOrLoadRecentTasks() {
        synchronized (prefetchLock) {
            long now = SystemClock.uptimeMillis();
            if (pendingPrefetch != null && (!pendingPrefetch.isDone() || (now - pendingPrefetchTimeMs) < PREFETCH_FRESH_MS)) {
                CompletableFuture<List<TaskEntry>> f = pendingPrefetch;
                pendingPrefetch = null;
                return f;
            }
            pendingPrefetch = null;
        }
        CompletableFuture<List<TaskEntry>> future = new CompletableFuture<>();
        if (!submitCommand(() -> {
            try {
                future.complete(loadRecentTasksBlocking());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        })) {
            future.complete(lastLoadedTasks);
        }
        return future;
    }

    private void refreshHomeComponent() {
        try {
            PackageManager pm = appContext.getPackageManager();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                cachedHomeComponent = new ComponentName(
                        ri.activityInfo.packageName, ri.activityInfo.name);
            }
        } catch (Throwable ignored) {
        }
    }

    private ComponentName getHomeComponent(PackageManager pm) {
        ComponentName cn = cachedHomeComponent;
        if (cn != null) {
            return cn;
        }
        refreshHomeComponent();
        return cachedHomeComponent;
    }

    List<TaskEntry> loadRecentTasksBlocking() {
        PackageManager pm = appContext.getPackageManager();
        ComponentName homeComponent = getHomeComponent(pm);
        String ownPkg = appContext.getPackageName();

        int flags = ActivityManager.RECENT_WITH_EXCLUDED | ActivityManager.RECENT_IGNORE_UNAVAILABLE;
        List<ActivityManager.RecentTaskInfo> rawTasks =
                getTaskBridge().loadRecentTasks(activityManager, MAX_PENDING_TASKS, flags);

        List<TaskEntry> entries = new ArrayList<>(Math.min(rawTasks.size(), MAX_TASKS));
        Set<Integer> seenIds = new HashSet<>(rawTasks.size());

        for (ActivityManager.RecentTaskInfo info : rawTasks) {
            if (info == null || info.taskId < 0 || !seenIds.add(info.taskId)) {
                continue;
            }
            Intent baseIntent = info.baseIntent;
            if (baseIntent == null || isHomeIntent(baseIntent)) {
                continue;
            }
            ComponentName candidate = pickComponent(info, baseIntent, ownPkg, homeComponent);
            if (candidate == null) {
                continue;
            }

            CachedAppInfo cached = appInfoCache.get(candidate);
            if (cached == null) {
                try {
                    ActivityInfo ai = pm.getActivityInfo(candidate, 0);
                    CharSequence label = ai.loadLabel(pm);
                    Drawable icon = normalizeIcon(pm, ai.loadIcon(pm));
                    cached = new CachedAppInfo(label != null ? label : candidate.getPackageName(), icon);
                    appInfoCache.put(candidate, cached);
                } catch (OutOfMemoryError oom) {
                    Log.e(TAG, "Task icon exceeded memory budget", oom);
                    break;
                } catch (Exception e) {
                    Log.w(TAG, "Unable to load task resources for " + candidate.flattenToShortString(), e);
                    continue;
                }
            }

            CharSequence label = null;
            int bgColor = 0xFFFFFFFF;
            if (info.taskDescription != null) {
                label = info.taskDescription.getLabel();
                int primary = info.taskDescription.getPrimaryColor();
                if (primary != 0) {
                    bgColor = primary | 0xFF000000;
                }
            }
            if (TextUtils.isEmpty(label)) {
                label = cached.label;
            }

            entries.add(new TaskEntry(info, baseIntent, candidate, label, cached.icon, bgColor));
            if (entries.size() >= MAX_TASKS) {
                break;
            }
        }

        lastLoadedTasks = entries;
        return entries;
    }

    private static ComponentName pickComponent(
            ActivityManager.RecentTaskInfo info,
            Intent baseIntent,
            String ownPkg,
            ComponentName homeComponent) {
        ComponentName[] candidates = new ComponentName[]{
                info.topActivity,
                info.baseActivity,
                info.origActivity,
                baseIntent.getComponent()
        };
        for (ComponentName cn : candidates) {
            if (cn == null) {
                continue;
            }
            if (ownPkg.equals(cn.getPackageName())) {
                continue;
            }
            if (homeComponent != null && cn.equals(homeComponent)) {
                continue;
            }
            return cn;
        }
        return null;
    }

    private Drawable normalizeIcon(PackageManager pm, Drawable drawable) {
        if (drawable == null) {
            return null;
        }
        int targetSize = Math.round(48 * appContext.getResources().getDisplayMetrics().density);
        if (drawable instanceof BitmapDrawable) {
            Bitmap bm = ((BitmapDrawable) drawable).getBitmap();
            if (bm != null && bm.getWidth() <= targetSize * 2 && bm.getHeight() <= targetSize * 2) {
                return drawable;
            }
        }
        try {
            Bitmap bm = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            drawable.setBounds(0, 0, targetSize, targetSize);
            drawable.draw(c);
            return new BitmapDrawable(appContext.getResources(), bm);
        } catch (Throwable ignored) {
            return drawable;
        }
    }

    private static boolean isHomeIntent(Intent intent) {
        return Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.hasCategory(Intent.CATEGORY_HOME);
    }
}
