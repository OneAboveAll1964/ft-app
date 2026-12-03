package app.ft.server;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Process;

/**
 * {@link ContextWrapper} that masquerades as {@link Sys#SHELL_PACKAGE} ({@code com.android.shell}).
 *
 * <p>Hidden Android system APIs (such as {@code DisplayManager.createVirtualDisplay}) validate the
 * caller's package name and {@link AttributionSource} against the shell UID when running from an
 * {@code app_process} helper. Wrapping the system context lets those checks pass.
 */
public final class FakeContext extends ContextWrapper {
    private static FakeContext instance;

    /** Returns the singleton {@link FakeContext} backed by {@link Sys#context()}. */
    public static synchronized FakeContext get() {
        if (instance == null) {
            instance = new FakeContext(Sys.context());
        }
        return instance;
    }

    private FakeContext(Context base) {
        super(base);
    }

    @Override
    public String getPackageName() {
        return Sys.SHELL_PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return Sys.SHELL_PACKAGE;
    }

    @Override
    public AttributionSource getAttributionSource() {
        if (Build.VERSION.SDK_INT >= 31) {
            // Match the helper's actual UID with the shell package name expected by system services.
            return new AttributionSource.Builder(Process.myUid())
                .setPackageName(Sys.SHELL_PACKAGE)
                .build();
        }
        return super.getAttributionSource();
    }

    @Override
    public Context getApplicationContext() {
        // Keep callers on this wrapper instead of unwrapping back to the raw system context.
        return this;
    }
}
