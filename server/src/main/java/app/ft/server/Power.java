package app.ft.server;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Manages the phone's wake state and physical panel power mode while apps run on virtual displays.
 *
 * <p>Holding a wake lock prevents Android from suspending virtual displays, while toggling
 * {@code SurfaceControl}/{@code DisplayControl} display power modes lets the phone's own screen
 * stay dark (or auto-darken after inactivity) without putting the device to sleep.
 */
public final class Power {
    // SurfaceControl.POWER_MODE_* constants.
    private static final int OFF = 0;
    private static final int NORMAL = 2;
    // Legacy PowerManager.SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP flags.
    private static final int SCREEN_BRIGHT = 10;
    private static final int ACQUIRE_CAUSES_WAKEUP = 0x10000000;
    // PowerManager.GO_TO_SLEEP_REASON_* constants that represent system-initiated (non-power-key) sleeps.
    private static final int SLEEP_DEVICE_ADMIN = 1;
    private static final int SLEEP_LID_SWITCH = 3;
    private static final int SLEEP_ACCESSIBILITY = 7;
    private static final int SLEEP_INATTENTIVE = 9;
    private static final int SLEEP_DEVICE_FOLD = 13;

    private static PowerManager.WakeLock awake;
    private static boolean managing;
    private static boolean autoDark;
    private static boolean dark;
    private static boolean refused;
    private static boolean guarding;
    private static long timeoutMs = 30_000L;
    private static Thread guard;
    private static Class<?> displayControl;
    private static boolean displayControlTried;

    private Power() {
    }

    /** Acquires or releases the non-reference-counted {@code FT:panes} wake lock. */
    public static synchronized boolean keepAwake(boolean on) {
        try {
            if (on) {
                if (awake == null) {
                    PowerManager pm = (PowerManager) Sys.context().getSystemService(Context.POWER_SERVICE);
                    if (pm == null) {
                        return false;
                    }
                    awake = pm.newWakeLock(SCREEN_BRIGHT | ACQUIRE_CAUSES_WAKEUP, "FT:panes");
                    awake.setReferenceCounted(false);
                }
                if (!awake.isHeld()) {
                    awake.acquire();
                    Log.i("holding the phone awake while apps run on the car");
                }
                return true;
            }
            if (awake != null && awake.isHeld()) {
                awake.release();
                Log.i("letting the phone sleep again");
            }
            return true;
        } catch (Throwable t) {
            Log.w("could not hold the phone awake: " + t);
            return false;
        }
    }

