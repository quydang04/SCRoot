package com.android.quickstep;

public final class RootTaskBridgeHealth {
    private static final int HEALTH_TIMEOUT_MS = 750;

    private RootTaskBridgeHealth() {
    }

    public static boolean isReady() {
        return new RootTaskBridgeClient().isAvailable(HEALTH_TIMEOUT_MS);
    }
}
