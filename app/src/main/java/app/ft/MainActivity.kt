package app.ft

import app.ft.core.Updater
import app.ft.ui.components.UpdateDialog
import app.ft.ui.play.PermissionsDisclosure
import app.ft.core.LocalGlassPhoneUi
import androidx.compose.ui.unit.sp
import app.ft.ui.components.FitText
import app.ft.ui.components.LocalBarsBackdrop
import app.ft.ui.components.LocalSheetBackdrop
import app.ft.ui.components.LocalSheetHost
import app.ft.ui.components.SheetHostOverlay
import app.ft.ui.components.SheetHostState
import app.ft.ui.components.glassBarStyle
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import app.ft.ui.car.CarStyles
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import app.ft.aa.AaInstaller
import app.ft.aa.AaStarterAccessibilityService
import app.ft.aa.AaSwitch
import app.ft.projection.CarControls
import app.ft.core.CarConnection
import app.ft.core.DiagLog
import app.ft.ui.diag.DiagnosticsScreen
import app.ft.ui.home.HomeScreen
import app.ft.ui.home.rememberIccoaConnectionActions
import app.ft.ui.cars.CarsScreen
import app.ft.ui.cars.displayName
import app.ft.ui.car.CarIcons
import app.ft.core.CarProtocol
import app.ft.ui.settings.SettingsPage
import app.ft.ui.settings.SettingsScreen
import app.ft.ui.components.RootChip
import app.ft.ui.components.ReportButton
import app.ft.ui.theme.FTTheme
import androidx.activity.SystemBarStyle
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ft.core.Looks
import android.widget.Toast
import app.ft.core.Backup
import app.ft.core.Lang
import app.ft.core.Sizing
import app.ft.ui.theme.Localized
import app.ft.ui.theme.rememberDark
import kotlinx.coroutines.Deferred

/** Top-level destinations shown in the bottom navigation bar. */
enum class Screen(@StringRes val label: Int, val icon: ImageVector) {
    HOME(R.string.nav_home, Icons.Filled.Home),
    CARS(R.string.cars_title, CarIcons.Car),
    LOG(R.string.nav_log, Icons.Filled.Info),
    SETTINGS(R.string.nav_settings, Icons.Filled.Settings)
}

/**
 * Main phone UI activity hosting the Jetpack Compose root, handling runtime permissions,
 * MediaProjection screen-mirroring consent, and shared look-code deep links.
 */
open class MainActivity : ComponentActivity() {
    private val app get() = application as FTApp
    private val exitState by lazy { ViewModelProvider(this)[FtExitState::class.java] }

    private val mirrorConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) {
            app.mirrorResultCode = r.resultCode
            app.mirrorData = r.data
            app.mirrorGranted.value = true
            DiagLog.i("App", "Screen mirroring permission granted, starting car audio")
            CarControls.startAudio(this)
        } else {
            DiagLog.w("App", "Screen mirroring permission declined, notifying projection controls")
            CarControls.shareDeclined(this)
        }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        // Apply user-configured phone UI scaling before views/Compose inflate.
        applyOverrideConfiguration(Sizing.phone(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyBars(Looks.dark(Looks.mode.value, (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES))
        requestRuntimePermissions()
        handleIntent(intent)
        if (app.prefs.autoConnect) CarConnection.startAuto(this)
        Updater.autoCheck(this)
        setContent {
            val exitRequest = exitState.request
            LaunchedEffect(exitRequest) {
                if (exitRequest != null) {
                    if (!exitRequest.await()) {
                        Toast.makeText(this@MainActivity, Lang.str(R.string.aa_server_stop_failed), Toast.LENGTH_LONG).show()
                    }
                    finishAndRemoveTask()
                }
            }
            val dark = rememberDark()
            LaunchedEffect(dark) { applyBars(dark) }
            FTTheme(dark) {
                val background = MaterialTheme.colorScheme.background
                // Match the window background to Compose's theme so transitions don't flash white/black.
                LaunchedEffect(background) { window.setBackgroundDrawable(ColorDrawable(background.toArgb())) }
                Localized {
                    if (explainPermissions.value) PermissionsDisclosure(
                        onContinue = {
                            app.prefs.playPermissionsExplained = true
                            explainPermissions.value = false
                            requestRuntimePermissions()
                        },
                        onLater = { explainPermissions.value = false }
                    )
                    FTRoot(
                        showAaHelp = exitRequest == null,
                        onOpenAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        onOpenOverlay = { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) },
                        onExit = {
                            if (exitState.request == null) exitState.request = CarConnection.shutDownForExit(this)
                        }
                    )
                    UpdateDialog()
                    if (exitRequest != null) {
                        AlertDialog(
                            onDismissRequest = {},
                            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                            title = { Text(stringResource(R.string.app_exiting)) },
                            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                            confirmButton = {}
                        )
                    }
                }
            }
        }
    }

    /** Configures transparent edge-to-edge system bars without system contrast scrims. */
    private fun applyBars(dark: Boolean) {
        val clear = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
    }

    override fun onResume() {
        super.onResume()
        Updater.resume(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Imports shared car-look deep links if present and forwards to dev/build-flavor hooks. */
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        intent.data?.takeIf { it.scheme == Backup.SCHEME && it.host == Backup.LOOK_HOST }?.let { link ->
            val count = Backup.readLookCode(app.prefs, link.toString())
            if (count > 0) {
                CarStyles.reload()
                DiagLog.i("Backup", "Car look imported from shared code, reloaded car styles | settings=$count")
                Toast.makeText(this, getString(R.string.backup_look_applied), Toast.LENGTH_LONG).show()
            }
        }
        handleDevelopmentIntent(intent)
    }

    /** Hook for debug/development variants to handle custom test intents. */
    protected open fun handleDevelopmentIntent(intent: Intent) = Unit

    /** Launches the system MediaProjection prompt to capture the default display. */
    protected fun requestMirror() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val request = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) else mpm.createScreenCaptureIntent()
        mirrorConsent.launch(request)
    }

    private val explainPermissions = androidx.compose.runtime.mutableStateOf(false)

    private fun requestRuntimePermissions() {
        val missing = runtimePermissions(this)
        if (missing.isEmpty()) return
        // Google Play: explain what each permission is for before Android asks.
        if (BuildConfig.PLAY && !app.prefs.playPermissionsExplained) {
            explainPermissions.value = true
            return
        }
        permissions.launch(missing)
    }
}

