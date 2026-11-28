package app.ft.server;

import android.os.Bundle;
import android.os.IBinder;

/**
 * Establishes the Binder handshake from the privileged helper process back to the FT app
 * via its {@code ContentProvider} and forwards asynchronous server events.
 */
public final class Bridge {
    private static final String GET_CLIENT = "getClient";

    private final String token;
    private final String authority;
    private IFtClient client;

    public Bridge(String token, String authority) {
        this.token = token;
        this.authority = authority;
    }

    public IFtClient client() {
        return client;
    }

    /**
     * Authenticates with {@link #authority} using {@link #token}, retrieves the {@link IFtClient}
     * binder, and registers {@code server} so FT can invoke privileged commands.
     */
    public boolean connect(IFtServer server) {
        try {
            Bundle extras = new Bundle();
            extras.putString("token", token);
            Bundle answer = Providers.call(authority, GET_CLIENT, extras);
            if (answer == null) {
                Log.w("FT refused the bridge (wrong token, or FT is not running)");
                return false;
            }
            IBinder binder = answer.getBinder("client");
            if (binder == null) {
                Log.w("FT answered without a bridge");
                return false;
            }
            client = IFtClient.Stub.asInterface(binder);
            client.onServer(server, token);
            Log.i("connected to FT");
            return true;
        } catch (Throwable t) {
            // Unwrap wrapper exceptions (e.g. InvocationTargetException) to log the root failure cause.
            Throwable cause = t;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            Log.e("could not reach FT", cause);
            return false;
        }
    }

    /** Sends a named event bundle back to the connected FT client, if available. */
    public void event(String name, Bundle extra) {
        IFtClient target = client;
        if (target == null) {
            return;
        }
        Bundle event = extra == null ? new Bundle() : extra;
        event.putString("event", name);
        try {
            target.onEvent(event);
        } catch (Throwable t) {
            Log.w("could not tell FT about " + name + ": " + t);
        }
    }
}
