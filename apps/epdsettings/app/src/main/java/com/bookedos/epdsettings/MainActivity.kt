// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * One screen, black on white, no animation. A home page (the light, a clean, and a row per topic) and short pages under it
 * (redesign of 2026-11-14, see SettingsScreen). Everything edits the one config file (Config.kt) the bridge reloads within a second. The scope
 * at the top is the device ("*") or one app, shown as its icon and name and nothing else (2026-09-17:
 * "it just needs to say the app name and its logo"). Hints are one line and only where a control is not
 * self-evident; no references to other systems or apps.
 */
class MainActivity : ComponentActivity() {
    var pendingExport: String? = null
    var onImportText: ((String) -> Unit)? = null
    lateinit var exportLauncher: androidx.activity.result.ActivityResultLauncher<String>
    lateinit var importLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rebuilt for a new orientation (the only reason this activity is recreated with state): tell
        // the bridge, whose page detector would otherwise see "no change" when turning back to an
        // orientation it had already painted, and leave the glass on the old one.
        if (savedInstanceState != null) EinkEventService.emit(this, "ROTATED")
        exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val text = pendingExport ?: return@registerForActivityResult
            try { uri?.let { contentResolver.openOutputStream(it)?.use { o -> o.write(text.toByteArray()) } } } catch (_: Exception) {}
            pendingExport = null
        }
        importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            try { uri?.let { contentResolver.openInputStream(it)?.use { i -> onImportText?.invoke(i.readBytes().decodeToString()) } } } catch (_: Exception) {}
        }
        setContent { EInkTheme { SettingsScreen(this, intent) } }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !Ink.night(this)   /* dark status bar icons on our white page; light ones on the black page in Dark theme */
    }
}

// Pure black on pure white by day: gray tints smear on e-paper. In Dark theme nightScheme swaps the two.
private val inkScheme = lightColorScheme(
    primary = Color.Black, onPrimary = Color.White,
    secondary = Color.Black, onSecondary = Color.White,
    background = Color.White, onBackground = Color.Black,
    surface = Color.White, onSurface = Color.Black,
    surfaceVariant = Color.White, onSurfaceVariant = Color.Black,
    primaryContainer = Color.Black, onPrimaryContainer = Color.White,
    secondaryContainer = Color.White, onSecondaryContainer = Color.Black,
    tertiary = Color.Black, tertiaryContainer = Color.White, onTertiaryContainer = Color.Black,
    outline = Color.Black, outlineVariant = Color.Black,
)

// Dark theme (2026-10-07): the same two inks, swapped; the greys inverted as the system overlays invert theirs.
private val nightScheme = darkColorScheme(
    primary = Color.White, onPrimary = Color.Black,
    secondary = Color.White, onSecondary = Color.Black,
    background = Color.Black, onBackground = Color.White,
    surface = Color.Black, onSurface = Color.White,
    surfaceVariant = Color.Black, onSurfaceVariant = Color.White,
    primaryContainer = Color.White, onPrimaryContainer = Color.Black,
    secondaryContainer = Color.Black, onSecondaryContainer = Color.White,
    tertiary = Color.White, tertiaryContainer = Color.Black, onTertiaryContainer = Color.White,
    outline = Color.White, outlineVariant = Color.White,
)

@Composable
fun EInkTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) nightScheme else inkScheme
    MaterialTheme(colorScheme = scheme) {
        // text and icons outside a Surface take LocalContentColor, which is black unless something sets it: the page's ink
        // instead, or every label is black on the black page in Dark theme (by day it is black either way)
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides scheme.onBackground, content = content)
    }
}

/** The page's two inks, from the theme: black on white by day, white on black in Dark theme. */
private val ink: Color @Composable get() = MaterialTheme.colorScheme.onBackground
private val paper: Color @Composable get() = MaterialTheme.colorScheme.background

data class InstalledApp(val pkg: String, val label: String)

private fun launchableApps(activity: ComponentActivity): List<InstalledApp> {
    val pm = activity.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        .map { InstalledApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .distinctBy { it.pkg }
        .sortedBy { it.label.lowercase() }
}

/** The bridge's state file: fg, class, touch_lock, cold, warm, adjust, uinput. */
fun bridgeState(activity: android.content.Context): Map<String, String> =
    try { parseBridgeState(Store.file(activity, "state").readLines()) } catch (_: Exception) { emptyMap() }

/** Window classes the accessibility feed has reported for one package (the app's screens). */
private fun scenesSeen(activity: ComponentActivity, pkg: String): List<String> = try {
    EinkEventService.eventsFile(activity).readLines().mapNotNull { l ->
        val p = l.split(' '); if (p.size >= 4 && p[1] == "WINDOW" && p[2] == pkg) p[3] else null
    }.distinct().takeLast(12)
} catch (_: Exception) { emptyList() }


/** The app's own icon from the package manager (or our settings glyph for the device scope), black on white. */
@Composable
private fun AppIcon(pkg: String, sizeDp: Int) {
    AndroidView(factory = { ctx ->
        ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (pkg == "*") { setImageResource(R.drawable.ic_drop); setColorFilter(Ink.fg(ctx)) }
            else try { setImageDrawable(ctx.packageManager.getApplicationIcon(pkg)) } catch (_: Exception) { setImageResource(R.drawable.ic_drop); setColorFilter(Ink.fg(ctx)) }
        }
    }, update = { v ->
        v.clearColorFilter()
        if (pkg == "*") { v.setImageResource(R.drawable.ic_drop); v.setColorFilter(Ink.fg(v.context)) }
        else try { v.setImageDrawable(v.context.packageManager.getApplicationIcon(pkg)) } catch (_: Exception) { v.setImageResource(R.drawable.ic_drop); v.setColorFilter(Ink.fg(v.context)) }
    }, modifier = Modifier.size(sizeDp.dp))
}

/** The device-wide setting that measured best on this panel: fast mode, no ink boost, the app's own weight. */
val RECOMMENDED = Profile("Recommended", Mode.FAST, "off", false, -1)

/** The built-in "Night" preset is shown as "Inverted reading" (2026-11-14 redesign: three "Night"s were one too many);
 *  its stored name stays "Night", so presetOf, saved configs and the bridge read as before. A saved style of the user's
 *  own called Night keeps its name. */
private fun styleTitle(name: String, builtIn: Boolean) = if (builtIn && name == "Night") "Inverted reading" else name

/**
 * E-Ink Settings, redesigned 2026-11-14 (the owner picked the "Direct settings" design, round 2, with
 * later changes). A home page with the light and one row per topic, short
 * pages under it, and the same parts everywhere: a header that says whose settings these are, DEVICE | APPLICATIONS on
 * every page, rows that show their value, On/Off boxes, outlined sliders. Black and white only, 2dp lines, no dialogs
 * (a dialog's scrim greys the page by day). Every control writes the same config keys as before.
 */
private val PAGES = mapOf(
    "appearance" to "Appearance", "styles" to "Saved styles", "calibration" to "Find my style",
    "refresh" to "Refresh", "cleanup" to "Refresh cleanup", "buttons" to "Buttons", "timing" to "Button timing",
    "scroll" to "Scrolling", "sleep" to "Sleep & wake", "pictures" to "Pictures", "pen" to "Pen", "pen_details" to "Pen details",
    "more" to "More settings", "dev" to "Developer tools")
private val PARENT = mapOf("styles" to "appearance", "calibration" to "appearance", "cleanup" to "refresh", "timing" to "buttons",
    "pen_details" to "pen", "dev" to "more")
/** Asked for the wallpaper: by Android's own request, or by name (the alias in the manifest). */
internal fun opensPictures(action: String?, cls: String?) =
    action == Intent.ACTION_SET_WALLPAPER || cls == "com.bookedos.epdsettings.WallpaperActivity"
/** Pages whose settings are the same for every app: they always edit the device. */
private val DEVICE_PAGES = setOf("cleanup", "timing", "sleep", "pictures", "pen", "pen_details", "more")

