package com.android.quickstep;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Credentials;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class RootTaskBridgeClient {
    private static final String TAG = "SCROverview";
    private static final int READ_TIMEOUT_MS = 1500;
    private static final int MIN_READ_TIMEOUT_MS = 100;
    private static final int MAX_READ_TIMEOUT_MS = 3000;

    private static final BitmapFactory.Options SNAPSHOT_DECODE_OPTS = new BitmapFactory.Options();

    static {
        SNAPSHOT_DECODE_OPTS.inPreferredConfig = Bitmap.Config.RGB_565;
        SNAPSHOT_DECODE_OPTS.inDither = false;
        SNAPSHOT_DECODE_OPTS.inScaled = false;
    }

    static final class Response {
        final int status;
        final byte[] payload;

        Response(int status, byte[] payload) {
            this.status = status;
            this.payload = payload;
        }
    }

    boolean isAvailable() {
        return isAvailable(READ_TIMEOUT_MS);
    }

    boolean isAvailable(int timeoutMs) {
        Response response = requestInternal(
                RootTaskBridgeProtocol.COMMAND_PING,
                new int[]{-1},
                boundedReadTimeout(timeoutMs));
        return response != null && isSuccessfulTrueResponse(response.status, response.payload);
    }

    List<ActivityManager.RecentTaskInfo> loadRecentTasks(int maxCount, int flags) {
        if (!RootTaskBridgeProtocol.isValidTaskCount(maxCount)) {
            return null;
        }
        Response response = requestInternal(
                RootTaskBridgeProtocol.COMMAND_LIST,
                new int[]{maxCount, flags},
                READ_TIMEOUT_MS);
        if (response == null || response.status != RootTaskBridgeProtocol.STATUS_OK) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(response.payload))) {
            int count = in.readInt();
            if (count < 0 || count > RootTaskBridgeProtocol.MAX_TASKS) {
                throw new IOException("Invalid recent task count " + count);
            }
            List<ActivityManager.RecentTaskInfo> result = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int taskId = in.readInt();
                if (!RootTaskBridgeProtocol.isValidTaskId(taskId)) {
                    throw new IOException("Invalid recent task id " + taskId);
                }
                ActivityManager.RecentTaskInfo info = new ActivityManager.RecentTaskInfo();
                info.taskId = taskId;
                String uri = readString(in);
                info.baseIntent = uri.isEmpty() ? null : Intent.parseUri(uri, 0);
                info.topActivity = component(readString(in));
                info.baseActivity = component(readString(in));
                info.origActivity = component(readString(in));
                String label = readString(in);
                int primaryColor = in.readInt();
                info.taskDescription = new ActivityManager.TaskDescription(
                        label.isEmpty() ? null : label, (Bitmap) null, primaryColor);
                result.add(info);
            }
            if (in.available() != 0) {
                throw new IOException("Trailing bytes in recent task payload");
            }
            return result;
        } catch (Throwable t) {
            Log.e(TAG, "Root task list payload was invalid", t);
            return null;
        }
    }

    Bitmap loadTaskSnapshot(int taskId) {
        if (!RootTaskBridgeProtocol.isValidTaskId(taskId)) {
            return null;
        }
        Response response = requestInternal(
                RootTaskBridgeProtocol.COMMAND_SNAPSHOT,
                new int[]{taskId},
                READ_TIMEOUT_MS);
        if (response == null
                || response.status != RootTaskBridgeProtocol.STATUS_OK
                || response.payload.length == 0) {
            return null;
        }
        try {
            return BitmapFactory.decodeByteArray(
                    response.payload, 0, response.payload.length, SNAPSHOT_DECODE_OPTS);
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "Task snapshot exceeded available bitmap memory", oom);
            return null;
        }
    }

    boolean startActivityFromRecents(int taskId) {
        return RootTaskBridgeProtocol.isValidTaskId(taskId)
                && successfulBooleanRequest(RootTaskBridgeProtocol.COMMAND_START, taskId);
    }

    boolean removeTask(int taskId) {
        return RootTaskBridgeProtocol.isValidTaskId(taskId)
                && successfulBooleanRequest(RootTaskBridgeProtocol.COMMAND_REMOVE, taskId);
    }

    boolean removeAllVisibleRecentTasks() {
        return successfulBooleanRequest(RootTaskBridgeProtocol.COMMAND_REMOVE_ALL, -1);
    }

    private boolean successfulBooleanRequest(int command, int arg) {
        Response response = requestInternal(command, new int[]{arg}, READ_TIMEOUT_MS);
        return response != null && isSuccessfulTrueResponse(response.status, response.payload);
    }

    private static boolean isSuccessfulTrueResponse(int status, byte[] payload) {
        return status == RootTaskBridgeProtocol.STATUS_OK
                && payload != null
                && payload.length == 1
                && payload[0] == 1;
    }

    private static int boundedReadTimeout(int timeoutMs) {
        return Math.max(MIN_READ_TIMEOUT_MS, Math.min(MAX_READ_TIMEOUT_MS, timeoutMs));
    }

    private Response requestInternal(int command, int[] args, int timeoutMs) {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(
                    RootTaskBridgeProtocol.SOCKET_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(boundedReadTimeout(timeoutMs));
            Credentials peer = socket.getPeerCredentials();
            if (peer == null || peer.getUid() != 0) {
                Log.e(TAG, "Rejected non-root task broker peer");
                return null;
            }
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(socket.getOutputStream(), 128));
            out.writeInt(RootTaskBridgeProtocol.MAGIC);
            out.writeInt(RootTaskBridgeProtocol.VERSION);
            out.writeInt(command);
            for (int arg : args) {
                out.writeInt(arg);
            }
            out.flush();

            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(socket.getInputStream(), 65536));
            int status = in.readInt();
            if (!RootTaskBridgeProtocol.isValidStatus(status)) {
                throw new IOException("Invalid task broker status " + status);
            }
            int length = in.readInt();
            if (length < 0 || length > RootTaskBridgeProtocol.MAX_PAYLOAD_BYTES) {
                throw new IOException("Invalid task broker payload length " + length);
            }
            byte[] payload = new byte[length];
            if (length > 0) {
                in.readFully(payload);
            }
            return new Response(status, payload);
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "Root task broker response exceeded memory budget: command=" + command, oom);
            return null;
        } catch (Exception e) {
            Log.w(TAG, "Root task broker unavailable: command=" + command
                    + " detail=" + e.getClass().getSimpleName() + ":" + e.getMessage());
            return null;
        }
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > RootTaskBridgeProtocol.MAX_STRING_BYTES) {
            throw new IOException("Invalid string length " + len);
        }
        if (len == 0) {
            return "";
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static ComponentName component(String flattened) {
        return flattened.isEmpty() ? null : ComponentName.unflattenFromString(flattened);
    }
}
