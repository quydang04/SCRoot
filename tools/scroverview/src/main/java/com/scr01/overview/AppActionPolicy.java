package com.scr01.overview;

import android.content.pm.ApplicationInfo;

final class AppActionPolicy {
    private AppActionPolicy() {
    }

    static boolean isUninstallable(int applicationFlags) {
        return (applicationFlags & ApplicationInfo.FLAG_SYSTEM) == 0
                || (applicationFlags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
    }
}