@Composable
fun SettingsScreen(activity: ComponentActivity, launchIntent: Intent?) {
    var config by remember { mutableStateOf(ConfigStore.load(activity)) }
    // The panel, the tiles, the quick-adjust page and the bridge write this same file: reload on resume.
    var resumed by remember { mutableStateOf(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) }
    DisposableEffect(activity) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> { config = ConfigStore.load(activity); resumed = true }
                // the light goes back to the app in front: this page no longer edits a scope's light
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> { resumed = false; ConfigStore.load(activity).let { c -> if (c.lightEdit.isNotEmpty()) ConfigStore.save(activity, c.copy(lightEdit = "")) } }
                else -> {}
            }
        }
        activity.lifecycle.addObserver(obs)
        onDispose { activity.lifecycle.removeObserver(obs) }
    }
    var apps by remember { mutableStateOf(emptyList<InstalledApp>()) }
    LaunchedEffect(Unit) { apps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { launchableApps(activity) } }
    // "Wallpaper" on the home screen's long-press menu and in Settings opens Pictures (WallpaperActivity, 2026-12-27); Back
    // then returns there, not to this app's first page
    val forWallpaper = opensPictures(launchIntent?.action, launchIntent?.component?.className)
    var page by remember { mutableStateOf(if (forWallpaper) "pictures" else if (launchIntent?.getStringExtra("section") == "buttons") "buttons" else null) }
    fun back() { if (forWallpaper && page == "pictures") activity.finish() else page = PARENT[page] }
    var penStats by remember { mutableStateOf(emptyMap<String, String>()) }
    var engineLog by remember { mutableStateOf(emptyList<String>()) }
    var engineProfiles by remember { mutableStateOf(emptyList<String>()) }
    var state by remember { mutableStateOf(bridgeState(activity)) }
    // The state file is read again only when the bridge has rewritten it (2026-09-26 sweep, see ChangedFile).
    val stateFile = remember { ChangedFile(Store.file(activity, "state"), emptyMap(), ::parseBridgeState) }
    // Polls only while the activity is resumed; pen_stats and the engine's files only on Developer tools.
    LaunchedEffect(resumed, page) {
        if (!resumed) return@LaunchedEffect
        val dir = ConfigStore.file(activity).parentFile
        while (true) {
            if (page == "dev") {
                penStats = try { File(dir, "pen_stats").readLines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 } }.associate { it[0] to it[1] } } catch (e: Exception) { emptyMap() }
                engineLog = try { File(dir, "engine_log").readLines().takeLast(14) } catch (e: Exception) { emptyList() }
                engineProfiles = try { File(dir, "engine_profiles").readLines().take(12) } catch (e: Exception) { emptyList() }
            }
            val ns = stateFile.read()
            // a profile forced or released through epd.override while a page is open: reload, so every control acts on the one in force (R7.6)
            if (ns["profile"] != state["profile"] || ns["profile_forced"] != state["profile_forced"] || (ns["profile"] != null && (ns["profile"] == "experimental") != config.refreshExperimental)) config = ConfigStore.load(activity)   // and whenever the bridge's profile disagrees with the page's (R12.3)
            state = ns
            kotlinx.coroutines.delay(2000)
        }
    }
    val labels = remember(apps) { apps.associate { it.pkg to it.label } }
    fun labelOf(pkg: String) = if (pkg == "*") "Device" else labels[pkg] ?: try { activity.packageManager.getApplicationLabel(activity.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
    // saved for the profile this page shows; if it changed underneath, nothing is written and the page reloads (R10.8)
    // [expect]: the profile the page shows (the Config it drew from), not the edited copy's, so a stale action never passes
    // the check by carrying the new profile in (R11.1); a refusal reloads the Config and the bridge state at once (R11.3)
    // the state read on both sides of the load, so a release landing between them is never half seen (R12.3)
    fun refused() { var st = bridgeState(activity); var c = ConfigStore.load(activity); val st2 = bridgeState(activity); if (st2 != st) { st = st2; c = ConfigStore.load(activity) }; config = c; state = st }
    fun update(c: Config, expect: Boolean = config.refreshExperimental) { if (ConfigStore.save(activity, c, expect)) config = c else refused() }
    /* the stock refresh records and the Experimental switch: written line by line into the file as it is now, never by a whole save */
    fun updateStock(edit: (Config) -> Config): Boolean {
        val r = ConfigStore.editStock(activity, config.refreshExperimental, edit)
        if (r != null) config = ConfigStore.load(activity) else refused()
        return r?.applied == true   // a rule the table refused or a failed write ends the action that asked for it (R12.2)
    }

    // Scope: "*" = device, else a package. A launch from the panel or a shortcut passes pkg=<package> or pkg=fg.
    fun usable(p: String?) = p?.takeIf { it.isNotBlank() && it != activity.packageName && it != homePackage(activity) }   // the home screen exactly (KOReader's package also says launcher)
    var scope by remember {
        val want = launchIntent?.getStringExtra("pkg")
        mutableStateOf(when { want == null || want.isBlank() -> "*"; want == "fg" -> usable(bridgeState(activity)["fg"]) ?: "*"; else -> want })
    }
    // What a full-page app list is for: the scope ("scope"), or a wake app ("cover", "power"), or copying ("dup").
    var picking by remember { mutableStateOf<String?>(null) }
    val p = page
    // While this page is open the light shows the scope being edited (light_edit), so a slider moved for an app is seen
    LaunchedEffect(resumed, scope, picking) {
        val want = if (resumed && picking == null) scope else ""
        if (config.lightEdit != want) update(config.copy(lightEdit = want))
    }
    androidx.activity.compose.BackHandler(enabled = p != null || picking != null) { if (picking != null) picking = null else back() }
    val sc = config.scope(scope)

    Column(modifier = Modifier.fillMaxSize().background(paper).statusBarsPadding().navigationBarsPadding()) {
        val title = when {
            picking == "scope" -> "Applications"
            picking == "cover" -> "After cover wake"
            picking == "power" -> "After power-button wake"
            picking == "dup" -> "Copy ${labelOf(scope)} to"
            p == null -> if (scope == "*") "E-Ink Settings" else labelOf(scope)
            else -> PAGES[p] ?: p
        }
        val subtitle = when {
            picking != null -> ""
            p == null -> if (scope == "*") "Device" else "Application settings"
            p in DEVICE_PAGES -> "Device"
            else -> labelOf(scope)
        }
        PageHeader(title, subtitle, onBack = when {
            picking != null -> ({ picking = null })
            p != null -> ({ back() })
            else -> null
        })
        // home keeps its place while a page is open; each page opens at its top
        val homeScroll = remember(scope, picking) { androidx.compose.foundation.ScrollState(0) }
        val pageScroll = remember(p, scope, picking) { androidx.compose.foundation.ScrollState(0) }
        Column(modifier = Modifier.fillMaxSize().verticalScroll(if (p == null && picking == null) homeScroll else pageScroll).padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (picking == null || picking == "scope") ScopeBar(device = scope == "*" && picking == null, onDevice = { picking = null; scope = "*" }, onApps = { picking = "scope" })
            val open = { k: String -> page = k }
            val pk = picking
            if (pk != null) {
                AppList(apps, config.ownScopes(), if (pk == "scope") scope else "", noneLabel = if (pk == "cover" || pk == "power") "Last app" else null) { picked ->
                    when (pk) {
                        "scope" -> { scope = picked; if (page in DEVICE_PAGES) page = null }
                        "cover" -> update(config.copy(coverApp = picked))
                        "power" -> update(config.copy(powerApp = picked))
                        "dup" -> if (picked.isNotEmpty() && picked != scope) run dup@{
                            // the refresh copied is the profile in force's: under stock the stock rule (a mode the target may have),
                            // under Experimental the experimental ones (applyProfile and the adaptive goal below); the other profile's untouched.
                            // One decision for the whole action (exp), checked by both writes; a refused stock edit ends it (R11.2)
                            val exp = config.refreshExperimental
                            if (!exp) {
                                val rule = config.stockApps[scope]?.takeIf { it in StockMode.offered(isSystemPackage(activity, picked)) && picked !in STOCK_MANAGED }
                                if (!updateStock { c -> c.copy(stockApps = if (rule != null) c.stockApps + (picked to rule) else c.stockApps - picked) }) return@dup
                            }
                            update(config.applyProfile(picked, config.profileOf(scope)).withScopeScroll(picked, sc.scrollPct)
                            .copy(btnRules = config.btnRules.filterNot { it.scope == picked } + config.btnRules.filter { it.scope == scope }.map { it.copy(scope = picked) },
                                adaptiveApps = if (!exp) config.adaptiveApps   // stock: experimental keys untouched
                                    else config.adaptiveApps[scope]?.let { config.adaptiveApps + (picked to it) } ?: (config.adaptiveApps - picked)), exp) }
                    }
                    picking = null
                }
            } else when (p) {
                null -> HomePage(activity, config, scope, sc, state, ::update, { c, e -> update(c, e) }, ::updateStock, open, { picking = "scope" }, { picking = "dup" })
                "appearance" -> AppearancePage(activity, config, scope, sc, ::update, open)
                "styles" -> StylesPage(config, scope, ::update)
                "calibration" -> CalibrationFlow(activity, config, scope, ::update)
                "refresh" -> RefreshPage(activity, config, scope, state, ::update, ::updateStock, open)
                "cleanup" -> if (config.refreshExperimental) CleanupPage(config) { c -> if (ConfigStore.inForce(activity)) update(c) else { refused(); page = "refresh" } }   // checked at each write, not only at the poll (R9.9)
                    else LaunchedEffect(Unit) { page = "refresh" }   // an experimental page: gone when stock is in force (R8.10)
                "buttons" -> ButtonsPage(activity, config, scope, state, ::update, open)
                "timing" -> TimingPage(config, ::update)
                "scroll" -> ScrollPage(config, scope, sc, ::update)
                "sleep" -> SleepPage(config, ::labelOf, ::update) { slot -> picking = slot }
                "pictures" -> PicturesPage(activity, config, ::update)
                "pen" -> PenPage(config, ::update, open)
                "pen_details" -> PenDetailsPage(config, ::update, open)
                "more" -> MorePage(activity, config, ::update, open)
                "dev" -> DevPage(activity, config, scope, sc, penStats, engineLog, engineProfiles, ::update)
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

/** Every app, A to Z, with a search: the APPLICATIONS list, and the app pickers. An app with settings of its own says so. */
@Composable
private fun AppList(apps: List<InstalledApp>, own: Set<String>, current: String, noneLabel: String? = null, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Search apps") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp))
    if (noneLabel != null && query.isBlank()) AppRow(null, noneLabel, "", false) { onPick("") }
    val shown = apps.filter { it.label.contains(query.trim(), ignoreCase = true) }
    if (apps.isEmpty()) Text("Loading apps", fontSize = 17.sp, modifier = Modifier.padding(top = 12.dp))
    else if (shown.isEmpty()) Text("No app matches", fontSize = 17.sp, modifier = Modifier.padding(top = 12.dp))
    shown.forEach { a -> AppRow(a.pkg, a.label, if (a.pkg in own) "Custom" else "", a.pkg == current) { onPick(a.pkg) } }
}

@Composable
private fun AppRow(pkg: String?, label: String, value: String, current: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = ROW_H).clickable(onClick = onClick)) {
            if (pkg != null) AppIcon(pkg, 36) else Spacer(Modifier.width(36.dp))
            Text(label, fontSize = 18.sp, fontWeight = if (current) FontWeight.Bold else FontWeight.Normal, maxLines = 1, modifier = Modifier.padding(start = 12.dp).weight(1f))
            if (value.isNotEmpty()) Text(value, fontSize = 17.sp)
            Chevron()
        }
        Rule()
    }
}

/** Apps that drive the panel themselves. The bridge pins their refresh, waveform and pen settings; only the light reaches them. */
private val OWNED_APPS = setOf("com.bookedos.inknotes")

@Composable
private fun OwnedNotice() = ValueRow("Display", "Managed by Notes")

// ============================ Home ============================
@Composable
private fun HomePage(activity: ComponentActivity, config: Config, scope: String, sc: ScopeSettings, state: Map<String, String>, update: (Config) -> Unit, updateAs: (Config, Boolean) -> Unit,
                     updateStock: ((Config) -> Config) -> Boolean, open: (String) -> Unit, change: () -> Unit, copyTo: () -> Unit) {
    if (scope != "*") {
        NavRow("Change application", "", onClick = change)
        NavRow("Copy to", "Choose app", onClick = copyTo)
        // the reset takes back the profile in force's refresh only: under stock the stock rule, under Experimental the experimental ones
        val stockNow = !config.refreshExperimental
        // shown only when the reset in force has something to take back (under stock, Experimental-only overrides stay, R27.1)
        val resettable = if (stockNow) config.stockApps.containsKey(scope) || config.resetScope(scope, keepRefresh = true) != config
            else sc.overridden || config.lightApps.containsKey(scope)
        if (resettable) NavRow("Use device settings", "Reset") {
            // a refused stock edit ends the reset; the whole save is checked against the profile this page showed (R11.1)
            if (!stockNow || updateStock { it.copy(stockApps = it.stockApps - scope) })
                updateAs(ConfigStore.load(activity).resetScope(scope, keepRefresh = stockNow), !stockNow)   // from the file as the stock edit left it (R7.10), checked against the profile pressed under (R12.1)
        }
    }
    if (state["touch_lock"] == "1") ValueRow("Touch lock", "On")
    // an app's sliders give it a light of its own (2026-11-04: "retain the brightness and warmth by app")
    val light = config.lightOf(scope)
    LightSlider("Brightness", light.first) { update(config.withLight(scope, c = it)) }
    LightSlider("Warmth", light.second) { update(config.withLight(scope, w = it)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        if (scope != "*" && config.lightApps.containsKey(scope)) ActionBox("Use device light") { update(config.copy(lightApps = config.lightApps - scope)) }
        ActionBox("Clean screen") { Store.touchRefresh(activity) }
    }
    if (scope in OWNED_APPS) { Section("Display & controls"); OwnedNotice(); return }
    Section("Display & controls")
    NavRow("Appearance", styleTitle(config.presetOf[scope] ?: "Custom", builtIn = true)) { open("appearance") }
    val refreshTitle = when {
        scope == "*" && config.adaptiveMode && state["adaptive_mode_supported"] == "1" -> "Adaptive"
        refreshExperimental(config, state) -> RefreshStyle.title(config, scope)
        else -> stockTitle(activity, config, scope)
    }
    NavRow("Refresh", refreshTitle) { open("refresh") }
    NavRow("Buttons", ButtonSets.current(config, scope)?.title ?: "Custom") { open("buttons") }
    NavRow("Scrolling", "${sc.scrollPct}%") { open("scroll") }
    if (scope != "*") return
    Section("Device")
    val wallpaperSet = remember(config) { UserPictures.wallpaperFile(activity).exists() }
    NavRow("Sleep & wake", if (config.coverClose) "Cover sleeps" else "Cover ignored") { open("sleep") }
    NavRow("Pictures", if (wallpaperSet) "Your picture" else "Default") { open("pictures") }
    NavRow("Pen", if (config.penFast) "Draw ahead" else "Standard") { open("pen") }
    NavRow("More settings", "") { open("more") }
    NavRow("Quick Panel", "") { activity.startActivity(Intent(activity, QuickPanelActivity::class.java)) }
    // the last section, on the device's page only (2026-11-19): the app's name, its version and who made it
    Section("About")
    About(activity)
}

/** About's three lines: the launcher's name for the app in the rows' title size, then its version and maker. */
@Composable
private fun About(activity: ComponentActivity) {
    val name = remember { activity.applicationInfo.loadLabel(activity.packageManager).toString() }
    val version = remember { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "" }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(name, fontSize = 18.sp)
        Text("Version $version", fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
        Text("A BookedOS Development app, made in 2026", fontSize = 16.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

// ============================ Appearance ============================
@Composable
private fun AppearancePage(activity: ComponentActivity, config: Config, scope: String, sc: ScopeSettings, update: (Config) -> Unit, open: (String) -> Unit) {
    if (scope in OWNED_APPS) { OwnedNotice(); return }
    Section("Style")
    val builtIn = listOf(RECOMMENDED) + Profile.presets
    val current = config.presetOf[scope]
    Chips((builtIn + config.profiles).map { it.name to styleTitle(it.name, it in builtIn) }, current ?: "") { name ->
        (builtIn + config.profiles).firstOrNull { it.name == name }?.let { update(config.applyStyle(scope, it)) }
    }
    NavRow("Saved styles", if (config.profiles.isEmpty()) "None" else config.profiles.size.toString()) { open("styles") }
    Section("Darker ink")
    Chips(listOf("off" to "Off", "text" to "Text", "all" to "Everything"), sc.enh) { update(config.withScopeEnh(scope, enh = it)) }
    if (sc.enh != "off") InkSlider("Strength", sc.dark.toFloat(), 0f..100f, 19, { "${it.roundToInt()}%" }, { update(config.withScopeEnh(scope, dark = (it / 5).roundToInt() * 5)) })
    val weights = TextWeight.options(scope)
    val wi = weights.indexOfFirst { it.first == TextWeight.current(config, scope) }.coerceAtLeast(0)
    InkSlider("Text weight", wi.toFloat(), 0f..(weights.size - 1).toFloat(), weights.size - 2, { weights[it.roundToInt().coerceIn(0, weights.size - 1)].second },
        { i -> weights[i.roundToInt().coerceIn(0, weights.size - 1)].first.let { k -> if (k != weights[wi].first) update(TextWeight.apply(config, scope, k)) } })
    Spacer(Modifier.height(8.dp))
    SwitchRow(sc.invert, "Dark pages") { update(config.withScopeEnh(scope, invert = it)) }
    NavRow("Find my style", "") { open("calibration") }
    NavRow("Adjust with side buttons", "") { activity.startActivity(Intent(activity, QuickAdjustActivity::class.java).putExtra("pkg", scope)) }
}

@Composable
private fun StylesPage(config: Config, scope: String, update: (Config) -> Unit) {
    var naming by remember { mutableStateOf<String?>(null) }
    val n = naming
    if (n == null) ActionBox("Save current style", modifier = Modifier.padding(top = 8.dp)) { naming = "" }
    else {
        val ok = n.isNotBlank() && n.all { it.isLetterOrDigit() || it == ' ' || it == '-' }
        OutlinedTextField(value = n, onValueChange = { naming = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            ActionBox("Save style", enabled = ok) {
                val pr = config.profileOf(scope).copy(name = n.trim()); update(config.copy(profiles = config.profiles.filterNot { it.name == pr.name } + pr, presetOf = config.presetOf + (scope to pr.name))); naming = null
            }
            ActionBox("Cancel") { naming = null }
        }
    }
    Section("Saved")
    if (config.profiles.isEmpty()) { ValueRow("No saved styles", ""); return }
    config.profiles.forEach { pr ->
        var rename by remember(pr.name) { mutableStateOf<String?>(null) }
        val r = rename
        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            Text(pr.name, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (r == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp, bottom = 10.dp)) {
                ActionBox("Apply", filled = config.presetOf[scope] == pr.name) { update(config.applyStyle(scope, pr)) }
                ActionBox("Rename") { rename = pr.name }
                ActionBox("Delete") { update(config.copy(profiles = config.profiles.filterNot { it.name == pr.name })) }
            } else {
                OutlinedTextField(value = r, onValueChange = { rename = it }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp, bottom = 10.dp)) {
                    ActionBox("Save", enabled = r.isNotBlank()) { update(config.copy(profiles = config.profiles.map { if (it.name == pr.name) it.copy(name = r.trim()) else it }, presetOf = config.presetOf.mapValues { if (it.value == pr.name) r.trim() else it.value })); rename = null }
                    ActionBox("Cancel") { rename = null }
                }
            }
            Rule()
        }
    }
}

// ============================ Refresh ============================
@Composable
private fun RefreshPage(activity: ComponentActivity, config: Config, scope: String, state: Map<String, String>, update: (Config) -> Unit,
                        updateStock: ((Config) -> Config) -> Boolean, open: (String) -> Unit) {
    if (scope in OWNED_APPS) { OwnedNotice(); return }
    val experimental = refreshExperimental(config, state)
    if (scope == "*" && state["adaptive_mode_supported"] == "1") {
        Section("Refresh mode")
        SwitchRow(config.adaptiveMode, "Adaptive") { on -> updateStock { it.copy(adaptiveMode = on) } }
        Text("Use one quick flash when switching apps or going Home. Adjust grayscale while scrolling to reduce ghosting. Turn off Adaptive to restore your saved profile.", fontSize = 16.sp)
        if (config.adaptiveMode) {
            ActionBox("Clean screen", modifier = Modifier.padding(top = 12.dp)) { Store.touchRefresh(activity) }
            return
        }
    }
    if (!experimental) StockRefresh(activity, config, scope, updateStock) else ExperimentalRefresh(activity, config, scope, update, open)
    Spacer(Modifier.height(8.dp))
    if (state["profile_forced"] == "1") ValueRow("Experimental refreshes", if (experimental) "On" else "Off")
    else SwitchRow(experimental, "Experimental refreshes") { on -> updateStock { it.copy(refreshExperimental = on) } }
    ActionBox("Clean screen", modifier = Modifier.padding(top = 12.dp)) { Store.touchRefresh(activity) }
}

/** The profile in force: the file's switch, unless epd.override set it (the bridge says so in its state file). */
fun refreshExperimental(config: Config, state: Map<String, String>): Boolean =
    if (state["profile_forced"] == "1") state["profile"] == "experimental" else config.refreshExperimental

/** Preinstalled (part of the system image, updated or not): the class 4.3.1 gives HD by default and no Regal. */
fun isSystemPackage(ctx: android.content.Context, pkg: String): Boolean = try {
    (ctx.packageManager.getApplicationInfo(pkg, 0).flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
} catch (_: Exception) { false }

/** The app's stock mode: its own rule when it may have it, else its class default. */
fun stockModeOf(ctx: android.content.Context, config: Config, pkg: String): StockMode {
    val system = isSystemPackage(ctx, pkg)
    return config.stockApps[pkg]?.takeIf { it in StockMode.offered(system) } ?: if (system) config.stockSystem else config.stockOther
}

/** The home screen's package, exactly (never "a package whose name contains launcher": KOReader's is org.koreader.launcher). */
fun homePackage(ctx: android.content.Context): String? = try {
    ctx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
} catch (_: Exception) { null }

private fun stockTitle(ctx: android.content.Context, config: Config, scope: String): String =
    if (scope == "*") "${config.stockSystem.title}, ${config.stockOther.title}"
    else if (scope in STOCK_MANAGED) "App"
    else stockModeOf(ctx, config, scope).title

/** Apps that schedule their own refresh in both profiles (epdbridge.c owned_pkgs, selfclean_pkgs): no stock mode applies. */
val STOCK_MANAGED = setOf("com.bookedos.inknotes", "com.bookedos.reader")

// The Go 7's own 4.3.1 modes (2026-12-12), Regal, HD and Speed, and our Fast and Auto beside them (2026-12-15).
@Composable
private fun StockRefresh(activity: ComponentActivity, config: Config, scope: String, updateStock: ((Config) -> Config) -> Boolean) {
    Spacer(Modifier.height(8.dp))
    if (scope == "*") {
        Section("System apps")
        Chips(StockMode.offered(true).map { it.key to it.title }, config.stockSystem.key) { k -> StockMode.fromKey(k)?.let { m -> updateStock { it.copy(stockSystem = m) } } }
        Section("Other apps")
        Chips(StockMode.offered(false).map { it.key to it.title }, config.stockOther.key) { k -> StockMode.fromKey(k)?.let { m -> updateStock { it.copy(stockOther = m) } } }
        Spacer(Modifier.height(8.dp))
        InkSlider("Full refresh every", config.stockGcTaps.toFloat(), 0f..50f, 49, { n -> n.roundToInt().let { if (it == 0) "Off" else if (it == 1) "1 tap" else "$it taps" } },
            { v -> v.roundToInt().let { n -> if (n != config.stockGcTaps) updateStock { it.copy(stockGcTaps = n) } } })
        SwitchRow(config.stockDragSpeed, "Speed while dragging") { on -> updateStock { it.copy(stockDragSpeed = on) } }
    } else if (scope in STOCK_MANAGED) {
        ValueRow("Refresh", "Managed by the app")
    } else {
        val system = remember(scope) { isSystemPackage(activity, scope) }
        val asDevice = if (system) config.stockSystem else config.stockOther
        val own = config.stockApps[scope]?.takeIf { it in StockMode.offered(system) }
        RadioList(listOf(AS_DEVICE_STOCK to "As device (${asDevice.title})") + StockMode.offered(system).map { it.key to it.title }, own?.key ?: AS_DEVICE_STOCK) { k ->
            val m = StockMode.fromKey(k)
            updateStock { c -> c.copy(stockApps = if (m == null) c.stockApps - scope else c.stockApps + (scope to m)) }
        }
    }
}
private const val AS_DEVICE_STOCK = "\u0001device"

// Our own refresh choices, behind "Experimental refreshes": exactly as before 2026-12-12.
@Composable
private fun ExperimentalRefresh(activity: ComponentActivity, config: Config, scope: String, update: (Config) -> Unit, open: (String) -> Unit) {
    val cur = RefreshStyle.current(config, scope)
    val choices = if (scope == "*") RefreshStyle.device.map { it.key to it.title }
        else listOf(RefreshStyle.AS_DEVICE to "As device (${RefreshStyle.title(config, "*")})") + RefreshStyle.app.map { it.key to it.title }
    Spacer(Modifier.height(8.dp))
    RadioList(choices + (if (cur == null) listOf("\u0000custom" to "Custom") else emptyList()), cur ?: "\u0000custom") { k ->
        if (!k.startsWith("\u0000")) update(RefreshStyle.apply(config, scope, k))
    }
    Spacer(Modifier.height(8.dp))
    // The switch is fullEvery == -1 and nothing else: the other fields it sets are also reachable on their own.
    // The idle clean it zeroes is remembered so turning the switch off gives it back (the default when nothing was remembered).
    var idleBefore by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1) }
    SwitchRow(config.fullEvery == -1, "Manual refresh only") { on ->
        if (on) { idleBefore = config.idleCleanS; update(config.copy(live = false, fullEvery = -1, cleanOnSwitch = 0, idleCleanS = 0, animate = false)) }
        else update(config.copy(live = true, fullEvery = 0, cleanOnSwitch = 1, idleCleanS = if (idleBefore >= 0) idleBefore else Config().idleCleanS, animate = true))
    }
    NavRow("Refresh cleanup", "Device") { open("cleanup") }
}

@Composable
private fun CleanupPage(config: Config, update: (Config) -> Unit) {
    SwitchRow(config.live, "Redraw while things move") { update(config.copy(live = it)) }
    InkSlider("Settle delay", config.settleMs.toFloat(), 60f..600f, 26, { Units.seconds(it.roundToInt()) }, { update(config.copy(settleMs = it.roundToInt())) })
    SwitchRow(config.idleCleanS > 0, "Clean after scrolling") { update(config.copy(idleCleanS = if (it) Config().idleCleanS.coerceAtLeast(1) else 0)) }
    if (config.idleCleanS > 0) InkSlider("Wait", config.idleCleanS.toFloat(), 1f..60f, 58, { "${it.roundToInt()} s" }, { update(config.copy(idleCleanS = it.roundToInt())) })
    // -1 (never) is set only by Manual refresh only on the Refresh page; here 0 is automatic and 1 to 50 a fixed interval.
    if (config.fullEvery == -1) ValueRow("Full refresh", "Never (manual)")
    else {
        SwitchRow(config.fullEvery > 0, "Set full refresh interval") { update(config.copy(fullEvery = if (it) 10 else 0)) }
        if (config.fullEvery > 0) InkSlider("Every", config.fullEvery.toFloat(), 1f..50f, 48, { n -> n.roundToInt().let { if (it == 1) "1 update" else "$it updates" } }, { update(config.copy(fullEvery = it.roundToInt())) })
    }
    Section("Clean on a new screen")
    Chips(listOf("0" to "Never", "1" to "After residue", "2" to "Every time"), config.cleanOnSwitch.toString()) { update(config.copy(cleanOnSwitch = it.toInt())) }
    Section("Clean after the keyboard")
    Chips(listOf("0" to "Never", "1" to "After residue", "2" to "Every time"), config.cleanAfterIme.toString()) { update(config.copy(cleanAfterIme = it.toInt())) }
}

// ============================ Buttons ============================
@Composable
private fun ButtonsPage(activity: ComponentActivity, config: Config, scope: String, state: Map<String, String>, update: (Config) -> Unit, open: (String) -> Unit) {
    ButtonDiagram()
    val set = ButtonSets.current(config, scope)
    Chips(ButtonSets.all.map { it.key to it.title }, set?.key ?: "") { k -> update(ButtonSets.apply(config, scope, ButtonSets.all.first { it.key == k })) }
    Spacer(Modifier.height(8.dp))
    var editingSlot by remember { mutableStateOf<String?>(null) }
    BtnActions.slots.forEach { (slot, name) ->
        val own = config.btnRules.firstOrNull { it.scope == scope && it.slot == slot }
        NavRow(name, BtnActions.label(config.btnAction(scope, slot)) + (if (scope != "*" && own == null) " (device)" else "")) { editingSlot = if (editingSlot == slot) null else slot }
        // the slot's choices open under its row (no dialog); a choice closes them
        if (editingSlot == slot) {
            val opts = (if (slot.endsWith("h")) BtnActions.holdOnly else emptyList()) + BtnActions.all
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                RadioList(opts + (if (scope != "*") listOf("\u0000device" to "Use the device mapping") else emptyList()), config.btnAction(scope, slot)) { k ->
                    update(config.withScopeBtn(scope, slot, if (k == "\u0000device") null else k)); editingSlot = null
                }
            }
        }
    }
    if (scope != "*" && config.btnRules.any { it.scope == scope }) ActionBox("Use the device mapping", modifier = Modifier.padding(top = 10.dp)) { update(config.copy(btnRules = config.btnRules.filterNot { it.scope == scope })) }
    val conflicts = BtnActions.slots.map { config.btnAction(scope, it.first) }.filter { it !in listOf("none", "repeat") }.groupBy { it }.filter { it.value.size > 1 }.keys
    if (conflicts.isNotEmpty()) ValueRow("Same action twice", conflicts.joinToString { BtnActions.label(it) })
    if (state["uinput"] == "0") ValueRow("Virtual keyboard", "Unavailable")
    val locked = state["touch_lock"] == "1"
    var log by remember { mutableStateOf(emptyList<String>()) }
    // This page is only composed while it shows, so the poll lives and dies with it.
    // Read again only when the bridge has appended to it (2026-09-26 sweep, see ChangedFile).
    val btnLog = remember { ChangedFile(Store.file(activity, "btn_log"), emptyList(), ::parseBtnLog) }
    // And only while the page can be seen (2026-10-09 audit): an effect does not stop with the activity, and a stopped
    // page is not recomposed. The lifecycle itself stops and restarts the loop. Started, not resumed: a panel over this page
    // (the volume panel, say) only pauses it, and the log must still move then.
    LaunchedEffect(Unit) { activity.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { while (true) { log = btnLog.read(); kotlinx.coroutines.delay(1000) } } }
    // Touch lock is offered only once both buttons have been held here, so the way out is known to work.
    val escapeSeen = log.any { it.contains("both held") }
    when {
        locked -> NavRow("Touch lock", "On") { EinkEventService.emit(activity, "TOUCH_LOCK 0") }
        escapeSeen -> NavRow("Touch lock", "Off") { EinkEventService.emit(activity, "TOUCH_LOCK 1") }
        else -> ValueRow("Touch lock", "Off")
    }
    Section("Try buttons")
    Column(Modifier.fillMaxWidth().padding(top = 4.dp).border(2.dp, ink, InkShape).padding(horizontal = 14.dp, vertical = 10.dp)) {
        val shown = log.map { friendlyBtnLine(it.substringAfter(' ')) }.take(6)
        if (shown.isEmpty()) Text("No presses", fontSize = 17.sp)
        shown.forEach { l -> Text(l, fontSize = 17.sp, modifier = Modifier.padding(vertical = 2.dp)) }
    }
    Spacer(Modifier.height(8.dp))
    NavRow("Button timing", "Device") { open("timing") }
}

@Composable
private fun TimingPage(config: Config, update: (Config) -> Unit) {
    InkSlider("Hold after", config.btnHoldMs.toFloat(), 200f..2000f, 17, { Units.seconds((it / 100).roundToInt() * 100) }, { update(config.copy(btnHoldMs = (it / 100).roundToInt() * 100)) })
    InkSlider("Repeat starts after", config.btnRepeatDelayMs.toFloat(), 100f..2000f, 18, { Units.seconds((it / 100).roundToInt() * 100) }, { update(config.copy(btnRepeatDelayMs = (it / 100).roundToInt() * 100)) })
    InkSlider("Repeat every", config.btnRepeatMs.toFloat(), 80f..1500f, 0, { Units.seconds(it.roundToInt()) }, { update(config.copy(btnRepeatMs = it.roundToInt())) })
    SwitchRow(config.btnGuardMs > 0, "Ignore brief presses") { update(config.copy(btnGuardMs = if (it) 100 else 0)) }
    if (config.btnGuardMs > 0) InkSlider("Shorter than", config.btnGuardMs.toFloat(), 10f..300f, 28, { Units.seconds((it / 10).roundToInt() * 10) }, { update(config.copy(btnGuardMs = (it / 10).roundToInt() * 10)) })
    SwitchRow(config.btnReverse, "Swap upper and lower") { update(config.copy(btnReverse = it)) }
    SwitchRow(config.btnFollowRotation, "Follow rotation") { update(config.copy(btnFollowRotation = it)) }
    SwitchRow(config.volumePanel, "E-Ink volume panel") { update(config.copy(volumePanel = it)) }
}

// ============================ Scrolling ============================
@Composable
private fun ScrollPage(config: Config, scope: String, sc: ScopeSettings, update: (Config) -> Unit) {
    if (scope in OWNED_APPS) { OwnedNotice(); return }
    InkSlider("Scroll distance", sc.scrollPct.toFloat(), 20f..100f, 15, { "${((it / 5).roundToInt() * 5)}%" }, { update(config.withScopeScroll(scope, (it / 5).roundToInt() * 5)) })
    if (scope != "*" && config.scrollApps.containsKey(scope)) ActionBox("Use device distance", modifier = Modifier.padding(vertical = 6.dp)) { update(config.copy(scrollApps = config.scrollApps - scope)) }
    if (scope != "*" && config.refreshExperimental) {   // our own drag treatment: an experimental refresh choice
        Section("Dragging")
        Chips(listOf("live" to "Paint while dragging", "settle" to "Paint when it stops"), if (scope in config.dragSettleApps) "settle" else "live") { v ->
            update(config.copy(dragSettleApps = if (v == "settle") (config.dragSettleApps + scope).distinct() else config.dragSettleApps - scope))
        }
    }
    Section(if (scope == "*") "Page controls" else "Page controls · Device")
    SwitchRow(config.scrollHeaderPx > 0, "Skip header") { update(config.copy(scrollHeaderPx = if (it) 60 else 0)) }
    if (config.scrollHeaderPx > 0) InkSlider("Height", config.scrollHeaderPx.toFloat(), 20f..600f, 28, { Units.inches((it / 20).roundToInt() * 20) }, { update(config.copy(scrollHeaderPx = (it / 20).roundToInt() * 20)) })
    SwitchRow(config.scrollFooterPx > 0, "Skip footer") { update(config.copy(scrollFooterPx = if (it) 60 else 0)) }
    if (config.scrollFooterPx > 0) InkSlider("Height", config.scrollFooterPx.toFloat(), 20f..600f, 28, { Units.inches((it / 20).roundToInt() * 20) }, { update(config.copy(scrollFooterPx = (it / 20).roundToInt() * 20)) })
    SwitchRow(config.pageHoldMs > 0, "Page-turn hold") { update(config.copy(pageHoldMs = if (it) 300 else 0)) }
    if (config.pageHoldMs > 0) InkSlider("Hold", config.pageHoldMs.toFloat(), 50f..800f, 14, { Units.seconds((it / 50).roundToInt() * 50) }, { update(config.copy(pageHoldMs = (it / 50).roundToInt() * 50)) })
    SwitchRow(config.scrollButtons, "Onscreen scroll arrows") { update(config.copy(scrollButtons = it)) }
    SwitchRow(config.tapZones, "Tap zones for paging") { update(config.copy(tapZones = it)) }
}

// ============================ Sleep & wake ============================
@Composable
private fun SleepPage(config: Config, labelOf: (String) -> String, update: (Config) -> Unit, pick: (String) -> Unit) {
    Section("Closing the cover")
    SwitchRow(config.coverClose, "Sleep on close") { update(config.copy(coverClose = it)) }
    SwitchRow(config.coverDelayMs > 0, "Delay sleep") { update(config.copy(coverDelayMs = if (it) 2000 else 0)) }
    if (config.coverDelayMs > 0) InkSlider("Delay", config.coverDelayMs.toFloat(), 500f..10000f, 18, { Units.seconds((it / 500).roundToInt() * 500) }, { update(config.copy(coverDelayMs = (it / 500).roundToInt() * 500)) })
    Section("While asleep")
    SwitchRow(config.deepSleepMin > 0, "Deep sleep") { update(config.copy(deepSleepMin = if (it) SleepTimes.DEEP_DEFAULT else 0)) }
    if (config.deepSleepMin > 0) {
        StopSlider("After", SleepTimes.DEEP, config.deepSleepMin) { update(config.copy(deepSleepMin = it)) }
        SwitchRow(config.sleepFast, "Radios off immediately") { update(config.copy(sleepFast = it)) }
    }
    SwitchRow(config.offAfterMin > 0, "Power off later") { update(config.copy(offAfterMin = if (it) SleepTimes.OFF_DEFAULT else 0)) }
    if (config.offAfterMin > 0) StopSlider("After", SleepTimes.OFF, config.offAfterMin) { update(config.copy(offAfterMin = it)) }
    Section("Waking up")
    SwitchRow(config.coverOpen, "Wake on cover open") { update(config.copy(coverOpen = it)) }
    // the Palma (2026-11-29): off, a power-button or timeout sleep turns the cover sensors off (half the standby drain)
    if (palmaDevice && config.coverOpen) SwitchRow(config.coverOpenAny, "After any sleep") { update(config.copy(coverOpenAny = it)) }
    // with no PIN, pattern or password set, a cover wake can skip the lock screen and land on the home screen
    // (2026-11-20); the bridge checks again at each wake, so a lock added later is never skipped
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val secure = ctx.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure ?: true   /* read at every draw: a lock set meanwhile hides the switch */
    val home = config.coverHome && !secure
    // no swipe up on the lock screen while no lock is set (2026-11-23, on by default): Android's own "no lock screen",
    // set by the display service, which Android ignores once a PIN, pattern or password exists
    if (!secure) SwitchRow(config.skipSwipe, "Skip swipe to unlock") { update(config.copy(skipSwipe = it)) }
    if (!secure && config.coverOpen) SwitchRow(config.coverHome, "Go to home screen") { update(config.copy(coverHome = it)) }
    if (!home) NavRow("After cover wake", if (config.coverApp.isBlank()) "Last app" else labelOf(config.coverApp)) { pick("cover") }
    NavRow("After power-button wake", if (config.powerApp.isBlank()) "Last app" else labelOf(config.powerApp)) { pick("power") }
    if (config.coverApp.isNotBlank() || config.powerApp.isNotBlank()) SwitchRow(config.coverSkipLock, "Skip lock screen for wake apps") { update(config.copy(coverSkipLock = it)) }
}

// ============================ Pictures ============================
@Composable
private fun PicturesPage(activity: ComponentActivity, config: Config, update: (Config) -> Unit) {
    /* the user's own pictures (2026-10-11: "allow end user to set wallpaper and powered off wallpaper, with the
       option of invert if they'd like to when switching light or dark mode"): the wallpaper inverts with its switch,
       the powered-off picture with its own */
    PictureRow(activity, "Wallpaper", { UserPictures.wallpaperFile(activity).exists() },
        { UserPictures.setWallpaper(activity, it) }, { UserPictures.clearWallpaper(activity) }) { BooxWallpaper.reload() }
    /* the device's own pictures, light or dark with the theme (2026-10-07); saved synchronously, so the wallpaper reads it now */
    /* the robot's turn when the home screen shows (2026-12-02); the user's own picture never turns */
    var turns by remember { mutableStateOf(BooxWallpaper.turns(activity)) }
    SwitchRow(turns, "Animated wallpaper") { turns = it; BooxWallpaper.setTurns(activity, it) }
    SwitchRow(config.picturesFollowTheme, "Wallpaper follows theme") { update(config.copy(picturesFollowTheme = it)); BooxWallpaper.refresh() }
    PictureRow(activity, "Powered-off picture", { UserPictures.poweredOffFile(activity).exists() },
        { UserPictures.setPoweredOff(activity, it) }, { UserPictures.clearPoweredOff(activity) }) {}
    SwitchRow(config.offPicturesFollowTheme, "Powered-off picture follows theme") { update(config.copy(offPicturesFollowTheme = it)) }
}

// ============================ Pen ============================
@Composable
private fun PenPage(config: Config, update: (Config) -> Unit, open: (String) -> Unit) {
    var padRef by remember { mutableStateOf<PenPad?>(null) }
    // The pad stays white paper with black ink in both themes (the daemon draws strokes ahead in black); a 2dp outline frames it.
    // The page scrolls by clipping its own layer, which the pad cannot see from inside: tell it how much of it shows,
    // so the ink rectangle it gives the daemon never reaches under the header.
    Box(Modifier.fillMaxWidth().padding(top = 10.dp).border(2.dp, ink, InkShape).padding(2.dp)) {
        AndroidView(factory = { ctx -> PenPad(ctx).also { padRef = it } }, modifier = Modifier.fillMaxWidth().height(260.dp)
            .onGloballyPositioned { c -> padRef?.shownInWindow = c.boundsInWindow().let { b -> android.graphics.Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt()) } })
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp)) {
        Text("Pen test", fontSize = 18.sp, modifier = Modifier.weight(1f)); ActionBox("Clear") { padRef?.clear() }
    }
    SwitchRow(config.penFast, "Draw strokes ahead of the app") { update(config.copy(penFast = it)) }
    NavRow("Pen details", "") { open("pen_details") }
}

@Composable
private fun PenDetailsPage(config: Config, update: (Config) -> Unit, open: (String) -> Unit) {
    if (config.penFast) InkSlider("Preview thickness", config.penNib.toFloat(), 1f..12f, 10, { "${it.roundToInt()} of 12" }, { update(config.copy(penNib = it.roundToInt())) })
    Section("Stroke mode")
    Chips(listOf("4" to "Fast", "1" to "Clear", "2" to "Quality"), config.penWave.toString()) { update(config.copy(penWave = it.toInt())) }
    InkSlider("Pause between strokes", config.penGateMs.toFloat(), 80f..600f, 25, { Units.seconds(it.roundToInt()) }, { update(config.copy(penGateMs = it.roundToInt())) })
    NavRow("Pen diagnostics", "Developer tools") { open("dev") }
}

// ============================ More settings ============================
@Composable
private fun MorePage(activity: ComponentActivity, config: Config, update: (Config) -> Unit, open: (String) -> Unit) {
    // both are Experimental-only records (the stock profile pins animation assist off and ignores the shade rule), so they
    // show only under Experimental and the stock profile never changes them (R26.1)
    if (config.refreshExperimental) {
        SwitchRow(config.animate, "Show animations") { update(config.copy(animate = it)) }
        val shadeLive = config.apps.any { it.pkg == "NotificationShade" && it.mode != Mode.QUALITY }
        SwitchRow(shadeLive, "Live shade sliders") {
            val others = config.apps.filterNot { it.pkg == "NotificationShade" }; update(config.copy(apps = if (shadeLive) others else others + AppMode("NotificationShade", Mode.FAST)))
        }
    }
    NavRow("Edit Quick Panel", "") { activity.startActivity(Intent(activity, QuickPanelEditActivity::class.java)) }
    NavRow("Developer tools", "") { open("dev") }
}

// ============================ Developer tools ============================
/** Everything an engineer tunes: the raw waveform and adaptive goal (a refresh style on the Refresh page sets both), the
 *  darkness without ink boost, text detection, rooted debugging, the pen's internals and counters, and the Refresh Lab. */
@Composable
private fun DevPage(activity: ComponentActivity, config: Config, scope: String, sc: ScopeSettings, penStats: Map<String, String>, engineLog: List<String>, engineProfiles: List<String>, update: (Config) -> Unit) {
    // the waveform, the adaptive goal and the Refresh Lab are experimental refresh settings: shown with Experimental refreshes on
    val exp = config.refreshExperimental
    if (exp) {
    Section("Waveform")
    // per app: every mode but Live, which is only ever shown where a file already sets it
    Chips((if (scope == "*") Mode.shown else Mode.entries.filter { it != Mode.LIVE || sc.mode == Mode.LIVE }).map { it.key to it.title }, sc.mode.key) { k -> update(config.withScopeMode(scope, Mode.fromKey(k))) }
    Section("Adaptive goal")
    val goals = listOf("off" to "Off", "auto" to "Auto", "speed" to "Speed", "balanced" to "Balanced", "quality" to "Quality")
    if (scope == "*") Chips(goals, config.adaptive) { update(config.copy(adaptive = it)) }
    else Chips(listOf("" to "As device") + goals, config.adaptiveApps[scope] ?: "") {
        update(config.copy(adaptiveApps = if (it.isEmpty()) config.adaptiveApps - scope else config.adaptiveApps + (scope to it)))
    }
    }
    InkSlider("Independent darkness", sc.dark.toFloat(), 0f..100f, 19, { "${it.roundToInt()}%" }, { update(config.withScopeEnh(scope, dark = (it / 5).roundToInt() * 5)) })
    Section("Device")
    SwitchRow(config.adbRoot, "Rooted debugging") { update(config.copy(adbRoot = it)) }
    InkSlider("Text detection", config.enhGrayPct.toFloat(), 1f..60f, 58, { "${it.roundToInt()}%" }, { update(config.copy(enhGrayPct = it.roundToInt().coerceIn(1, 60))) })
    Section("Pen")
    SwitchRow(config.penWorker, "Strokes on their own thread") { update(config.copy(penWorker = it)) }
    InkSlider("Largest stroke update", config.penTile.toFloat(), 16f..128f, 6, { "${it.roundToInt()} px" }, { update(config.copy(penTile = it.roundToInt())) })
    if (penStats.isNotEmpty()) listOf("Strokes" to "strokes", "Stroke updates" to "ink_updates", "Last update (ms)" to "last_ms", "Slowest update (ms)" to "worst_ms", "Stalls" to "stalls", "Waveform" to "wave").forEach { (n, k) -> PenStat(n, penStats[k] ?: "0") }
    if (exp) {
        Section("Refresh Lab")
        RefreshLab(activity, config, penStats, engineLog, engineProfiles, update)
    }
}

/**
 * The Go 7 as it is (2026-11-04: the narrow phone shape "still showing", draw "the correct width one we worked on"):
 * 156 x 137 mm, a body 0.92 as wide as it is tall, a 3:4 screen behind a thin bezel at the left, top and bottom, and the wide
 * grip on the right holding the two page buttons, at the proportions of the Settings overlay's device (lock screen
 * illustration, 2026-10-18): body 260 x 283, screen 200 x 267 at (9, 9), buttons 12 x 30 at x 228, y 105 and 141.
 */
/** the image names its device in /system/etc/epdbridge.device (palma1 on the Palma) */
private val palmaDevice: Boolean by lazy { try { java.io.File("/system/etc/epdbridge.device").readText().trim() == "palma1" } catch (_: Exception) { false } }

@Composable
private fun ButtonDiagram() {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        val c = ink
        if (palmaDevice) Canvas(modifier = Modifier.width(110.dp).height(120.dp)) {
            /* the Boox Palma (2026-11-20), as the Quick Panel's rotation icons draw it: body 56 x 114, a 1:2 screen at (6, 9),
               the power key at the right edge's top, the volume rocker under it (the upper and lower buttons, drawn solid),
               the customisable key on the left edge */
            val u = minOf(size.width / 70f, size.height / 118f)
            val ox = (size.width - 56f * u) / 2f; val oy = (size.height - 114f * u) / 2f
            fun o(x: Float, y: Float) = Offset(ox + x * u, oy + y * u)
            val line = 2.dp.toPx()
            drawRoundRect(c, topLeft = Offset(ox + line / 2, oy + line / 2), size = Size(56f * u - line, 114f * u - line), cornerRadius = CornerRadius(9f * u, 9f * u), style = Stroke(width = line))
            drawRoundRect(c, topLeft = o(6f, 9f), size = Size(44f * u, 96f * u), cornerRadius = CornerRadius(2f * u, 2f * u), style = Stroke(width = line))
            drawRoundRect(c, topLeft = o(56f, 15f), size = Size(3.5f * u, 9f * u), cornerRadius = CornerRadius(1.5f * u, 1.5f * u), style = Stroke(width = line))
            drawRoundRect(c, topLeft = o(56f, 30f), size = Size(4f * u, 9f * u), cornerRadius = CornerRadius(1.5f * u, 1.5f * u))
            drawRoundRect(c, topLeft = o(56f, 40f), size = Size(4f * u, 9f * u), cornerRadius = CornerRadius(1.5f * u, 1.5f * u))
            drawRoundRect(c, topLeft = o(-3.5f, 37f), size = Size(3.5f * u, 10f * u), cornerRadius = CornerRadius(1.5f * u, 1.5f * u), style = Stroke(width = line))
        } else Canvas(modifier = Modifier.width(110.dp).height(120.dp)) {
            val u = minOf(size.width / 260f, size.height / 283f)   // one unit of the 260 x 283 drawing
            val ox = (size.width - 260f * u) / 2f; val oy = (size.height - 283f * u) / 2f
            fun o(x: Float, y: Float) = Offset(ox + x * u, oy + y * u)
            val line = 2.dp.toPx()
            drawRoundRect(c, topLeft = Offset(ox + line / 2, oy + line / 2), size = Size(260f * u - line, 283f * u - line), cornerRadius = CornerRadius(12f * u, 12f * u), style = Stroke(width = line))
            drawRect(c, topLeft = o(9f, 9f), size = Size(200f * u, 267f * u), style = Stroke(width = line))
            drawRoundRect(c, topLeft = o(228f, 105f), size = Size(12f * u, 30f * u), cornerRadius = CornerRadius(6f * u, 6f * u))
            drawRoundRect(c, topLeft = o(228f, 141f), size = Size(12f * u, 30f * u), cornerRadius = CornerRadius(6f * u, 6f * u))
        }
        Column(Modifier.padding(start = 16.dp)) {
            Text(if (palmaDevice) "Upper button (volume up)" else "Upper button", fontSize = 18.sp)
            Spacer(Modifier.height(12.dp))
            Text(if (palmaDevice) "Lower button (volume down)" else "Lower button", fontSize = 18.sp)
        }
    }
}

