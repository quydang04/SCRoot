package com.android.quickstep;

final class GestureAxisLock {
    private int axis = RecentsMath.AXIS_UNDECIDED;

    int axis() {
        return axis;
    }

    void reset() {
        axis = RecentsMath.AXIS_UNDECIDED;
    }

    int update(float dx, float dy, int touchSlop) {
        if (axis != RecentsMath.AXIS_UNDECIDED) {
            return axis;
        }
        int detected = RecentsMath.gestureAxis(dx, dy, touchSlop);
        if (detected != RecentsMath.AXIS_UNDECIDED) {
            axis = detected;
        }
        return axis;
    }
}