    /** Reflectively invokes {@code PowerManager.wakeUp} across Android API signature variants. */
    public static boolean wakeUp() {
        try {
            PowerManager pm = (PowerManager) Sys.context().getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return false;
            }
            for (Method method : PowerManager.class.getMethods()) {
                if (!method.getName().equals("wakeUp")) {
                    continue;
                }
                Class<?>[] types = method.getParameterTypes();
                method.setAccessible(true);
                long now = SystemClock.uptimeMillis();
                if (types.length == 1) {
                    method.invoke(pm, now);
                    return true;
                }
                if (types.length == 3 && types[1] == int.class) {
                    method.invoke(pm, now, 0, "FT");
                    return true;
                }
                if (types.length == 2 && types[1] == String.class) {
                    method.invoke(pm, now, "FT");
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w("could not wake the phone: " + t);
        }
        return false;
    }

    /**
     * Switches phone screen control: {@code true} releases management back to Android, while
     * {@code false} manages the screen in auto-dark mode.
     */
    public static synchronized boolean screen(boolean on) {
        if (on) {
            return release();
        }
        return manage(true);
    }

    /**
     * Enters managed screen mode (keeping the CPU awake and running the guard thread).
     *
     * @param darkenByItself {@code true} to darken immediately and re-darken after idle timeout;
     *                       {@code false} to stay lit until the power button is pressed.
     */
    public static synchronized boolean manage(boolean darkenByItself) {
        if (!keepAwake(true)) {
            release();
            return false;
        }
        managing = true;
        autoDark = darkenByItself;
        refused = false;
        startGuard();
        if (autoDark) {
            return darken("apps run on the car");
        }
        if (dark) {
            light("screen mode changed");
        }
        Touches.poke();
        Log.i("phone screen stays on while apps run, the power button darkens it");
        return true;
    }

    /**
     * Handles a sleep/power-key notification while screen management is active.
     *
     * @return the resulting {@code dark} state ({@code false} if not currently managing).
     */
    public static synchronized boolean powerKey() {
        if (!managing) {
            return false;
        }
        int reason = lastSleepReason();
        // System-triggered sleeps (e.g. lid/fold/admin) should keep the panel dark rather than toggling it on.
        if (reason == SLEEP_DEVICE_ADMIN || reason == SLEEP_LID_SWITCH
            || reason == SLEEP_ACCESSIBILITY || reason == SLEEP_INATTENTIVE || reason == SLEEP_DEVICE_FOLD) {
            if (dark) {
                setPowerMode(false);
                Log.i("the phone went to sleep by itself (reason " + reason + "), its screen stays dark");
            } else {
                darken("the phone going to sleep by itself (reason " + reason + ")");
            }
            return dark;
        }
        if (dark) {
            light("the power button");
        } else {
            darken("the power button");
        }
        return dark;
    }

    /** Queries {@code IPowerManager.getLastSleepReason()} via {@code PowerManager.mService}. */
    private static int lastSleepReason() {
        try {
            PowerManager pm = (PowerManager) Sys.context().getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return -1;
            }
            Field field = PowerManager.class.getDeclaredField("mService");
            field.setAccessible(true);
            Object service = field.get(pm);
            Method method = Class.forName("android.os.IPowerManager").getMethod("getLastSleepReason");
            method.setAccessible(true);
            return (Integer) method.invoke(service);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Exits managed screen mode, restoring the physical panel or waking via {@code KEYCODE_WAKEUP}. */
    private static boolean release() {
        boolean was = managing;
        boolean wasDark = dark;
        managing = false;
        Boolean back = wasDark ? setPowerMode(true) : Boolean.TRUE;
        dark = wasDark && !Boolean.TRUE.equals(back);
        if (!Boolean.TRUE.equals(back)) {
            Apps.shell("input keyevent 224");
        }
        if (was) {
            Log.i("phone screen given back" + (!Boolean.TRUE.equals(back) ? " (not through the display, asking the system)" : ""));
        }
        return Boolean.TRUE.equals(back);
    }

    /** Turns the physical panel back on and resets the idle timer. */
    private static void light(String why) {
        dark = false;
        Touches.poke();
        Boolean back = setPowerMode(true);
        if (back == null) {
            Apps.shell("input keyevent 224");
        }
        Log.i("phone screen on for " + why + (autoDark ? ", dark again after " + timeoutMs / 1000 + "s untouched" : ""));
    }

    /** Turns off the physical panel while keeping the wake lock and virtual displays running. */
    private static boolean darken(String why) {
        Boolean off = setPowerMode(false);
        if (off == null || !off) {
            if (!refused) {
                Log.w("this phone will not let FT darken the screen, leaving it on");
            }
            refused = true;
            dark = false;
            return false;
        }
        refused = false;
        dark = true;
        Log.i("phone screen dark for " + why + ", the power button brings it back");
        return true;
    }

    /** Reads {@code screen_off_timeout} from system settings, clamped between 15s and 10m (30s fallback). */
    private static long screenTimeout() {
        String out = Apps.shell("settings get system screen_off_timeout");
        try {
            long ms = Long.parseLong(out == null ? "" : out.trim());
            return Math.max(15_000L, Math.min(ms, 600_000L));
        } catch (NumberFormatException ignored) {
            return 30_000L;
        }
    }

    /**
     * Starts the {@code ft-screen-guard} daemon thread if not already running.
     *
     * <p>Every second, it either re-asserts {@code POWER_MODE_OFF} while {@code dark} (in case the
     * system attempts to re-light the panel) or darkens the screen once {@link Touches} reports
     * inactivity exceeding {@link #timeoutMs}.
     */
    private static void startGuard() {
        if (guarding) {
            return;
        }
        guarding = true;
        guard = new Thread(() -> {
            try {
                Touches.start();
                long timeout = screenTimeout();
                synchronized (Power.class) {
                    timeoutMs = timeout;
                }
                while (true) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException stop) {
                        synchronized (Power.class) {
                            guarding = false;
                        }
                        return;
                    }
                    boolean check;
                    long limit;
                    synchronized (Power.class) {
                        if (!managing) {
                            guarding = false;
                            return;
                        }
                        check = autoDark && !dark && !refused;
                        limit = timeoutMs;
                    }
                    // Query Touches outside Power.class lock because dumpsys power can block briefly.
                    long idle = check ? Touches.idleMs(limit) : -1;
                    synchronized (Power.class) {
                        if (!managing) {
                            guarding = false;
                            return;
                        }
                        if (dark) {
                            setPowerMode(false);
                        } else if (autoDark && !refused && idle >= 0 && Math.min(idle, Touches.sincePoke()) > timeoutMs) {
                            darken("the phone going " + timeoutMs / 1000 + "s untouched");
                        }
                    }
                }
            } catch (RuntimeException | Error e) {
                synchronized (Power.class) {
                    guarding = false;
                }
                throw e;
            }
        });
        guard.setDaemon(true);
        guard.setName("ft-screen-guard");
        guard.start();
    }