/** Find my style: four A/B comparisons; each preview paints the screen you switch to for 6 s, then reverts. */
@Composable
private fun CalibrationFlow(activity: ComponentActivity, config: Config, scope: String, update: (Config) -> Unit) {
    var step by remember { mutableStateOf(-1) }
    val answers = remember { mutableStateOf(mutableMapOf<Int, String>()) }
    val steps = listOf(
        Triple("Darker ink", "Off" to "Text", "off" to "text"),
        Triple("Text weight", "Regular" to "Bold", "w0" to "w300"),
        Triple("Backgrounds", "Text only" to "Everything", "text" to "all"),
        Triple("Pictures", "Keep greys" to "Black and white", "text" to "all"),
    )
    if (step < 0) {
        ValueRow("Comparisons", "4")
        ActionBox("Start", modifier = Modifier.padding(top = 12.dp)) { step = 0; answers.value = mutableMapOf() }
        return
    }
    if (step < steps.size) {
        val (title, labelsAB, specs) = steps[step]
        Section("${step + 1} of ${steps.size}: $title")
        ValueRow("A", labelsAB.first); ValueRow("B", labelsAB.second)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
            ActionBox("Preview A") { ConfigStore.saveWithTrial(activity, config, if (specs.first.startsWith("w")) "off,weight=" + specs.first.drop(1) else specs.first) }
            ActionBox("Preview B") { ConfigStore.saveWithTrial(activity, config, if (specs.second.startsWith("w")) "text,weight=" + specs.second.drop(1) else specs.second) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            ActionBox("Choose A", filled = true) { answers.value[step] = "A"; step++ }
            ActionBox("Choose B", filled = true) { answers.value[step] = "B"; step++ }
            ActionBox("Either") { answers.value[step] = "-"; step++ }
        }
        ActionBox("Cancel", modifier = Modifier.padding(top = 8.dp)) { step = -1 }
        return
    }
    val a = answers.value
    val enh = when { a[3] == "B" || a[2] == "B" -> "all"; a[0] == "B" -> "text"; a[0] == "A" -> "off"; else -> config.scope(scope).enh }
    val weight = when (a[1]) { "B" -> 300; "A" -> 0; else -> config.scope(scope).weight }
    val suggested = Profile("Calibrated", config.scope(scope).mode, enh, config.scope(scope).invert, if (scope == "*") (if (weight >= 300) 300 else -1) else weight)
    Section("Suggested")
    ValueRow("Darker ink", when (suggested.enh) { "off" -> "Off"; "text" -> "Text"; else -> "Everything" })
    ValueRow("Text weight", when (suggested.weight) { 300 -> "Bold"; 0 -> "Regular"; else -> "As device" })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
        ActionBox("Preview") { ConfigStore.saveWithTrial(activity, config, suggested.enh + (if (suggested.weight >= 0) ",weight=${suggested.weight}" else "")) }
        ActionBox("Apply", filled = true) { update(config.withScopeEnh(scope, enh = suggested.enh, weight = suggested.weight).copy(presetOf = config.presetOf + (scope to "Calibrated"))); step = -1 }
        ActionBox("Discard") { step = -1 }
    }
}

