package com.android.quickstep;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.os.Bundle;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

/**
 * Bridge to ActivityTaskManager either directly (when privileged) or via the
 * authenticated UID-0 scr01-task-bridge daemon.
 * Constructed once inside {@link OverviewRuntime} off the UI thread.
 */
final class TaskSystemBridge {
    private static final String TAG = "SCROverview";

    private final RootTaskBridgeClient rootClient = new RootTaskBridgeClient();
    private final boolean privilegedRecents;
    private Object service;
    private Method getTaskSnapshot;
    private Method removeTask;
    private Method removeAllVisibleRecentTasks;
    private Method startActivityFromRecents;
    private Method snapshotGetBuffer;
    private Method snapshotGetColorSpace;
    private Method bitmapWrapGraphicBuffer;

    TaskSystemBridge(Context context) {
        this.privilegedRecents = context.checkSelfPermission("android.permission.REAL_GET_TASKS")
                == PackageManager.PERMISSION_GRANTED;
        if (privilegedRecents) {
            try {
                HiddenApiHelper.ensureExemptions();
                Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
                service = HiddenApiHelper.invokeStatic(atmClass, "getService", new Class<?>[0]);
                Class<?> iAtmClass = Class.forName("android.app.IActivityTaskManager");
                getTaskSnapshot = HiddenApiHelper.getDeclaredMethod(
                        iAtmClass, "getTaskSnapshot", int.class, boolean.class);
                removeTask = HiddenApiHelper.getDeclaredMethod(
                        iAtmClass, "removeTask", int.class);
                removeAllVisibleRecentTasks = HiddenApiHelper.getDeclaredMethod(
                        iAtmClass, "removeAllVisibleRecentTasks");
                startActivityFromRecents = HiddenApiHelper.getDeclaredMethod(
                        iAtmClass, "startActivityFromRecents", int.class, Bundle.class);
                Class<?> snapClass = Class.forName("android.app.ActivityManager$TaskSnapshot");
                snapshotGetBuffer = HiddenApiHelper.getDeclaredMethod(snapClass, "getSnapshot");
                snapshotGetColorSpace = HiddenApiHelper.getDeclaredMethod(snapClass, "getColorSpace");
                Class<?> graphicBufferClass = Class.forName("android.graphics.GraphicBuffer");
                bitmapWrapGraphicBuffer = HiddenApiHelper.getDeclaredMethod(
                        Bitmap.class, "wrapHardwareBuffer", graphicBufferClass, ColorSpace.class);
            } catch (Throwable t) {
                service = null;
                Log.w(TAG, "Direct task bridge unavailable; using root broker",
                        HiddenApiHelper.unwrap(t));
            }
        }
    }

    @SuppressWarnings("deprecation")
    List<ActivityManager.RecentTaskInfo> loadRecentTasks(
            ActivityManager am, int maxNum, int flags) {
        if (!privilegedRecents) {
            List<ActivityManager.RecentTaskInfo> tasks = rootClient.loadRecentTasks(maxNum, flags);
            return tasks != null ? tasks : Collections.emptyList();
        }
        try {
            return am.getRecentTasks(maxNum, flags);
        } catch (SecurityException e) {
            List<ActivityManager.RecentTaskInfo> tasks = rootClient.loadRecentTasks(maxNum, flags);
            return tasks != null ? tasks : Collections.emptyList();
        }
    }

    Bitmap loadTaskSnapshot(int taskId) {
        if (!privilegedRecents || service == null) {
            return rootClient.loadTaskSnapshot(taskId);
        }
        try {
            Object snap = getTaskSnapshot.invoke(service, taskId, Boolean.TRUE);
            if (snap == null) {
                snap = getTaskSnapshot.invoke(service, taskId, Boolean.FALSE);
            }
            if (snap == null) {
                return null;
            }
            Object buf = snapshotGetBuffer.invoke(snap);
            if (buf == null) {
                return null;
            }
            ColorSpace cs = (ColorSpace) snapshotGetColorSpace.invoke(snap);
            return (Bitmap) bitmapWrapGraphicBuffer.invoke(null, buf, cs);
        } catch (Throwable t) {
            return rootClient.loadTaskSnapshot(taskId);
        }
    }

    boolean startActivityFromRecents(int taskId) {
        if (!privilegedRecents || service == null) {
            return rootClient.startActivityFromRecents(taskId);
        }
        try {
            Object result = startActivityFromRecents.invoke(service, taskId, null);
            return result instanceof Integer && (Integer) result >= 0;
        } catch (Throwable t) {
            return rootClient.startActivityFromRecents(taskId);
        }
    }

    boolean removeTask(int taskId) {
        if (!privilegedRecents || service == null) {
            return rootClient.removeTask(taskId);
        }
        try {
            Object result = removeTask.invoke(service, taskId);
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable t) {
            return rootClient.removeTask(taskId);
        }
    }

    boolean removeAllVisibleRecentTasks() {
        if (!privilegedRecents || service == null) {
            return rootClient.removeAllVisibleRecentTasks();
        }
        try {
            removeAllVisibleRecentTasks.invoke(service);
            return true;
        } catch (Throwable t) {
            return rootClient.removeAllVisibleRecentTasks();
        }
    }
}
