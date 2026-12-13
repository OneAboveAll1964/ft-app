package app.ft.server;

import android.content.Context;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * Injects synthetic touch and key events onto targeted virtual displays via hidden input APIs.
 *
 * <p>Uses {@code InputManagerGlobal} (Android 14+) or {@link Context#INPUT_SERVICE} with
 * {@code InputEvent.setDisplayId(int)} and {@code injectInputEvent(InputEvent, int)}.
 */
public final class Input {
    // InputManager.INJECT_INPUT_EVENT_MODE_ASYNC: return immediately without waiting for dispatch.
    private static final int ASYNC = 0;

    private static Object manager;
    private static Method inject;
    private static Method setDisplay;
    private static boolean looked;

    private Input() {
    }

    /**
     * Lazily resolves the input manager and reflection handles needed for event injection.
     *
     * @return {@code true} if event injection is available on this device.
     */
    public static synchronized boolean ready() {
        if (looked) {
            return inject != null && manager != null;
        }
        looked = true;
        try {
            setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
            setDisplay.setAccessible(true);
        } catch (Throwable t) {
            Log.w("no setDisplayId on this Android: " + t);
        }
        manager = global();
        if (manager == null) {
            manager = Sys.context().getSystemService(Context.INPUT_SERVICE);
        }
        if (manager == null) {
            Log.w("no input manager");
            return false;
        }
        for (Method method : manager.getClass().getMethods()) {
            if (method.getName().equals("injectInputEvent") && method.getParameterTypes().length == 2) {
                method.setAccessible(true);
                inject = method;
                break;
            }
        }
        if (inject == null) {
            Log.w("no injectInputEvent on " + manager.getClass().getName());
            return false;
        }
        Log.i("input ready through " + manager.getClass().getSimpleName());
        return true;
    }

    /** Looks up {@code android.hardware.input.InputManagerGlobal#getInstance()} added in Android 14. */
    private static Object global() {
        try {
            Class<?> type = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = type.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            return getInstance.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Injects a touchscreen {@link MotionEvent} onto the specified display.
     *
     * @param displayId target display ID, or negative to omit explicit display routing.
     * @param action    {@link MotionEvent} action (e.g. {@link MotionEvent#ACTION_DOWN}).
     * @param x         horizontal coordinate in display pixels.
     * @param y         vertical coordinate in display pixels.
     * @param downTime  original gesture down timestamp in {@link SystemClock#uptimeMillis()}, or
     *                  {@code <= 0} to use the current uptime.
     * @return {@code true} if the event was accepted for injection.
     */
    public static boolean touch(int displayId, int action, float x, float y, long downTime) {
        return touch(displayId, action, new float[]{x}, new float[]{y}, new int[]{0}, downTime);
    }

    static boolean touch(int displayId, int action, float[] xs, float[] ys, int[] ids, long downTime) {
        if (!ready()) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[ids.length];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[ids.length];
        for (int i = 0; i < ids.length; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = ids[i];
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xs[i];
            coords[i].y = ys[i];
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        MotionEvent event = MotionEvent.obtain(downTime <= 0 ? now : downTime, now, action,
                ids.length, props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        boolean sent = send(event, displayId);
        event.recycle();
        return sent;
    }

    /**
     * Injects a virtual keyboard {@link KeyEvent} onto the specified display.
     *
     * @param displayId target display ID, or negative to omit explicit display routing.
     * @param action    {@link KeyEvent#ACTION_DOWN} or {@link KeyEvent#ACTION_UP}.
     * @param keyCode   Android key code to dispatch.
     * @return {@code true} if the event was accepted for injection.
     */
    public static boolean key(int displayId, int action, int keyCode) {
        if (!ready()) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, action, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD);
        return send(event, displayId);
    }

    /** Routes {@code event} to {@code displayId} and records its timestamp so idle checks ignore it. */
    private static boolean send(InputEvent event, int displayId) {
        try {
            if (setDisplay != null && displayId >= 0) {
                setDisplay.invoke(event, displayId);
            }
            // Record before injecting so Touches can filter out our own synthetic user activity.
            Touches.injected(event.getEventTime());
            Object result = inject.invoke(manager, event, ASYNC);
            return !(result instanceof Boolean) || (Boolean) result;
        } catch (Throwable t) {
            Log.w("could not inject: " + t);
            return false;
        }
    }
}