/** The Refresh Lab (docs/refresh-engine/DESIGN.md): what the bridge's engine sees and decides, from pen_stats (engine_* lines),
 *  engine_log and engine_profiles, all written by the bridge. Reset asks the bridge through the events feed; Export shares the
 *  three files as text. Nothing here is a measurement of the panel: the ghost figure is the engine's own estimate. */
@Composable
private fun RefreshLab(activity: ComponentActivity, config: Config, s: Map<String, String>, log: List<String>, profiles: List<String>, update: (Config) -> Unit) {
    SwitchRow(config.engineTelemetry, "Engine telemetry") { update(config.copy(engineTelemetry = it)) }
    SwitchRow(config.engineSafe, "Safe baseline") { update(config.copy(engineSafe = it)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 10.dp)) {
        ActionBox("Reset learning") { EinkEventService.emit(activity, "SET engine_reset 1") }
        ActionBox("Export") {
            val dir = ConfigStore.file(activity).parentFile
            val text = listOf("pen_stats", "engine_log", "engine_profiles").joinToString("\n") { n -> "== $n ==\n" + (try { File(dir, n).readText() } catch (e: Exception) { "(none)\n" }) }
            activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Refresh Lab export").putExtra(Intent.EXTRA_TEXT, text), "Export"))
        }
    }
    val mode = s["engine_mode"]
    if (mode == null) { ValueRow("Engine", "Waiting for the bridge"); return }
    PenStat("Engine", "$mode / ${s["engine_goal"] ?: "-"}")
    PenStat("Activity", "${s["engine_act"] ?: "-"} (${s["engine_conf"] ?: "0"}%, ${s["engine_act_age"] ?: "0"} s)")
    PenStat("Reason", s["engine_why"] ?: "-")
    PenStat("Ghost estimate", "${s["engine_ghost"] ?: "0"} / ${s["engine_clean_threshold"] ?: "-"}${if (s["engine_ghost_valid"] == "1") "" else " (unknown)"}")
    PenStat("Updates seen", "${s["engine_updates"] ?: "0"} (${s["engine_update_errs"] ?: "0"} refused)")
    PenStat("Clean hints", s["engine_hints"] ?: "0")
    PenStat("Policy", "type ${s["engine_type_ms"] ?: "-"} ms, fling ${if (s["engine_fling_du"] == "1") "on" else "off"} ${s["engine_fling_du_ms"] ?: "-"} ms, idle ${s["engine_idle_ms"] ?: "-"} ms")
    PenStat("Applied", "${s["engine_applies"] ?: "0"}${if (s["engine_safe_forced"] == "1") ", safe forced" else ""}")
    PenStat("Learning", "${if (s["engine_state_valid"] == "1") "saved" else "fresh"}, gen ${s["engine_gen"] ?: "0"}, ${s["engine_fallback"] ?: "-"}")
    PenStat("Profile", "${s["engine_profile"] ?: "-"}: ${s["engine_profile_dominant"] ?: "-"} over ${s["engine_profile_n"] ?: "0"}")
    if (log.isNotEmpty()) {
        Section("Last decisions")
        log.forEach { Text(it, fontSize = 13.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, maxLines = 1) }
    }
    if (profiles.isNotEmpty()) {
        Section("Profiles")
        profiles.forEach { Text(it, fontSize = 13.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, maxLines = 1) }
    }
}

