package com.android.quickstep;

public final class RootTaskBridgeProtocol {
    public static final String SOCKET_NAME = "scr01_recent_tasks_v1";
    public static final int MAGIC = 0x53435254; // "SCRT"
    public static final int VERSION = 1;

    public static final int COMMAND_PING = 1;
    public static final int COMMAND_LIST = 2;
    public static final int COMMAND_SNAPSHOT = 3;
    public static final int COMMAND_START = 4;
    public static final int COMMAND_REMOVE = 5;
    public static final int COMMAND_REMOVE_ALL = 6;

    public static final int STATUS_OK = 0;
    public static final int STATUS_UNAVAILABLE = 1;
    public static final int STATUS_REJECTED = 2;

    public static final int MAX_TASKS = 64;
    public static final int MAX_STRING_BYTES = 32768;
    public static final int MAX_PAYLOAD_BYTES = 4194304;

    private RootTaskBridgeProtocol() {
    }

    public static boolean isValidStatus(int status) {
        return status == STATUS_OK || status == STATUS_UNAVAILABLE || status == STATUS_REJECTED;
    }

    public static boolean isValidTaskCount(int count) {
        return count > 0 && count <= MAX_TASKS;
    }

    public static boolean isValidTaskId(int taskId) {
        return taskId >= 0;
    }
}