    /**
     * Sets the physical display power mode via {@code SurfaceControl.setDisplayPowerMode}.
     *
     * @return {@code Boolean.TRUE} if applied to at least one token, {@code Boolean.FALSE} if no
     *         display tokens were found, or {@code null} if the API is unavailable or threw.
     */
    private static Boolean setPowerMode(boolean on) {
        try {
            Class<?> control = Class.forName("android.view.SurfaceControl");
            Method setMode = null;
            for (Method method : control.getDeclaredMethods()) {
                if (method.getName().equals("setDisplayPowerMode") && method.getParameterTypes().length == 2) {
                    setMode = method;
                    break;
                }
            }
            if (setMode == null) {
                return null;
            }
            setMode.setAccessible(true);
            boolean any = false;
            for (IBinder token : tokens(control)) {
                setMode.invoke(null, token, on ? NORMAL : OFF);
                any = true;
            }
            return any;
        } catch (Throwable t) {
            Log.w("could not set the display power mode: " + t);
            return null;
        }
    }

    /** Collects physical display binder tokens, falling through Android 13/14+ and legacy APIs. */
    private static List<IBinder> tokens(Class<?> control) {
        List<IBinder> out = new ArrayList<>();
        Long only = mainPanel();
        physical(control, only, out);
        if (out.isEmpty()) {
            // Android 14+ moved getPhysicalDisplayIds/Token from SurfaceControl to DisplayControl.
            Class<?> moved = displayControl();
            if (moved != null) {
                physical(moved, only, out);
            }
        }
        if (out.isEmpty()) {
            try {
                Method internal = control.getDeclaredMethod("getInternalDisplayToken");
                internal.setAccessible(true);
                IBinder found = (IBinder) internal.invoke(null);
                if (found != null) {
                    out.add(found);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** Populates {@code out} with physical display tokens from {@code owner}, restricted to {@code only} if matched. */
    private static void physical(Class<?> owner, Long only, List<IBinder> out) {
        try {
            Method ids = owner.getDeclaredMethod("getPhysicalDisplayIds");
            ids.setAccessible(true);
            Method token = owner.getDeclaredMethod("getPhysicalDisplayToken", long.class);
            token.setAccessible(true);
            long[] list = (long[]) ids.invoke(null);
            boolean known = false;
            for (long id : list) {
                if (only != null && id == only) {
                    known = true;
                }
            }
            for (long id : list) {
                if (known && id != only) {
                    continue;
                }
                IBinder found = (IBinder) token.invoke(null, id);
                if (found != null) {
                    out.add(found);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Resolves the physical display ID of {@link Display#DEFAULT_DISPLAY} so external panels are untouched. */
    private static Long mainPanel() {
        try {
            DisplayManager manager = (DisplayManager) Sys.context().getSystemService(Context.DISPLAY_SERVICE);
            Display main = manager.getDisplay(Display.DEFAULT_DISPLAY);
            Object address = Display.class.getMethod("getAddress").invoke(main);
            return (Long) address.getClass().getMethod("getPhysicalDisplayId").invoke(address);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Dynamically loads {@code com.android.server.display.DisplayControl} and {@code libandroid_servers}
     * from {@code SYSTEMSERVERCLASSPATH} on Android 14+ (API 34+).
     */
    private static Class<?> displayControl() {
        if (displayControlTried || Build.VERSION.SDK_INT < 34) {
            return displayControl;
        }
        displayControlTried = true;
        String path = System.getenv("SYSTEMSERVERCLASSPATH");
        if (path == null || path.isEmpty()) {
            path = "/system/framework/services.jar";
        }
        try {
            Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method create = factory.getDeclaredMethod("createClassLoader", String.class, String.class, String.class,
                ClassLoader.class, int.class, boolean.class, String.class);
            create.setAccessible(true);
            ClassLoader loader = (ClassLoader) create.invoke(null, path, null, null,
                ClassLoader.getSystemClassLoader(), 0, true, null);
            Class<?> found = loader.loadClass("com.android.server.display.DisplayControl");
            // DisplayControl's JNI methods live in libandroid_servers, bound to its defining classloader.
            Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            load.setAccessible(true);
            load.invoke(Runtime.getRuntime(), found, "android_servers");
            displayControl = found;
            Log.i("reaching the phone screen through the display service");
        } catch (Throwable t) {
            Log.w("could not reach the phone screen through the display service: " + t);
        }
        return displayControl;
    }
}
