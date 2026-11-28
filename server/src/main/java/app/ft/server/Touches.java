package app.ft.server;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Tracks real physical touchscreen usage on the phone for {@link Power}'s auto-darken timer.
 *
 * <p>Prefers reading raw {@code /dev/input/event*} touchscreen devices directly; when permissions
 * prevent opening input nodes, falls back to polling {@code dumpsys power} while filtering out
 * timestamps produced by FT's own {@link Input} injections.
 */
public final class Touches {
    private static volatile long last = SystemClock.uptimeMillis();
    // Ring buffer of timestamps injected by Input so dumpsys power fallback can ignore them.
    private static final AtomicLongArray injectedTimes = new AtomicLongArray(256);
    private static final AtomicInteger injectedNext = new AtomicInteger();
    // Number of /dev/input/event* reader threads actively streaming physical touches.
    private static volatile int watching;
    private static boolean started;
    private static long askedAt;
    private static long usedAt = -1;
    private static boolean systemWorks = true;

    static {
        for (int i = 0; i < injectedTimes.length(); i++) {
            injectedTimes.set(i, -1);
        }
    }

    private Touches() {
    }

    /**
     * Returns milliseconds elapsed since the last physical touch or {@link #poke()}, or {@code -1}
     * if neither direct input watching nor {@code dumpsys power} is usable.
     *
     * @param limit auto-darken threshold used to trigger an immediate {@code dumpsys power} refresh
     *              before actually darkening the screen.
     */
    public static synchronized long idleMs(long limit) {
        long now = SystemClock.uptimeMillis();
        long ours = now - last;
        if (watching > 0) {
            return ours;
        }
        if (!systemWorks) {
            return -1;
        }
        long guess = usedAt < 0 ? ours : Math.min(ours, now - usedAt);
        // Throttle dumpsys power queries to every 5s unless our cached idle time is about to trip limit.
        if (now - askedAt >= 5000 || guess > limit) {
            askedAt = now;
            long seen = systemUsedAt();
            if (seen < 0) {
                systemWorks = false;
                Log.w("cannot tell when the phone was last used, it stays lit until the power button");
                return -1;
            }
            if (!ours(seen)) {
                usedAt = Math.max(usedAt, seen);
            }
        }
        long at = SystemClock.uptimeMillis();
        return usedAt < 0 ? at - last : Math.min(at - last, at - usedAt);
    }

    /** Records an {@link SystemClock#uptimeMillis()} timestamp of an FT-injected input event. */
    public static void injected(long at) {
        injectedTimes.set(injectedNext.getAndIncrement() & 255, at);
    }

    /** Returns {@code true} if {@code seen} matches a recently injected FT event timestamp. */
    private static boolean ours(long seen) {
        for (int i = 0; i < injectedTimes.length(); i++) {
            if (injectedTimes.get(i) == seen) {
                return true;
            }
        }
        return false;
    }

    /** Parses {@code lastUserActivityTime} for display group 0 from {@code dumpsys power}. */
    private static long systemUsedAt() {
        String out = Apps.shell("dumpsys power");
        if (out == null) {
            return -1;
        }
        int group = out.indexOf("groupId: 0");
        int at = out.indexOf("lastUserActivityTime=", Math.max(group, 0));
        if (at < 0) {
            return -1;
        }
        int open = out.indexOf('(', at);
        int line = out.indexOf('\n', at);
        if (open < 0 || (line >= 0 && open > line)) {
            return -1;
        }
        try {
            return Long.parseLong(out.substring(at + "lastUserActivityTime=".length(), open).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Returns milliseconds since the last recorded touch or {@link #poke()}. */
    public static long sincePoke() {
        return SystemClock.uptimeMillis() - last;
    }

    /** Marks the phone screen as actively used right now (e.g. when re-lit by the power button). */
    public static void poke() {
        last = SystemClock.uptimeMillis();
    }

    /** Discovers touchscreen input nodes and starts daemon reader threads once. */
    public static synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        List<String> screens = screens();
        if (screens.isEmpty()) {
            Log.i("found no touch screen to watch, asking the system when the phone was last used instead");
            return;
        }
        for (String path : screens) {
            Thread reader = new Thread(() -> watch(path));
            reader.setDaemon(true);
            reader.setName("ft-touches");
            reader.start();
        }
    }

    /** Blocking read loop on a {@code /dev/input/event*} node that bumps {@link #last} on any activity. */
    private static void watch(String path) {
        byte[] buffer = new byte[4096];
        try (FileInputStream in = new FileInputStream(path)) {
            synchronized (Touches.class) {
                watching++;
            }
            Log.i("watching " + path + " for the phone being used");
            while (in.read(buffer) > 0) {
                last = SystemClock.uptimeMillis();
            }
        } catch (Throwable t) {
            Log.i("cannot watch " + path + " (" + t.getMessage() + "), asking the system when the phone was last used instead");
        } finally {
            synchronized (Touches.class) {
                if (watching > 0) {
                    watching--;
                }
            }
        }
    }

    /**
     * Locates touchscreen {@code /dev/input/event*} paths via {@code getevent -lp}
     * ({@code ABS_MT_POSITION_X}) or {@code /proc/bus/input/devices} ({@code INPUT_PROP_DIRECT}).
     */
    private static List<String> screens() {
        List<String> out = new ArrayList<>();
        String listing = Apps.shell("getevent -lp");
        if (listing != null) {
            String device = null;
            for (String line : listing.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("add device")) {
                    int at = trimmed.indexOf("/dev/input/");
                    device = at >= 0 ? trimmed.substring(at).trim() : null;
                } else if (device != null && trimmed.startsWith("ABS_MT_POSITION_X")) {
                    out.add(device);
                    device = null;
                }
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/bus/input/devices"))) {
            String handler = null;
            boolean touch = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    if (handler != null && touch) {
                        out.add("/dev/input/" + handler);
                    }
                    handler = null;
                    touch = false;
                } else if (line.startsWith("H: Handlers=")) {
                    for (String part : line.substring(12).trim().split("\\s+")) {
                        if (part.startsWith("event")) {
                            handler = part;
                        }
                    }
                } else if (line.startsWith("B: PROP=")) {
                    try {
                        // Bit 1 (0x2) is INPUT_PROP_DIRECT, identifying direct-touch screens.
                        touch = (Long.parseLong(line.substring(8).trim().split("\\s+")[0], 16) & 0x2) != 0;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (handler != null && touch) {
                out.add("/dev/input/" + handler);
            }
        } catch (Throwable t) {
            Log.w("cannot list input devices: " + t);
        }
        return out;
    }
}
