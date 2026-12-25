package com.android.quickstep;

import android.util.Log;

import java.lang.reflect.Method;

/**
 * Self-contained hidden API helper for Android 11 (SDK 30, ARM64).
 * Uses meta-reflection on {@code dalvik.system.VMRuntime#setHiddenApiExemptions}
 * to lift hidden-API checks once per process for both uid=0 broker and app process.
 */
public final class HiddenApiHelper {
    private static final String TAG = "SCROverview";
    private static volatile boolean exempted;

    private HiddenApiHelper() {
    }

    public static void ensureExemptions() {
        if (exempted) {
            return;
        }
        synchronized (HiddenApiHelper.class) {
            if (exempted) {
                return;
            }
            try {
                Method forName = Class.class.getDeclaredMethod("forName", String.class);
                Method getDeclaredMethod = Class.class.getDeclaredMethod(
                        "getDeclaredMethod", String.class, Class[].class);
                Class<?> vmRuntimeClass = (Class<?>) forName.invoke(
                        null, "dalvik.system.VMRuntime");
                Method getRuntime = (Method) getDeclaredMethod.invoke(
                        vmRuntimeClass, "getRuntime", new Class<?>[0]);
                Method setExemptions = (Method) getDeclaredMethod.invoke(
                        vmRuntimeClass, "setHiddenApiExemptions", new Class<?>[]{String[].class});
                Object runtime = getRuntime.invoke(null);
                setExemptions.invoke(runtime, new Object[]{new String[]{"L"}});
                exempted = true;
            } catch (Throwable t) {
                Log.w(TAG, "Hidden API exemption via meta-reflection failed", unwrap(t));
            }
        }
    }

    public static Method getDeclaredMethod(
            Class<?> targetClass, String name, Class<?>... paramTypes)
            throws ReflectiveOperationException {
        ensureExemptions();
        Method method = targetClass.getDeclaredMethod(name, paramTypes);
        method.setAccessible(true);
        return method;
    }

    public static Object invokeStatic(
            Class<?> targetClass, String name, Class<?>[] paramTypes, Object... args)
            throws ReflectiveOperationException {
        Method method = getDeclaredMethod(targetClass, name, paramTypes);
        return method.invoke(null, args);
    }

    public static Throwable unwrap(Throwable error) {
        Throwable cur = error;
        while (cur instanceof java.lang.reflect.InvocationTargetException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }
}