internal class FtExitState : ViewModel() {
    var request by mutableStateOf<Deferred<Boolean>?>(null)
}

/** The runtime permissions FT asks for at start, minus those already granted. */
fun runtimePermissions(context: Context): Array<String> {
    val wanted = ArrayList<String>()
    if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
    if (Build.VERSION.SDK_INT >= 31) {
        wanted += Manifest.permission.BLUETOOTH_CONNECT
        wanted += Manifest.permission.BLUETOOTH_SCAN
        wanted += Manifest.permission.BLUETOOTH_ADVERTISE
    }
    if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.NEARBY_WIFI_DEVICES
    else wanted += Manifest.permission.ACCESS_FINE_LOCATION
    wanted += Manifest.permission.RECORD_AUDIO
    if (Build.VERSION.SDK_INT >= 33) {
        wanted += Manifest.permission.READ_MEDIA_VIDEO
        wanted += Manifest.permission.READ_MEDIA_AUDIO
    } else {
        wanted += Manifest.permission.READ_EXTERNAL_STORAGE
    }
    return wanted.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
}

/** Root composable providing phone UI styling locals to the app navigation scaffold. */
@Composable
fun FTRoot(onOpenAccessibility: () -> Unit, onOpenOverlay: () -> Unit, onExit: () -> Unit, showAaHelp: Boolean = true) {
    val glass by app.ft.core.PhoneStyle.glass.collectAsState()
    val barsBackdrop = if (glass) rememberHazeState() else null
    val sheetBackdrop = if (glass) rememberHazeState() else null
    val sheetHost = remember { SheetHostState() }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalGlassPhoneUi provides glass,
        LocalBarsBackdrop provides barsBackdrop,
        LocalSheetBackdrop provides sheetBackdrop,
        LocalSheetHost provides sheetHost
    ) {
        Box(Modifier.fillMaxSize()) {
            FTRootContent(onOpenAccessibility, onOpenOverlay, onExit, showAaHelp)
            SheetHostOverlay(sheetHost, sheetBackdrop)
        }
    }
}

