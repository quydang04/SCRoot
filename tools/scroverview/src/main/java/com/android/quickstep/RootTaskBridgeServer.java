package com.android.quickstep;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Authenticated UID-0 recent-task broker (scr01-task-bridge).
 * Optimizations over 0.4.7:
 *  - Multi-threaded client dispatcher (4 workers) so snapshot encoding never blocks app switch/remove.
 *  - Cached peer authentication keyed by (pid, /proc/<pid>/stat starttime).
 *  - Fast low-resolution RGB_565 scaled snapshots compressed to JPEG quality 78.
 *  - Buffered socket I/O to coalesce header + payload writes into minimal syscalls.
 */
public final class RootTaskBridgeServer {
    private static final String TAG = "SCRTaskBroker";
    private static final String EXPECTED_PACKAGE = "com.sec.android.app.launcher";
    private static final String PACKAGES_LIST = "/data/system/packages.list";
    private static final int MAX_PACKAGE_LINES = 10000;
    private static final int MAX_PROCESS_MAP_LINES = 10000;
    private static final int MAX_PROCESS_MAP_LINE_CHARS = 4096;
    private static final int MAX_PROCESS_NAME_BYTES = 256;
    private static final int SOCKET_TIMEOUT_MS = 3000;
    private static final int SNAPSHOT_TARGET_MAX_WIDTH = 420;
    private static final int SNAPSHOT_JPEG_QUALITY = 78;
    private static final int WORKER_THREADS = 4;
    private static final int MAX_AUTH_CACHE_SIZE = 8;

    private static final byte[] TRUE = new byte[]{1};
    private static final byte[] FALSE = new byte[]{0};
    private static final byte[] EMPTY = new byte[0];

    private final String expectedApkPath;
    private final int expectedUid;
    private final Object service;
    private final Method getRecentTasks;
    private final Method getTaskSnapshot;
    private final Method removeTask;
    private final Method removeAllVisibleRecentTasks;
    private final Method startActivityFromRecents;
    private final Method getList;
    private final Method snapshotGetBuffer;
    private final Method snapshotGetColorSpace;
    private final Method bitmapWrapGraphicBuffer;

    private final ConcurrentHashMap<Integer, Long> verifiedPeers = new ConcurrentHashMap<>();
    private final ExecutorService workers;

