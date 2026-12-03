package app.ft.server;

import android.os.Bundle;
import android.os.Looper;
import android.view.Surface;

import java.util.HashMap;
import java.util.Map;

/**
 * Entry point for the privileged {@code ft-server} helper launched via {@code app_process}.
 *
 * <p>Supports two modes via {@code key=value} CLI arguments:
 * <ul>
 *   <li>{@code selftest=...}: runs a standalone diagnostic check without mutating system settings.</li>
 *   <li>Normal daemon mode ({@code token=...}): cleans up stale state, connects the binder {@link Bridge}
 *       to the app's {@code .supercast} provider, and enters {@link Looper#loop()}.</li>
 * </ul>
 */
public final class Main {
    private Main() {
    }

    /**
     * Initializes the helper process, connects to the host app bridge, and runs the main looper.
     *
     * @param args {@code key=value} options such as {@code token}, {@code pkg}, or {@code selftest}.
     */
    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> Log.e("helper crashed on " + thread.getName(), error));
        try {
            Map<String, String> options = options(args);
            if (options.containsKey("selftest")) {
                // Avoid modifying global display/window settings during a diagnostic run.
                Apps.leaveSystemAlone = true;
                Sys.context();
                Commands check = new Commands("self", null);
                Bundle request = new Bundle();
                request.putString("token", "self");
                request.putString("do", "selftest");
                request.putString("package", options.getOrDefault("package", "com.android.settings"));
                if (options.containsKey("shot")) request.putString("shot", options.get("shot"));
                if (options.containsKey("wake")) request.putBoolean("wake", true);
                Bundle answer = check.binder().call(request);
                Log.i("selftest display=" + (answer == null ? "none" : answer.getInt("display", -1))
                    + " launched=" + (answer != null && answer.getBoolean("launched"))
                    + " input=" + (answer != null && answer.getBoolean("input"))
                    + " drawn=" + (answer != null && answer.getBoolean("drawn")));
                Thread.sleep(Long.parseLong(options.getOrDefault("hold", "3000")));
                Log.i("selftest done");
                return;
            }
            String token = options.get("token");
            if (token == null || token.isEmpty()) {
                Log.w("no token given, refusing to start");
                return;
            }
            Sys.context();
            // Restore any system overrides left behind if a previous helper instance died abruptly.
            Apps.undoLeftovers();
            String pkg = options.getOrDefault("pkg", "app.ft");
            Apps.ourselves = pkg;
            Bridge bridge = new Bridge(token, pkg + ".supercast");
            Commands commands = new Commands(token, bridge);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                Log.i("helper going away, giving the phone screen back");
                commands.shutdown();
            }));
            if (!bridge.connect(commands.binder())) {
                return;
            }
            commands.watch(bridge);
            Log.i("ft-server ready");
            Looper.loop();
        } catch (Throwable t) {
            Log.e("helper could not start", t);
        }
    }

    /** Parses {@code key=value} CLI arguments into a map, ignoring entries without {@code =}. */
    private static Map<String, String> options(String[] args) {
        Map<String, String> out = new HashMap<>();
        for (String arg : args) {
            int split = arg.indexOf('=');
            if (split > 0) {
                out.put(arg.substring(0, split), arg.substring(split + 1));
            }
        }
        return out;
    }
}
