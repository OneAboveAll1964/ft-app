package app.ft.carlife

import android.os.Build
import java.lang.reflect.Field

internal object TestBuild {
    private val unsafeClass = Class.forName("sun.misc.Unsafe")
    private val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    private val base = unsafeClass.getMethod("staticFieldBase", Field::class.java)
    private val offset = unsafeClass.getMethod("staticFieldOffset", Field::class.java)
    private val putObject = unsafeClass.getMethod("putObject", Any::class.java, Long::class.javaPrimitiveType, Any::class.java)

    fun fill() {
        val strings = listOf("BOARD", "BOOTLOADER", "BRAND", "DEVICE", "DISPLAY", "FINGERPRINT", "HARDWARE", "HOST",
            "ID", "MANUFACTURER", "MODEL", "PRODUCT", "SERIAL", "TAGS", "TYPE", "USER")
        for (name in strings) put(Build::class.java, name, "test")
        put(Build::class.java, "SUPPORTED_ABIS", arrayOf("arm64-v8a"))
        for (name in listOf("RELEASE", "INCREMENTAL", "CODENAME", "SDK")) put(Build.VERSION::class.java, name, "test")
    }

    private fun put(owner: Class<*>, name: String, value: Any) {
        val field = runCatching { owner.getField(name) }.getOrNull() ?: return
        putObject.invoke(unsafe, base.invoke(unsafe, field), offset.invoke(unsafe, field), value)
    }
}