// ============================ shared pieces ============================
/** One row's height: a comfortable finger target at arm's length on the 7 inch panel. */
private val ROW_H = 56.dp

/** Buttons, boxes and tabs as rectangles with small corners, not pills (2026-10-07). */
private val InkShape = RoundedCornerShape(8.dp)

/** The 2dp line under every row and under the header. */
@Composable
private fun Rule() = HorizontalDivider(thickness = 2.dp, color = ink)

@Composable
private fun Section(text: String) = Text(text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 20.dp, bottom = 6.dp))

@Composable
private fun Chevron() = Text("›", fontSize = 26.sp, modifier = Modifier.padding(start = 10.dp))

/** The page's title, whose settings it edits under it, and a back box on every page but home. */
@Composable
private fun PageHeader(title: String, subtitle: String, onBack: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp)) {
        if (onBack != null) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(48.dp).border(2.dp, ink, InkShape).clickable(onClick = onBack)) { Text("‹", fontSize = 28.sp) }
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            if (subtitle.isNotEmpty()) Text(subtitle, fontSize = 16.sp, maxLines = 1)
        }
    }
    Rule()
}

/** DEVICE | APPLICATIONS, on every page: two boxes, the scope being edited filled. */
@Composable
private fun ScopeBar(device: Boolean, onDevice: () -> Unit, onApps: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).height(52.dp)) {
        listOf(Triple("DEVICE", device, onDevice), Triple("APPLICATIONS", !device, onApps)).forEach { (t, on, go) ->
            Box(contentAlignment = Alignment.Center, modifier = Modifier.weight(1f).fillMaxHeight().background(if (on) ink else paper, InkShape).border(2.dp, ink, InkShape).clickable(onClick = go)) {
                Text(t, fontSize = 16.sp, color = if (on) paper else ink, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

/** A row that opens a page or a choice: its name, what it is set to, and a chevron. */
@Composable
private fun NavRow(title: String, value: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = ROW_H).clickable(onClick = onClick)) {
            Text(title, fontSize = 18.sp, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            if (value.isNotEmpty()) Text(value, fontSize = 17.sp, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
            Chevron()
        }
        Rule()
    }
}

/** A row that only reports: its name and value, nothing to tap. */
@Composable
private fun ValueRow(title: String, value: String) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = ROW_H)) {
            Text(title, fontSize = 18.sp, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            if (value.isNotEmpty()) Text(value, fontSize = 17.sp, modifier = Modifier.padding(start = 8.dp))
        }
        Rule()
    }
}

