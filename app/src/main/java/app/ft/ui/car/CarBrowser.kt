package app.ft.ui.car

import app.ft.ui.theme.ownDirection
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.URI
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.ft.core.DiagLog
import androidx.compose.ui.res.stringResource
import app.ft.R
import androidx.compose.foundation.layout.absolutePadding

// Reports focus changes on editable DOM elements back to FTNative so CarKeyboard opens automatically.
private const val FOCUS_WATCH_JS = """
(function(){
  if (window.__ftKb) return; window.__ftKb = 1;
  function editable(t){ return t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable); }
  document.addEventListener('focusin', function(e){ if (editable(e.target)) FTNative.onField(true); }, true);
  document.addEventListener('focusout', function(){ FTNative.onField(false); }, true);
  if (editable(document.activeElement)) FTNative.onField(true);
})();
"""

// Simulates an Enter key press on the active web input and submits its enclosing form if present.
private const val ENTER_JS = """
(function(){
  var e = document.activeElement; if (!e) return;
  ['keydown','keypress','keyup'].forEach(function(t){
    e.dispatchEvent(new KeyboardEvent(t, {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
  });
  var f = e.form; if (f) { try { f.requestSubmit ? f.requestSubmit() : f.submit(); } catch (x) {} }
})();
"""

private fun insertJs(text: String): String {
    val esc = text.replace("\\", "\\\\").replace("'", "\\'")
    return "document.execCommand('insertText', false, '$esc');"
}

private fun hostOf(url: String?): String =
    runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"

private fun webErrorLabel(code: Int, description: CharSequence?): String = when (code) {
    WebViewClient.ERROR_UNKNOWN -> "unknown error"
    WebViewClient.ERROR_HOST_LOOKUP -> "host lookup failed"
    WebViewClient.ERROR_AUTHENTICATION -> "authentication failed"
    WebViewClient.ERROR_PROXY_AUTHENTICATION -> "proxy authentication failed"
    WebViewClient.ERROR_CONNECT -> "connection failed"
    WebViewClient.ERROR_IO -> "network I/O error"
    WebViewClient.ERROR_TIMEOUT -> "timed out"
    WebViewClient.ERROR_UNSUPPORTED_SCHEME -> "unsupported URL scheme"
    WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "SSL handshake failed"
    WebViewClient.ERROR_BAD_URL -> "malformed URL"
    WebViewClient.ERROR_FILE_NOT_FOUND -> "file not found"
    WebViewClient.ERROR_TOO_MANY_REQUESTS -> "too many requests"
    else -> description?.toString()?.takeIf { it.isNotBlank() } ?: "error $code"
}

/**
 * Stateful [WebView] wrapper preserved across Compose navigation between car views.
 * Manages address/search navigation, HTML5 fullscreen video overlays, and web input focus tracking.
 */
class WebPage(val startUrl: String, val searchTemplate: String = "https://duckduckgo.com/?q=%s") {
    private var web: WebView? = null
    val title = mutableStateOf("")
    val progress = mutableIntStateOf(100)
    val fullscreen = mutableStateOf<View?>(null)
    val field = mutableStateOf(false)
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private val main = Handler(Looper.getMainLooper())

    val view: WebView? get() = web