/**
 * Main navigation scaffold managing top-level tabs ([Screen]), nested car/settings subpages,
 * depth-based slide transitions, and per-vehicle state preservation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FTRootContent(onOpenAccessibility: () -> Unit, onOpenOverlay: () -> Unit, onExit: () -> Unit, showAaHelp: Boolean) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var settingsPage by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var vehicleSettings by rememberSaveable { mutableStateOf(true) }
    var settingsOrigin by rememberSaveable { mutableStateOf(Screen.SETTINGS) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var homeMenu by rememberSaveable { mutableStateOf(false) }
    var carPage by rememberSaveable { mutableStateOf<String?>(null) }
    val profiles by FTApp.instance.cars.state.collectAsState()
    val screenStates = rememberSaveableStateHolder()
    val context = androidx.compose.ui.platform.LocalContext.current
    val iccoaActions = rememberIccoaConnectionActions()
    val inPage = screen == Screen.SETTINGS && settingsPage != null
    val inCar = screen == Screen.CARS && carPage != null
    val inSub = inPage || inCar
    androidx.compose.runtime.LaunchedEffect(screen, settingsPage, carPage) {
        app.ft.core.Analytics.screen(when {
            screen == Screen.SETTINGS && settingsPage != null -> "settings_" + settingsPage!!.name
            screen == Screen.CARS && carPage != null -> "car_profile"
            else -> screen.name
        })
    }
    fun back() {
        if (inPage) {
            screen = settingsOrigin
            settingsPage = null
            settingsOrigin = Screen.SETTINGS
        }
        else if (inCar) carPage = null
        else screen = Screen.HOME
    }
    BackHandler(enabled = screen != Screen.HOME) { back() }
    val missingAaCommand by AaStarterAccessibilityService.missingCommand.collectAsStateWithLifecycle()
    if (showAaHelp && missingAaCommand != null) {
        AlertDialog(
            onDismissRequest = AaStarterAccessibilityService::dismissMissingCommand,
            title = {
                Text(stringResource(if (missingAaCommand == AaSwitch.Result.STOP_UNAVAILABLE)
                    R.string.aa_stop_command_missing else R.string.aa_start_command_missing))
            },
            text = { Text(stringResource(R.string.aa_command_missing_body)) },
            confirmButton = {
                TextButton(onClick = {
                    AaStarterAccessibilityService.dismissMissingCommand()
                    if (screen != Screen.SETTINGS || settingsPage == null) settingsOrigin = screen
                    vehicleSettings = false
                    settingsPage = SettingsPage.AA_SETUP
                    screen = Screen.SETTINGS
                }) { Text(stringResource(R.string.aa_command_add)) }
            },
            dismissButton = {
                TextButton(onClick = AaStarterAccessibilityService::dismissMissingCommand) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.log_clear_question)) },
        confirmButton = { TextButton(onClick = { DiagLog.clear(); confirmClear = false }) { Text(stringResource(R.string.cd_clear_log)) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.action_cancel)) } }
    )
    val barState = rememberTopAppBarState()
    val scroll = TopAppBarDefaults.pinnedScrollBehavior(barState)
    LaunchedEffect(screen, settingsPage) { barState.contentOffset = 0f }
    val barsBackdrop = LocalBarsBackdrop.current
    val sheetBackdrop = LocalSheetBackdrop.current
    val barSurface = MaterialTheme.colorScheme.surface
    val barDark = barSurface.luminance() < 0.5f
    val barStyle = remember(barSurface, barDark) { glassBarStyle(barSurface, barDark) }
    val barBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)
    Scaffold(
        modifier = Modifier.fillMaxSize()
            .then(if (sheetBackdrop != null) Modifier.hazeSource(sheetBackdrop) else Modifier)
            .nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(if (barsBackdrop != null) Modifier.hazeEffect(state = barsBackdrop, style = barStyle) else Modifier)
            ) {
                TopAppBar(
                    title = {
                        val carHeading = when {
                            !inCar -> null
                            carPage == app.ft.ui.cars.NEW_CAR -> stringResource(R.string.cars_add)
                            else -> profiles.profiles.firstOrNull { it.id == carPage }?.let { it.displayName() }
                        }
                        val heading = carHeading ?: stringResource(if (inPage) settingsPage?.title ?: screen.label else screen.label)
                        AnimatedContent(targetState = screen to heading, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "title") { (s, text) ->
                            if (s == Screen.HOME) Image(
                                painter = painterResource(R.drawable.ft_logo),
                                contentDescription = "FT",
                                modifier = Modifier.height(40.dp)
                            )
                            else Column {
                                FitText(text, style = MaterialTheme.typography.titleLarge, smallest = 16.sp)
                                if (s == Screen.SETTINGS && inPage && settingsPage?.showsProfile == false) {
                                    FitText(stringResource(R.string.settings_general), style = MaterialTheme.typography.labelMedium)
                                } else if (s == Screen.SETTINGS && settingsPage?.showsProfile == true) {
                                    profiles.profiles.firstOrNull { it.id == profiles.activeId }?.let {
                                        FitText(it.displayName(), style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        if (inSub) IconButton(onClick = { back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back)) }
                    },
                    actions = {
                        if (screen == Screen.LOG) {
                            ReportButton()
                            IconButton(onClick = { confirmClear = true }) { Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.cd_clear_log)) }
                        }
                        if (screen == Screen.SETTINGS) RootChip()
                        if (screen == Screen.HOME) {
                            Box {
                                IconButton(onClick = { homeMenu = true }) {
                                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.home_more_actions))
                                }
                                DropdownMenu(expanded = homeMenu, onDismissRequest = { homeMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.app_exit)) },
                                        onClick = {
                                            homeMenu = false
                                            onExit()
                                        }
                                    )
                                }
                            }
                        }
                    },
                    colors = if (barsBackdrop != null) TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = Color.Transparent
                    ) else TopAppBarDefaults.topAppBarColors(),
                    scrollBehavior = scroll
                )
                if (barsBackdrop != null) HorizontalDivider(thickness = 0.5.dp, color = barBorder)
            }
        },
        bottomBar = {
            AnimatedVisibility(visible = !inSub, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .then(if (barsBackdrop != null) Modifier.hazeEffect(state = barsBackdrop, style = barStyle) else Modifier)
                ) {
                    if (barsBackdrop != null) HorizontalDivider(thickness = 0.5.dp, color = barBorder)
                    NavigationBar(
                        containerColor = if (barsBackdrop != null) Color.Transparent else NavigationBarDefaults.containerColor,
                        tonalElevation = if (barsBackdrop != null) 0.dp else NavigationBarDefaults.Elevation
                    ) {
                        Screen.entries.forEach { s ->
                            NavigationBarItem(
                                selected = screen == s,
                                onClick = {
                                    if (s == Screen.SETTINGS) { settingsPage = null; settingsOrigin = Screen.SETTINGS }
                                    if (s == Screen.CARS) carPage = null
                                    screen = s
                                },
                                icon = { Icon(s.icon, contentDescription = stringResource(s.label)) },
                                label = { Text(stringResource(s.label)) }
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .then(if (barsBackdrop != null) Modifier.hazeSource(barsBackdrop) else Modifier)
        ) {
        AnimatedContent(
            targetState = Triple(screen, settingsPage, if (screen == Screen.CARS || settingsOrigin == Screen.CARS) carPage else null),
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                // Assign navigation depth (0 = tab root, 1 = car/settings subpage, 2 = settings from car)
                // so forward navigation slides left and back navigation slides right.
                fun depth(state: Triple<Screen, SettingsPage?, String?>) = when {
                    state.first == Screen.SETTINGS && state.second != null -> if (state.third != null) 2 else 1
                    state.first == Screen.CARS && state.third != null -> 1
                    else -> 0
                }
                val from = depth(initialState)
                val to = depth(targetState)
                when {
                    to > from ->
                        (slideInHorizontally { it } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 } + fadeOut())
                    to < from ->
                        (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { it } + fadeOut())
                    else -> fadeIn() togetherWith fadeOut()
                }
            },
            label = "screen"
        ) { (s, page, car) ->
            // Scope saved UI state and composition keys to activeId on Home/Settings so switching cars reloads per-vehicle state.
            val stateKey = "${s.name}:${page?.name.orEmpty()}:${if (s == Screen.CARS) car.orEmpty() else ""}:" +
                if (s == Screen.HOME || s == Screen.SETTINGS) profiles.activeId else ""
            screenStates.SaveableStateProvider(stateKey) {
            key(if (s == Screen.HOME || s == Screen.SETTINGS) profiles.activeId else s.name) {
            when (s) {
                Screen.HOME -> HomeScreen(
                    pad = pad,
                    onOpenAccessibility = onOpenAccessibility,
                    onOpenOverlay = onOpenOverlay,
                    onOpenConnectionSettings = {
                        settingsOrigin = Screen.HOME
                        settingsPage = SettingsPage.CAR
                        screen = Screen.SETTINGS
                    },
                    onOpenCallSettings = {
                        settingsOrigin = Screen.HOME
                        settingsPage = SettingsPage.CALLS
                        screen = Screen.SETTINGS
                    },
                    onOpenAaSetup = {
                        settingsOrigin = Screen.HOME
                        settingsPage = SettingsPage.AA_SETUP
                        screen = Screen.SETTINGS
                    },
                    onOpenCars = { carPage = null; screen = Screen.CARS },
                    iccoaConnectionActions = iccoaActions
                )
                Screen.CARS -> CarsScreen(pad,
                    page = car,
                    onOpen = { carPage = it },
                    onOpenSettings = { settingsPage = it; settingsOrigin = Screen.CARS; screen = Screen.SETTINGS },
                    onConnect = {
                        if (FTApp.instance.prefs.carProtocol == CarProtocol.ICCOA) iccoaActions.start(false)
                        else CarConnection.switchOn(context)
                        carPage = null
                        screen = Screen.HOME
                    })
                Screen.LOG -> DiagnosticsScreen(pad)
                Screen.SETTINGS -> SettingsScreen(pad, page, vehicleSettings, { vehicleSettings = it }) { settingsPage = it }
            }
            }
            }
        }
        }
    }
}
