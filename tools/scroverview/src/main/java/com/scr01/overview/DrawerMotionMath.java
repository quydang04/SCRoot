package com.scr01.overview;

final class DrawerMotionMath {
    private DrawerMotionMath() {
    }

    static float scrimAlpha(float translationY, float maxTranslation, float maxAlpha) {
        if (maxTranslation <= 0f) {
            return 0f;
        }
        float progress = Math.max(0f, Math.min(1f, translationY / maxTranslation));
        return maxAlpha * (1f - progress);
    }

    static long settleDurationMs(
            float distance, float velocityY, float maxDistance, long minMs, long maxMs) {
        if (maxDistance <= 0f) {
            return minMs;
        }
        float ratio = Math.max(0f, Math.min(1f, Math.abs(distance) / maxDistance));
        long ms = Math.round(minMs + ratio * (maxMs - minMs));
        if (Math.abs(velocityY) > 1500f) {
            ms = Math.min(ms, minMs + 40L);
        }
        return Math.max(minMs, Math.min(maxMs, ms));
    }

    static boolean shouldDismiss(float dy, float velocityY, float distanceThreshold, float velocityThreshold) {
        return dy > distanceThreshold || (dy > distanceThreshold * 0.25f && velocityY > velocityThreshold);
    }
}
