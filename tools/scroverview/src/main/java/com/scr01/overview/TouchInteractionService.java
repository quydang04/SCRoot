package com.scr01.overview;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.android.quickstep.OverviewRuntime;
import com.android.quickstep.RecentsActivity;
import com.android.systemui.shared.recents.IOverviewProxy;

import java.util.concurrent.atomic.AtomicBoolean;

public class TouchInteractionService extends Service {
    private static final String TAG = "SCROverview";
    private static final AtomicBoolean SYSTEM_UI_BOUND = new AtomicBoolean(false);
    private static final long TOGGLE_DEBOUNCE_MS = 120L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long lastToggleAtMs;
    private boolean packageReceiverRegistered;

    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            OverviewRuntime.get(context).invalidatePackageCaches();
        }
    };

    private final IOverviewProxy.Stub overviewProxy = new IOverviewProxy.Stub() {
        @Override
        public void onOverviewToggle() {
            long now = SystemClock.uptimeMillis();
            if (now - lastToggleAtMs < TOGGLE_DEBOUNCE_MS) {
                return;
            }
            lastToggleAtMs = now;
            if (!RecentsActivity.isCurrentlyVisible()) {
                OverviewRuntime.get(TouchInteractionService.this).prefetchRecentTasks();
            }
            mainHandler.post(() -> RecentsActivity.toggle(TouchInteractionService.this));
        }

        @Override
        public void onOverviewShown(boolean triggeredFromAltTab) {
            OverviewRuntime.get(TouchInteractionService.this).prefetchRecentTasks();
            mainHandler.post(() -> RecentsActivity.show(TouchInteractionService.this));
        }

        @Override
        public void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey) {
            mainHandler.post(RecentsActivity::hide);
        }

        @Override
        public void onTip(int actionType, int viewType) {
        }

        @Override
        public void onActiveNavBarRegionChanges(Region activeRegion) {
        }

        @Override
        public void onInitialize(Bundle params) {
            Log.i(TAG, "Quickstep bridge initialized by SystemUI");
            OverviewRuntime.get(TouchInteractionService.this).warmUpAsync();
        }

        @Override
        public void onAssistantAvailable(boolean available) {
        }

        @Override
        public void onBackAction(
                boolean completed, int downX, int downY, boolean isButton, boolean gestureSwipeLeft) {
            if (completed) {
                mainHandler.post(RecentsActivity::hide);
            }
        }

        @Override
        public void onSystemUiStateChanged(int stateFlags) {
        }

        @Override
        public void onSplitScreenSecondaryBoundsChanged(Rect bounds, Rect stableInsets) {
        }

        @Override
        public void notifyPayInfo(boolean isShowing, int width) {
        }

        @Override
        public void onQuickScrubStart() {
        }

        @Override
        public void onQuickScrubEnd() {
        }
    };

    public static boolean isSystemUiBound() {
        return SYSTEM_UI_BOUND.get();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "Quickstep bridge service created");
        OverviewRuntime.get(this).warmUpAsync();
        registerPackageReceiver();
    }

    @Override
    public IBinder onBind(Intent intent) {
        SYSTEM_UI_BOUND.set(true);
        Log.i(TAG, "SystemUI bound to Quickstep bridge");
        OverviewRuntime.get(this).warmUpAsync();
        return overviewProxy;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        SYSTEM_UI_BOUND.set(false);
        return super.onUnbind(intent);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        OverviewRuntime.get(this).onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND) {
            AllAppsActivity.trimIconCache();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        OverviewRuntime.get(this).onTrimMemory(TRIM_MEMORY_COMPLETE);
        AllAppsActivity.trimIconCache();
    }

    @Override
    public void onDestroy() {
        SYSTEM_UI_BOUND.set(false);
        unregisterPackageReceiver();
        super.onDestroy();
    }

    private void registerPackageReceiver() {
        if (packageReceiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addDataScheme("package");
            registerReceiver(packageReceiver, filter);
            packageReceiverRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    private void unregisterPackageReceiver() {
        if (!packageReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(packageReceiver);
        } catch (Throwable ignored) {
        }
        packageReceiverRegistered = false;
    }
}
