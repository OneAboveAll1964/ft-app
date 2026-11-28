package app.ft.server;

import android.content.Context;
import android.os.Looper;

import java.lang.reflect.Method;

/**
 * Bootstraps a system {@link Context} for the standalone {@code app_process} helper and aligns its
 * package identity with {@link #SHELL_PACKAGE} ({@code com.android.shell}).
 */
public final class Sys {
    private static Context context;

    private Sys() {
    }

    /**
     * Returns the cached system {@link Context}, initializing the main {@link Looper} and
     * {@code ActivityThread} if needed.
     *
     * @throws IllegalStateException if no system context can be obtained.
     */
    public static synchronized Context context() {
        if (context != null) {
            return context;
        }
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        context = viaSystemMain();
        if (context == null) {
            context = viaCurrentThread();
        }
        if (context == null) {
            throw new IllegalStateException("no system context available to the helper");
        }
        beShell(context);
        return context;
    }

    /** Package name associated with the ADB shell UID, used to satisfy framework caller checks. */
    public static final String SHELL_PACKAGE = "com.android.shell";

    /** Patches {@code target} so IPCs from it report {@link #SHELL_PACKAGE} instead of {@code android}. */
    private static void beShell(Context target) {
        if (android.os.Build.VERSION.SDK_INT >= 31 && setAttributionSource(target)) {
            return;
        }
        setString(target, "mOpPackageName");
        setString(target, "mBasePackageName");
    }

    /** Updates {@code ContextImpl.mAttributionSource} on Android 12+ with our UID and {@link #SHELL_PACKAGE}. */
    private static boolean setAttributionSource(Context target) {
        try {
            android.content.AttributionSource source = new android.content.AttributionSource.Builder(android.os.Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build();
            java.lang.reflect.Field field = field(target.getClass(), "mAttributionSource");
            if (field == null) {
                return false;
            }
            field.setAccessible(true);
            field.set(target, source);
            Log.i("helper identifies as " + SHELL_PACKAGE);
            return true;
        } catch (Throwable t) {
            Log.w("could not set the helper identity: " + t);
            return false;
        }
    }

    /** Assigns {@link #SHELL_PACKAGE} to a named {@link String} field on {@code target} if present. */
    private static void setString(Context target, String name) {
        try {
            java.lang.reflect.Field field = field(target.getClass(), name);
            if (field == null) {
                return;
            }
            field.setAccessible(true);
            field.set(target, SHELL_PACKAGE);
        } catch (Throwable t) {
            Log.w("could not set " + name + ": " + t);
        }
    }

    /** Walks {@code type} and its superclasses to locate a declared field by name. */
    private static java.lang.reflect.Field field(Class<?> type, String name) {
        Class<?> at = type;
        while (at != null) {
            try {
                return at.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                at = at.getSuperclass();
            }
        }
        return null;
    }

    /** Obtains the system context via {@code ActivityThread.systemMain().getSystemContext()}. */
    private static Context viaSystemMain() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Method systemMain = thread.getDeclaredMethod("systemMain");
            systemMain.setAccessible(true);
            Object instance = systemMain.invoke(null);
            Method systemContext = thread.getDeclaredMethod("getSystemContext");
            systemContext.setAccessible(true);
            Context found = (Context) systemContext.invoke(instance);
            if (found != null) {
                Log.i("system context from ActivityThread.systemMain");
            }
            return found;
        } catch (Throwable t) {
            Log.w("ActivityThread.systemMain did not work: " + t);
            return null;
        }
    }

    /** Fallback that fetches or attaches {@code ActivityThread.currentActivityThread()} and reads its system context. */
    private static Context viaCurrentThread() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Method current = thread.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object instance = current.invoke(null);
            if (instance == null) {
                // No ActivityThread exists yet in this raw app_process; attach as a system thread.
                Method attach = thread.getDeclaredMethod("attach", boolean.class, long.class);
                attach.setAccessible(true);
                instance = thread.getDeclaredConstructor().newInstance();
                attach.invoke(instance, true, 0L);
            }
            Method systemContext = thread.getDeclaredMethod("getSystemContext");
            systemContext.setAccessible(true);
            Context found = (Context) systemContext.invoke(instance);
            if (found != null) {
                Log.i("system context from ActivityThread.currentActivityThread");
            }
            return found;
        } catch (Throwable t) {
            Log.w("ActivityThread.currentActivityThread did not work: " + t);
            return null;
        }
    }
}
