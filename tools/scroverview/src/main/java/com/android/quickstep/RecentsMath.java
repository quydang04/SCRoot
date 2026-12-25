package com.android.quickstep;

import java.util.Locale;

final class RecentsMath {
    static final int AXIS_UNDECIDED = 0;
    static final int AXIS_HORIZONTAL = 1;
    static final int AXIS_VERTICAL = 2;
    private static final float AXIS_DOMINANCE = 1.18f;

    private RecentsMath() {
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static int gestureAxis(float dx, float dy, int touchSlop) {
        float absX = Math.abs(dx);
        float absY = Math.abs(dy);
        float dist = (float) Math.hypot(absX, absY);
        if (dist < Math.max(1, touchSlop)) {
            return AXIS_UNDECIDED;
        }
        if (absX > absY * AXIS_DOMINANCE) {
            return AXIS_HORIZONTAL;
        }
        if (absY > absX * AXIS_DOMINANCE) {
            return AXIS_VERTICAL;
        }
        return AXIS_UNDECIDED;
    }

    static boolean matchesQuery(CharSequence label, String packageName, String queryLower) {
        if (queryLower == null || queryLower.isEmpty()) {
            return true;
        }
        String labelStr = label == null ? "" : label.toString().toLowerCase(Locale.ROOT);
        if (labelStr.contains(queryLower)) {
            return true;
        }
        return packageName != null && packageName.toLowerCase(Locale.ROOT).contains(queryLower);
    }

    static boolean shouldDismiss(float dy, float velocityY, float distanceThreshold, float velocityThreshold) {
        return dy < -distanceThreshold || (dy < -distanceThreshold * 0.3f && velocityY < -velocityThreshold);
    }

    static boolean shouldFitCenter(int bitmapW, int bitmapH, int viewW, int viewH) {
        if (bitmapW <= 0 || bitmapH <= 0 || viewW <= 0 || viewH <= 0) {
            return false;
        }
        float bmpRatio = bitmapW / (float) bitmapH;
        float viewRatio = viewW / (float) viewH;
        return Math.abs(bmpRatio - viewRatio) > 0.35f;
    }

    static int snapDurationMs(int distancePx, int velocityX) {
        int absVel = Math.abs(velocityX);
        int base = Math.round(distancePx * 0.35f);
        if (absVel > 1200) {
            base = Math.min(base, 175);
        } else if (absVel > 600) {
            base = Math.min(base, 200);
        }
        return clamp(base, 140, 230);
    }

    static int snapTarget(
            int scrollX, int stride, int maxScrollX, int startPage, int velocityX, int minFlingVelocity) {
        if (stride <= 0 || maxScrollX <= 0) {
            return 0;
        }
        int maxPage = Math.max(0, Math.round(maxScrollX / (float) stride));
        int targetPage;
        if (Math.abs(velocityX) >= minFlingVelocity) {
            int currentPage = clamp(Math.round(scrollX / (float) stride), 0, maxPage);
            int dir = velocityX > 0 ? 1 : -1;
            targetPage = clamp(
                    (currentPage == startPage) ? (startPage + dir) : currentPage,
                    0,
                    maxPage);
        } else {
            targetPage = clamp(Math.round(scrollX / (float) stride), 0, maxPage);
        }
        return clamp(targetPage * stride, 0, maxScrollX);
    }
}
