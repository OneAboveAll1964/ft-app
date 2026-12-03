package app.ft.server;

/**
 * Dual-destination logger for {@code ft-server} that writes to Android's logcat and {@code stdout}.
 *
 * <p>Writing to {@code System.out} ensures messages are captured directly by the launching ADB/shell
 * session in addition to {@code logcat}.
 */
public final class Log {
    private static final String TAG = "FT/Server";

    private Log() {
    }

    /** Logs an informational message to logcat and stdout. */
    public static void i(String message) {
        android.util.Log.i(TAG, message);
        System.out.println("[ft-server] " + message);
    }

    /** Logs a warning message to logcat and stdout. */
    public static void w(String message) {
        android.util.Log.w(TAG, message);
        System.out.println("[ft-server] WARN " + message);
    }

    /** Logs an error message and stack trace to logcat and stdout. */
    public static void e(String message, Throwable error) {
        android.util.Log.e(TAG, message, error);
        System.out.println("[ft-server] ERROR " + message + ": " + error);
        error.printStackTrace(System.out);
    }
}