/** A setting that is on or off: the whole row is the switch; the box at the end says which, filled when on. */
@Composable
private fun SwitchRow(checked: Boolean, title: String, onToggle: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = ROW_H).clickable { onToggle(!checked) }) {
            Text(title, fontSize = 18.sp, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(start = 12.dp).width(60.dp).height(36.dp).background(if (checked) ink else paper, InkShape).border(2.dp, ink, InkShape)) {
                Text(if (checked) "On" else "Off", fontSize = 16.sp, color = if (checked) paper else ink, fontWeight = if (checked) FontWeight.Bold else FontWeight.Normal)
            }
        }
        Rule()
    }
}

/** A button: an outlined box (filled for the main action), at least 48dp tall. */
@Composable
private fun ActionBox(text: String, modifier: Modifier = Modifier, filled: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val solid = filled && enabled
    Box(contentAlignment = Alignment.Center, modifier = modifier.heightIn(min = 48.dp).background(if (solid) ink else paper, InkShape).border(2.dp, ink, InkShape)
        .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(text, fontSize = 17.sp, color = if (solid) paper else ink, fontWeight = if (solid) FontWeight.Bold else FontWeight.Normal)
    }
}

/** One of a few: outlined boxes that wrap onto as many lines as they need, the chosen one filled. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Chips(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        options.forEach { (key, title) -> ActionBox(title, filled = key == selected) { onSelect(key) } }
    }
}

/** One of several, each a full-width box: the chosen one filled with a dot. */
@Composable
private fun RadioList(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        options.forEach { (key, title) ->
            val on = key == selected
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).background(if (on) ink else paper, InkShape).border(2.dp, ink, InkShape)
                .clickable { onSelect(key) }.padding(horizontal = 16.dp)) {
                Text(if (on) "●" else "○", fontSize = 16.sp, color = if (on) paper else ink)
                Text(title, fontSize = 18.sp, color = if (on) paper else ink, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp))
            }
        }
    }
}

