package app.ft.projection

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * Hosts AndroidX [LifecycleOwner], [ViewModelStoreOwner], and [SavedStateRegistryOwner] state
 * for a virtual-display [CarPresentation] so Compose UI trees have a valid lifecycle outside an Activity.
 */
class PresentationOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val controller = SavedStateRegistryController.create(this)

    init {
        controller.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

    /** Advances the presentation lifecycle to [Lifecycle.State.RESUMED]. */
    fun resume() { registry.currentState = Lifecycle.State.RESUMED }

    /** Moves the presentation lifecycle back to [Lifecycle.State.STARTED] if currently active. */
    fun pause() { if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) registry.currentState = Lifecycle.State.STARTED }

    /** Destroys the presentation lifecycle and clears any retained ViewModels. */
    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        store.clear()
    }
}

/**
 * [Presentation] window rendered onto the car's virtual [display] hosting the Jetpack Compose [content].
 */
class CarPresentation(
    context: Context,
    display: Display,
    private val content: @Composable () -> Unit
) : Presentation(context, display) {
    private val owner = PresentationOwner()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Attach ViewTree owners directly to decorView because Presentation has no ComponentActivity.
            w.decorView.setViewTreeLifecycleOwner(owner)
            w.decorView.setViewTreeViewModelStoreOwner(owner)
            w.decorView.setViewTreeSavedStateRegistryOwner(owner)
        }
        val view = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent { content() }
        }
        setContentView(view)
    }

    override fun onStart() {
        super.onStart()
        owner.resume()
    }

    override fun onStop() {
        owner.pause()
        super.onStop()
    }

    /** Dismisses the presentation window and tears down its [PresentationOwner]. */
    fun destroy() {
        runCatching { dismiss() }
        owner.destroy()
    }
}