    /** Returns the existing [WebView] (reparented if needed) or creates and configures a new one. */
    @SuppressLint("SetJavaScriptEnabled")
    fun webView(context: Context): WebView {
        web?.let { w ->
            // Detach from any previous AndroidView container before Compose re-attaches it.
            (w.parent as? ViewGroup)?.removeView(w)
            return w
        }
        val w = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = false
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun onField(focused: Boolean) {
                    // JavascriptInterface runs on a WebView background thread; hop to main for Compose state.
                    main.post { field.value = focused }
                }
            }, "FTNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
                override fun onPageFinished(view: WebView?, url: String?) {
                    view?.evaluateJavascript(FOCUS_WATCH_JS, null)
                }
                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val code = error?.errorCode ?: ERROR_UNKNOWN
                        val label = webErrorLabel(code, error?.description)
                        DiagLog.w("Car", "Car browser failed to load main page ($label) | host=${hostOf(request.url?.toString())} code=$code")
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) { this@WebPage.progress.intValue = newProgress }
                override fun onReceivedTitle(view: WebView?, t: String?) { this@WebPage.title.value = t.orEmpty() }
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (fullscreen.value != null) fullscreenCallback?.onCustomViewHidden()
                    fullscreen.value = view
                    fullscreenCallback = callback
                    DiagLog.i("Car", "Entered fullscreen HTML5 video overlay in car browser; page remains active underneath | startHost=${hostOf(startUrl)}")
                }
                override fun onHideCustomView() {
                    clearFullscreen(notify = false)
                }
            }
            DiagLog.i("Car", "Created car browser WebView and started loading initial page | startHost=${hostOf(startUrl)}")
            loadUrl(startUrl)
        }
        web = w
        return w
    }

    /** Exits fullscreen video or navigates back in history; returns false if already at the start. */
    fun back(): Boolean {
        if (fullscreen.value != null) {
            leaveFullscreen()
            return true
        }
        val w = web ?: return false
        if (!w.canGoBack()) return false
        w.goBack()
        return true
    }

    /** Dismisses the active HTML5 fullscreen custom view and notifies WebChromeClient. */
    fun leaveFullscreen() {
        clearFullscreen(notify = true)
    }

    private fun clearFullscreen(notify: Boolean) {
        val wasFullscreen = fullscreen.value != null
        val cb = fullscreenCallback
        fullscreenCallback = null
        fullscreen.value = null
        if (wasFullscreen) {
            DiagLog.i("Car", "Exited fullscreen HTML5 video overlay in car browser | startHost=${hostOf(startUrl)}")
        }
        if (notify) runCatching { cb?.onCustomViewHidden() }
    }

    /** Resumes the WebView when the browser screen becomes visible. */
    fun shown() {
        web?.onResume()
    }

    /** Pauses active web media and WebView timers when the browser screen is left. */
    fun hidden() {
        if (fullscreen.value != null) leaveFullscreen()
        field.value = false
        web?.evaluateJavascript(PAUSE_MEDIA_JS, null)
        web?.onPause()
    }

    /** Tears down the underlying [WebView] and clears fullscreen references. */
    fun destroy() {
        fullscreenCallback = null
        fullscreen.value = null
        web?.let { w ->
            (w.parent as? ViewGroup)?.removeView(w)
            runCatching { w.destroy() }
            DiagLog.i("Car", "Destroyed car browser WebView | startHost=${hostOf(startUrl)}")
        }
        web = null
    }
}

private const val PAUSE_MEDIA_JS = "document.querySelectorAll('video,audio').forEach(function(m){try{m.pause()}catch(e){}});"

/**
 * In-car browser composable with an address/search bar, on-screen [CarKeyboard] support,
 * and a full-screen overlay host for HTML5 video playback.
 */
@Composable
fun CarBrowser(page: WebPage, onExit: () -> Unit) {
    val showAddressBar = true
    var typed by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    val title by page.title
    val progress by page.progress
    val overlay by page.fullscreen
    var webField by page.field
    DisposableEffect(page) {
        page.shown()
        onDispose { page.hidden() }
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        if (showAddressBar) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(
                    Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 10.dp).padding(LocalPillRow.current),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalIconButton(
                        onClick = { if (!page.back()) onExit() },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.key_back))
                    }
                    FilledTonalIconButton(onClick = { page.view?.reload() }, modifier = Modifier.size(44.dp)) {
                        Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.browser_reload))
                    }
                    Surface(
                        onClick = { editing = true; typed = "" },
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) {
                        Box(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                            Text(
                                if (editing) typed.ifEmpty { stringResource(R.string.browser_type_address) } else title.ifEmpty { page.startUrl },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyLarge.ownDirection()
                            )
                        }
                    }
                    FilledTonalIconButton(onClick = { onExit() }, modifier = Modifier.size(44.dp)) {
                        Icon(Icons.Filled.Home, contentDescription = stringResource(R.string.browser_car_home))
                    }
                }
            }
            if (progress in 1..99) LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { ctx -> page.webView(ctx) },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (editing) {
            CarKeyboard(
                onInsert = { typed += it },
                onBackspace = { if (typed.isNotEmpty()) typed = typed.dropLast(1) },
                onClose = { editing = false },
                onGo = {
                    val raw = typed.trim()
                    if (raw.isNotEmpty()) {
                        val url = when {
                            raw.startsWith("http://") || raw.startsWith("https://") -> raw
                            // Treat spaceless inputs containing a dot as hostnames rather than search terms.
                            raw.contains('.') && !raw.contains(' ') -> "https://$raw"
                            else -> page.searchTemplate.replace("%s", raw.replace(" ", "+"))
                        }
                        page.view?.loadUrl(url)
                    }
                    editing = false
                }
            )
        } else if (webField) {
            CarKeyboard(
                goLabel = stringResource(R.string.keyboard_enter),
                onInsert = { page.view?.evaluateJavascript(insertJs(it), null) },
                onBackspace = { page.view?.evaluateJavascript("document.execCommand('delete',false,null);", null) },
                onClose = { webField = false; page.view?.evaluateJavascript("if(document.activeElement)document.activeElement.blur();", null) },
                onGo = {
                    page.view?.evaluateJavascript(ENTER_JS, null)
                    webField = false
                }
            )
        }
    }
    val full = overlay
    if (full != null) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            key(full) {
                AndroidView(
                    factory = { (full.parent as? ViewGroup)?.removeView(full); full },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
    }
}