/**
 * A slider drawn in the two inks only: an outlined 48dp bar with a solid thumb. Tap a place or drag sideways (a vertical
 * drag still scrolls the page). [text] shows the value as the finger moves; [onChange] gets it on release. [onLive], when
 * given, also hears it while dragging (the light, which should follow the finger).
 */
@Composable
private fun InkSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, text: (Float) -> String, onChange: (Float) -> Unit,
                      onLive: ((Float) -> Unit)? = null, stepper: Pair<() -> Unit, () -> Unit>? = null) {
    var live by remember(value) { mutableStateOf(value) }
    val span = range.endInclusive - range.start
    fun snap(v: Float): Float {
        val c = v.coerceIn(range.start, range.endInclusive)
        if (steps <= 0) return c
        val step = span / (steps + 1)
        return range.start + ((c - range.start) / step).roundToInt() * step
    }
    Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, fontSize = 18.sp, modifier = Modifier.weight(1f))
            Text(text(live), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            if (stepper != null) { StepBox("−", stepper.first); Spacer(Modifier.width(8.dp)) }
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f).height(48.dp).border(2.dp, ink, InkShape)
                .pointerInput(range, steps) {
                    detectTapGestures { o -> live = snap(range.start + (o.x / size.width) * span); onLive?.invoke(live); onChange(live) }
                }
                .pointerInput(range, steps) {
                    detectHorizontalDragGestures(
                        onDragStart = { o -> live = snap(range.start + (o.x / size.width) * span); onLive?.invoke(live) },
                        onDragEnd = { onChange(live) },
                        onDragCancel = { onChange(live) },
                    ) { ch, _ -> live = snap(range.start + (ch.position.x / size.width) * span); onLive?.invoke(live); ch.consume() }
                }) {
                val frac = if (span <= 0f) 0f else ((live - range.start) / span).coerceIn(0f, 1f)
                val thumb = 22.dp
                Box(Modifier.padding(2.dp).offset(x = (maxWidth - thumb - 4.dp) * frac).width(thumb).fillMaxHeight().background(ink, RoundedCornerShape(4.dp)))
            }
            if (stepper != null) { Spacer(Modifier.width(8.dp)); StepBox("+", stepper.second) }
        }
    }
}