    private RootTaskBridgeServer(String apkPath) throws Exception {
        File canonical = new File(apkPath).getCanonicalFile();
        String path = canonical.getPath();
        if (!canonical.isFile() || !path.startsWith("/data/app/") || !path.endsWith("/base.apk")) {
            throw new IOException("Invalid SCROverview APK path");
        }
        this.expectedApkPath = path;

        int uid = findExpectedUid();
        if (uid < 10000) {
            throw new IOException("Unable to pin SCROverview UID");
        }
        this.expectedUid = uid;

        HiddenApiHelper.ensureExemptions();

        Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
        this.service = HiddenApiHelper.invokeStatic(atmClass, "getService", new Class<?>[0]);
        if (this.service == null) {
            throw new IOException("ActivityTaskManager service unavailable");
        }

        Class<?> iAtmClass = Class.forName("android.app.IActivityTaskManager");
        this.getRecentTasks = HiddenApiHelper.getDeclaredMethod(
                iAtmClass, "getRecentTasks", int.class, int.class, int.class);
        this.getTaskSnapshot = HiddenApiHelper.getDeclaredMethod(
                iAtmClass, "getTaskSnapshot", int.class, boolean.class);
        this.removeTask = HiddenApiHelper.getDeclaredMethod(
                iAtmClass, "removeTask", int.class);
        this.removeAllVisibleRecentTasks = HiddenApiHelper.getDeclaredMethod(
                iAtmClass, "removeAllVisibleRecentTasks");
        this.startActivityFromRecents = HiddenApiHelper.getDeclaredMethod(
                iAtmClass, "startActivityFromRecents", int.class, Bundle.class);

        Class<?> sliceClass = Class.forName("android.content.pm.ParceledListSlice");
        this.getList = HiddenApiHelper.getDeclaredMethod(sliceClass, "getList");

        Class<?> snapClass = Class.forName("android.app.ActivityManager$TaskSnapshot");
        this.snapshotGetBuffer = HiddenApiHelper.getDeclaredMethod(snapClass, "getSnapshot");
        this.snapshotGetColorSpace = HiddenApiHelper.getDeclaredMethod(snapClass, "getColorSpace");

        Class<?> graphicBufferClass = Class.forName("android.graphics.GraphicBuffer");
        this.bitmapWrapGraphicBuffer = HiddenApiHelper.getDeclaredMethod(
                Bitmap.class, "wrapHardwareBuffer", graphicBufferClass, ColorSpace.class);

        AtomicInteger threadId = new AtomicInteger(1);
        this.workers = Executors.newFixedThreadPool(WORKER_THREADS, r -> {
            Thread t = new Thread(r, "scr-broker-" + threadId.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1));
            return t;
        });
    }

    public static void main(String[] args) {
        if (Process.myUid() != 0) {
            Log.e(TAG, "Refusing to run without UID 0");
            System.exit(20);
            return;
        }
        if (args.length != 2) {
            Log.e(TAG, "Expected module directory and verified APK path");
            System.exit(20);
            return;
        }
        File modDir = new File(args[0]);
        File readyFile = new File(modDir, "task-bridge.ready");
        if (!modDir.isDirectory()) {
            Log.e(TAG, "Invalid task broker module directory");
            System.exit(20);
            return;
        }
        try {
            clearReadyFile(readyFile);
            RootTaskBridgeServer server = new RootTaskBridgeServer(args[1]);
            int initialCount = server.queryRecentTasks(48, recentFlags()).size();
            try (LocalServerSocket serverSocket =
                         new LocalServerSocket(RootTaskBridgeProtocol.SOCKET_NAME)) {
                server.writeReadyFile(readyFile, initialCount);
                Log.i(TAG, "Ready; initial task count=" + initialCount);
                while (true) {
                    final LocalSocket client = serverSocket.accept();
                    server.workers.execute(() -> server.handleClient(client));
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Task broker terminated", HiddenApiHelper.unwrap(t));
            //noinspection ResultOfMethodCallIgnored
            readyFile.delete();
            System.exit(21);
        }
    }

    private void handleClient(LocalSocket socket) {
        try (LocalSocket s = socket) {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            Credentials creds = s.getPeerCredentials();
            if (!isAuthorizedPeer(creds)) {
                Log.w(TAG, "Rejected task broker caller uid="
                        + (creds == null ? -1 : creds.getUid())
                        + " pid=" + (creds == null ? -1 : creds.getPid())
                        + " expected=" + expectedUid);
                writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                return;
            }

            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 8192));
            int magic = in.readInt();
            int version = in.readInt();
            int command = in.readInt();
            if (magic != RootTaskBridgeProtocol.MAGIC || version != RootTaskBridgeProtocol.VERSION) {
                writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                return;
            }

            switch (command) {
                case RootTaskBridgeProtocol.COMMAND_PING: {
                    int arg = in.readInt();
                    if (arg == -1) {
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_OK, TRUE);
                    } else {
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                    }
                    break;
                }
                case RootTaskBridgeProtocol.COMMAND_LIST: {
                    int maxCount = in.readInt();
                    int flags = in.readInt();
                    handleList(s, maxCount, flags);
                    break;
                }
                case RootTaskBridgeProtocol.COMMAND_SNAPSHOT: {
                    int taskId = in.readInt();
                    if (RootTaskBridgeProtocol.isValidTaskId(taskId)) {
                        handleSnapshot(s, taskId);
                    } else {
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                    }
                    break;
                }
                case RootTaskBridgeProtocol.COMMAND_START: {
                    int taskId = in.readInt();
                    if (RootTaskBridgeProtocol.isValidTaskId(taskId)) {
                        boolean ok = startTask(taskId);
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_OK, ok ? TRUE : FALSE);
                    } else {
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                    }
                    break;
                }
                case RootTaskBridgeProtocol.COMMAND_REMOVE: {
                    int taskId = in.readInt();
                    if (RootTaskBridgeProtocol.isValidTaskId(taskId)) {
                        boolean ok = removeTask(taskId);
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_OK, ok ? TRUE : FALSE);
                    } else {
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                    }
                    break;
                }
                case RootTaskBridgeProtocol.COMMAND_REMOVE_ALL: {
                    int arg = in.readInt();
                    if (arg == -1) {
                        boolean ok = removeAllTasks();
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_OK, ok ? TRUE : FALSE);
                    } else {
                        writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                    }
                    break;
                }
                default:
                    writeResponse(s, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Task broker client failed", HiddenApiHelper.unwrap(t));
        }
    }

    private boolean isAuthorizedPeer(Credentials creds) {
        if (creds == null || creds.getUid() != expectedUid) {
            return false;
        }
        int pid = creds.getPid();
        if (pid <= 0) {
            return false;
        }
        long startTime = readProcessStartTime(pid);
        if (startTime >= 0) {
            Long cached = verifiedPeers.get(pid);
            if (cached != null && cached == startTime) {
                return true;
            }
        }
        if (!EXPECTED_PACKAGE.equals(readProcessName(pid))) {
            verifiedPeers.remove(pid);
            return false;
        }
        if (!callerMapsExpectedApk(pid)) {
            verifiedPeers.remove(pid);
            return false;
        }
        if (startTime >= 0) {
            if (verifiedPeers.size() >= MAX_AUTH_CACHE_SIZE) {
                verifiedPeers.clear();
            }
            verifiedPeers.put(pid, startTime);
        }
        return true;
    }

    private static long readProcessStartTime(int pid) {
        File statFile = new File("/proc/" + pid + "/stat");
        byte[] buf = new byte[512];
        try (FileInputStream fis = new FileInputStream(statFile)) {
            int n = fis.read(buf);
            if (n <= 0) {
                return -1L;
            }
            String s = new String(buf, 0, n, StandardCharsets.US_ASCII);
            int closeParen = s.lastIndexOf(')');
            if (closeParen < 0 || closeParen + 2 >= s.length()) {
                return -1L;
            }
            // After ") ", field 3 is index 0, so field 22 (starttime) is index 19.
            int pos = closeParen + 2;
            int field = 0;
            int len = s.length();
            while (pos < len) {
                while (pos < len && s.charAt(pos) == ' ') {
                    pos++;
                }
                int start = pos;
                while (pos < len && s.charAt(pos) != ' ' && s.charAt(pos) != '\n') {
                    pos++;
                }
                if (field == 19) {
                    return Long.parseLong(s.substring(start, pos));
                }
                field++;
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    private void handleList(LocalSocket socket, int maxCount, int flags) throws IOException {
        if (!RootTaskBridgeProtocol.isValidTaskCount(maxCount)) {
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_REJECTED, EMPTY);
            return;
        }
        try {
            int safeFlags = flags & recentFlags();
            List<ActivityManager.RecentTaskInfo> tasks = queryRecentTasks(maxCount, safeFlags);
            if (tasks.size() > RootTaskBridgeProtocol.MAX_TASKS) {
                throw new IOException("Recent task count exceeded protocol limit");
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
            try (DataOutputStream out = new DataOutputStream(baos)) {
                out.writeInt(tasks.size());
                for (ActivityManager.RecentTaskInfo task : tasks) {
                    out.writeInt(task.taskId);
                    writeString(out, intentUri(task.baseIntent));
                    writeString(out, flattened(task.topActivity));
                    writeString(out, flattened(task.baseActivity));
                    writeString(out, flattened(task.origActivity));
                    String label = "";
                    int color = 0;
                    if (task.taskDescription != null) {
                        CharSequence descLabel = task.taskDescription.getLabel();
                        if (descLabel != null) {
                            label = descLabel.toString();
                        }
                        color = task.taskDescription.getPrimaryColor();
                    }
                    writeString(out, label);
                    out.writeInt(color);
                    if (baos.size() > RootTaskBridgeProtocol.MAX_PAYLOAD_BYTES) {
                        throw new IOException("Recent task payload exceeded protocol limit");
                    }
                }
            }
            byte[] payload = baos.toByteArray();
            if (payload.length > RootTaskBridgeProtocol.MAX_PAYLOAD_BYTES) {
                throw new IOException("Recent task payload exceeded protocol limit");
            }
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_OK, payload);
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "Recent task list exceeded the broker memory budget", oom);
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
        } catch (Throwable t) {
            Log.e(TAG, "Unable to query recent tasks", HiddenApiHelper.unwrap(t));
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
        }
    }

    private void handleSnapshot(LocalSocket socket, int taskId) throws IOException {
        Bitmap hardware = null;
        Bitmap software = null;
        Bitmap scaled = null;
        try {
            // Request low-resolution snapshot first (dramatically faster & lower memory).
            Object snapshot = getTaskSnapshot.invoke(service, taskId, Boolean.TRUE);
            if (snapshot == null) {
                snapshot = getTaskSnapshot.invoke(service, taskId, Boolean.FALSE);
            }
            if (snapshot == null) {
                writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                return;
            }
            Object buffer = snapshotGetBuffer.invoke(snapshot);
            if (buffer == null) {
                writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                return;
            }
            ColorSpace colorSpace = (ColorSpace) snapshotGetColorSpace.invoke(snapshot);
            hardware = (Bitmap) bitmapWrapGraphicBuffer.invoke(null, buffer, colorSpace);
            if (hardware == null) {
                writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                return;
            }

            int srcW = hardware.getWidth();
            int srcH = hardware.getHeight();
            if (srcW <= 0 || srcH <= 0) {
                writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                return;
            }

            software = hardware.copy(Bitmap.Config.RGB_565, false);
            if (software == null) {
                // Fallback via ARGB_8888 if direct RGB_565 hardware readback is unsupported on Mali.
                Bitmap argb = hardware.copy(Bitmap.Config.ARGB_8888, false);
                if (argb == null) {
                    writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                    return;
                }
                int dstW = Math.min(srcW, SNAPSHOT_TARGET_MAX_WIDTH);
                int dstH = Math.max(1, Math.round(srcH * (dstW / (float) srcW)));
                scaled = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565);
                Canvas canvas = new Canvas(scaled);
                Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
                canvas.drawBitmap(argb, new Rect(0, 0, srcW, srcH), new Rect(0, 0, dstW, dstH), paint);
                argb.recycle();
            } else {
                if (srcW > SNAPSHOT_TARGET_MAX_WIDTH) {
                    int dstW = SNAPSHOT_TARGET_MAX_WIDTH;
                    int dstH = Math.max(1, Math.round(srcH * (dstW / (float) srcW)));
                    scaled = Bitmap.createScaledBitmap(software, dstW, dstH, true);
                } else {
                    scaled = software;
                    software = null;
                }
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, SNAPSHOT_JPEG_QUALITY, out)) {
                writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                return;
            }
            byte[] jpeg = out.toByteArray();
            if (jpeg.length > RootTaskBridgeProtocol.MAX_PAYLOAD_BYTES) {
                writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
                return;
            }
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_OK, jpeg);
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "Snapshot exceeded the task broker memory budget", oom);
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to encode snapshot for task " + taskId, HiddenApiHelper.unwrap(t));
            writeResponse(socket, RootTaskBridgeProtocol.STATUS_UNAVAILABLE, EMPTY);
        } finally {
            recycleQuietly(scaled);
            recycleQuietly(software);
            recycleQuietly(hardware);
        }
    }

    private static void recycleQuietly(Bitmap bm) {
        if (bm != null && !bm.isRecycled()) {
            try {
                bm.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private List<ActivityManager.RecentTaskInfo> queryRecentTasks(int maxNum, int flags)
            throws ReflectiveOperationException {
        Object slice = getRecentTasks.invoke(service, maxNum, flags, 0);
        if (slice == null) {
            return Collections.emptyList();
        }
        Object list = getList.invoke(slice);
        if (list instanceof List<?>) {
            return (List<ActivityManager.RecentTaskInfo>) list;
        }
        return Collections.emptyList();
    }

    private boolean startTask(int taskId) {
        try {
            Object result = startActivityFromRecents.invoke(service, taskId, null);
            return result instanceof Integer && (Integer) result >= 0;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Unable to start task " + taskId, HiddenApiHelper.unwrap(e));
            return false;
        }
    }

    private boolean removeTask(int taskId) {
        try {
            Object result = removeTask.invoke(service, taskId);
            return result instanceof Boolean && (Boolean) result;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Unable to remove task " + taskId, HiddenApiHelper.unwrap(e));
            return false;
        }
    }

    private boolean removeAllTasks() {
        try {
            removeAllVisibleRecentTasks.invoke(service);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Unable to remove all tasks", HiddenApiHelper.unwrap(e));
            return false;
        }
    }

    private static int recentFlags() {
        return ActivityManager.RECENT_WITH_EXCLUDED | ActivityManager.RECENT_IGNORE_UNAVAILABLE;
    }

    private int findExpectedUid() {
        try {
            int uid = findPackageUid(EXPECTED_PACKAGE);
            if (uid < 0) {
                return -1;
            }
            try (BufferedReader reader = Files.newBufferedReader(
                    new File(PACKAGES_LIST).toPath(), StandardCharsets.UTF_8)) {
                String line;
                int count = 0;
                while ((line = reader.readLine()) != null) {
                    if (++count > MAX_PACKAGE_LINES) {
                        throw new IOException("packages.list exceeded line limit");
                    }
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        int parsed = Integer.parseInt(parts[1]);
                        if (parsed == uid && !EXPECTED_PACKAGE.equals(parts[0])) {
                            Log.e(TAG, "Refusing shared UID " + uid + " owned by " + parts[0]);
                            return -1;
                        }
                    }
                }
            }
            return uid;
        } catch (Throwable t) {
            Log.e(TAG, "Unable to validate SCROverview UID ownership", t);
            return -1;
        }
    }

    private static int findPackageUid(String pkg) {
        try (BufferedReader reader = Files.newBufferedReader(
                new File(PACKAGES_LIST).toPath(), StandardCharsets.UTF_8)) {
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null) {
                if (++count > MAX_PACKAGE_LINES) {
                    throw new IOException("packages.list exceeded line limit");
                }
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2 && pkg.equals(parts[0])) {
                    return Integer.parseInt(parts[1]);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Unable to resolve SCROverview UID", t);
        }
        return -1;
    }

    private static String readProcessName(int pid) {
        byte[] buf = new byte[MAX_PROCESS_NAME_BYTES];
        try (FileInputStream fis = new FileInputStream("/proc/" + pid + "/cmdline")) {
            int n = fis.read(buf);
            if (n <= 0) {
                return "";
            }
            int end = 0;
            while (end < n && buf[end] != 0) {
                end++;
            }
            return new String(buf, 0, end, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to resolve caller process " + pid, t);
            return "";
        }
    }

    private boolean callerMapsExpectedApk(int pid) {
        String suffix = " " + expectedApkPath;
        try (BufferedReader reader = Files.newBufferedReader(
                new File("/proc/" + pid + "/maps").toPath(), StandardCharsets.UTF_8)) {
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null) {
                if (++count > MAX_PROCESS_MAP_LINES || line.length() > MAX_PROCESS_MAP_LINE_CHARS) {
                    return false;
                }
                if (line.endsWith(suffix)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to validate caller APK mapping for pid=" + pid, t);
        }
        return false;
    }

    private static void writeResponse(LocalSocket socket, int status, byte[] payload)
            throws IOException {
        BufferedOutputStream bos = new BufferedOutputStream(socket.getOutputStream(), 65536);
        DataOutputStream out = new DataOutputStream(bos);
        out.writeInt(status);
        out.writeInt(payload.length);
        if (payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > RootTaskBridgeProtocol.MAX_STRING_BYTES) {
            throw new IOException("Task field exceeded protocol limit");
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String intentUri(Intent intent) {
        return intent == null ? "" : intent.toUri(0);
    }

    private static String flattened(ComponentName cn) {
        return cn == null ? "" : cn.flattenToString();
    }

    private static void clearReadyFile(File readyFile) throws IOException {
        if (readyFile.exists() && !readyFile.delete()) {
            throw new IOException("Unable to clear stale task broker readiness");
        }
    }

    private void writeReadyFile(File readyFile, int taskCount) throws IOException {
        File tmp = new File(readyFile.getParentFile(), readyFile.getName() + ".tmp");
        byte[] bytes = ("protocol=1 uid=0 tasks=" + taskCount + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
            fos.write(bytes);
            fos.getFD().sync();
        }
        if (!tmp.renameTo(readyFile)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Unable to publish task broker readiness");
        }
        //noinspection ResultOfMethodCallIgnored
        readyFile.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        readyFile.setWritable(true, true);
    }
}