@Composable
private fun StepBox(text: String, onClick: () -> Unit) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(48.dp).border(2.dp, ink, InkShape).clickable(onClick = onClick)) { Text(text, fontSize = 24.sp) }
}

/** Front light, 0 to 32 steps shown as a percentage, with - and + boxes. The light follows the finger, written at most every 150 ms. */
@Composable
private fun LightSlider(label: String, value: Int, onChange: (Int) -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var pending by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun commit(v: Int) { pending?.cancel(); pending = null; onChange(v.coerceIn(0, 32)) }
    InkSlider(label, value.toFloat(), 0f..32f, 31, { "${(it / 32f * 100).roundToInt()}%" }, { commit(it.roundToInt()) },
        onLive = { v -> pending?.cancel(); pending = scope.launch { kotlinx.coroutines.delay(150); onChange(v.roundToInt()) } },
        stepper = ({ commit(value - 1) } to { commit(value + 1) }))
}

/** A picture the user can choose: its row says which shows now; Choose picture opens the photo picker, Use default takes
 *  the built-in one back. The picture is read and kept off the main thread; [changed] runs on it once kept. */
@Composable
private fun PictureRow(activity: ComponentActivity, title: String, isSet: () -> Boolean, keep: (android.net.Uri) -> Boolean, reset: () -> Unit,
                       defaultName: String = "Default", resetName: String = "Use default", changed: () -> Unit) {
    var set by remember { mutableStateOf(isSet()) }
    var busy by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        Thread {
            val ok = keep(uri)
            activity.runOnUiThread {
                busy = false; set = isSet()
                if (ok) changed() else android.widget.Toast.makeText(activity, "That picture could not be read", android.widget.Toast.LENGTH_SHORT).show()
            }
        }.start()
    }
    Section(title)
    ValueRow("Picture", if (busy) "Saving" else if (set) "Your picture" else defaultName)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)) {
        ActionBox("Choose picture", enabled = !busy) { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        if (set && !busy) ActionBox(resetName) { reset(); set = isSet(); changed() }
    }
}

/** A stepped slider over a list of values (minutes here): it moves stop to stop and hands back the stop's value. */
@Composable
private fun StopSlider(label: String, stops: List<Int>, value: Int, onChange: (Int) -> Unit) {
    InkSlider(label, SleepTimes.index(stops, value).toFloat(), 0f..(stops.size - 1).toFloat(), stops.size - 2,
        { SleepTimes.label(stops[it.roundToInt().coerceIn(0, stops.size - 1)]) },
        { stops[it.roundToInt().coerceIn(0, stops.size - 1)].let { v -> if (v != value) onChange(v) } })
}

@Composable
private fun PenStat(name: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(name, fontSize = 16.sp, modifier = Modifier.weight(1f)); Text(value, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}
