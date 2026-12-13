package app.nestbox.overlay

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Environment
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.nestbox.MainActivity
import app.nestbox.NestboxApp
import app.nestbox.adb.GuestAdb
import app.nestbox.adb.GuestEntry
import app.nestbox.bridge.HostApp
import app.nestbox.bridge.HostApps
import app.nestbox.bridge.SharedFolder
import app.nestbox.bridge.Spoof
import app.nestbox.engine.VmState
import app.nestbox.service.Notifications
import app.nestbox.ui.components.NbIcon
import app.nestbox.ui.components.NbIcons
import app.nestbox.ui.components.StatusDot
import app.nestbox.ui.theme.Nb
import app.nestbox.ui.theme.NestboxTheme
import app.nestbox.ui.theme.mono
import app.nestbox.ui.theme.ui
import app.nestbox.vm.Catalog
import app.nestbox.vm.Health
import app.nestbox.vm.VmConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private enum class HoverMode { Bubble, Edge, Expanded }
private enum class HoverTab(val label: String) { Info("System"), Apps("Apps"), Files("Files") }

/**
 * Provides Lifecycle + SavedState + ViewModelStore owners so Jetpack Compose renders safely inside
 * a WindowManager overlay attached by a Service.
 */
private class OverlayLifecycleOwner : SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    fun attach() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun detach() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
    }
}

/**
 * Floating hover control overlay shown only while a guest machine is running and enabled in
 * Settings. Can be dragged, minimized to either vertical edge, or expanded for live system info,
 * ADB APK installs, and Host <-> Guest file transfers.
 */
class HoverService : Service() {
    private val app by lazy { application as NestboxApp }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wm: WindowManager
    private var view: ComposeView? = null
    private var owner: OverlayLifecycleOwner? = null
    private lateinit var lp: WindowManager.LayoutParams

    private var mode by mutableStateOf(HoverMode.Bubble)
    private var dockedRight by mutableStateOf(true)
    private var bubbleX = 24
    private var bubbleY = 360
    private var selectedVmId by mutableStateOf<String?>(null)
    private var runningVms by mutableStateOf<List<VmConfig>>(emptyList())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        val dm = resources.displayMetrics
        bubbleX = (dm.widthPixels - (56 * dm.density).roundToInt()).coerceAtLeast(16)
        bubbleY = (dm.heightPixels / 3)
        observeRunningState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val currentName = intent?.getStringExtra(EXTRA_VM_NAME)
            ?: runningVms.firstOrNull()?.name
            ?: "Machine"
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            Notifications.hover(this, currentName),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        if (!Settings.canDrawOverlays(this) || !app.settings.settings.value.hoverButton) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshRunningVms()
        if (runningVms.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureOverlayAttached()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        detachOverlay()
        scope.cancel()
        super.onDestroy()
    }

    private fun observeRunningState() {
        scope.launch {
            while (isActive) {
                if (!app.settings.settings.value.hoverButton || !Settings.canDrawOverlays(this@HoverService)) {
                    stopSelf()
                    break
                }
                refreshRunningVms()
                if (runningVms.isEmpty()) {
                    stopSelf()
                    break
                }
                delay(1000)
            }
        }
    }

    private fun refreshRunningVms() {
        val active = app.repo.vms.value.filter { app.engine.state(it.id).value == VmState.Running }
        runningVms = active
        if (active.none { it.id == selectedVmId }) {
            selectedVmId = active.firstOrNull()?.id
        }
    }

    private fun ensureOverlayAttached() {
        if (view != null) return
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bubbleX
            y = bubbleY
        }

        val life = OverlayLifecycleOwner().apply { attach() }
        val cv = ComposeView(this).apply {
            setViewTreeLifecycleOwner(life)
            setViewTreeViewModelStoreOwner(life)
            setViewTreeSavedStateRegistryOwner(life)
            setContent {
                NestboxTheme {
                    HoverRoot()
                }
            }
        }
        owner = life
        view = cv
        wm.addView(cv, lp)
    }

    private fun detachOverlay() {
        view?.let { v -> runCatching { wm.removeView(v) } }
        view = null
        owner?.detach()
        owner = null
    }

    private fun applyLayoutForMode(next: HoverMode) {
        val dm = resources.displayMetrics
        val bubblePx = (52 * dm.density).roundToInt()
        val edgePx = (24 * dm.density).roundToInt()
        val panelW = (336 * dm.density).roundToInt().coerceAtMost(dm.widthPixels - 24)
        val panelH = (470 * dm.density).roundToInt().coerceAtMost(dm.heightPixels - 120)

        mode = next
        lp.flags = when (next) {
            HoverMode.Expanded -> WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            else -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        when (next) {
            HoverMode.Bubble -> {
                lp.x = bubbleX.coerceIn(0, (dm.widthPixels - bubblePx).coerceAtLeast(0))
                lp.y = bubbleY.coerceIn(60, (dm.heightPixels - bubblePx - 60).coerceAtLeast(60))
            }
            HoverMode.Edge -> {
                lp.x = if (dockedRight) (dm.widthPixels - edgePx).coerceAtLeast(0) else 0
                lp.y = bubbleY.coerceIn(80, (dm.heightPixels - (80 * dm.density).roundToInt()).coerceAtLeast(80))
            }
            HoverMode.Expanded -> {
                lp.x = ((dm.widthPixels - panelW) / 2).coerceAtLeast(12)
                lp.y = ((dm.heightPixels - panelH) / 3).coerceAtLeast(60)
            }
        }
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun dragBubbleBy(dx: Float, dy: Float) {
        val dm = resources.displayMetrics
        val bubblePx = (52 * dm.density).roundToInt()
        bubbleX = (bubbleX + dx.roundToInt()).coerceIn(0, (dm.widthPixels - bubblePx).coerceAtLeast(0))
        bubbleY = (bubbleY + dy.roundToInt()).coerceIn(60, (dm.heightPixels - bubblePx - 60).coerceAtLeast(60))
        dockedRight = bubbleX + bubblePx / 2 >= dm.widthPixels / 2
        lp.x = bubbleX
        lp.y = bubbleY
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun dragEdgeBy(dy: Float) {
        val dm = resources.displayMetrics
        val edgeH = (76 * dm.density).roundToInt()
        bubbleY = (bubbleY + dy.roundToInt()).coerceIn(80, (dm.heightPixels - edgeH - 80).coerceAtLeast(80))
        lp.y = bubbleY
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun minimizeToSide() {
        val dm = resources.displayMetrics
        val bubblePx = (52 * dm.density).roundToInt()
        dockedRight = bubbleX + bubblePx / 2 >= dm.widthPixels / 2
        applyLayoutForMode(HoverMode.Edge)
    }

    @SuppressLint("ClickableViewAccessibility")
    @Composable
    private fun HoverRoot() {
        val list = runningVms
        val activeVm = list.firstOrNull { it.id == selectedVmId } ?: list.firstOrNull() ?: return
        var health by remember(activeVm.id) { mutableStateOf<Health?>(null) }
        LaunchedEffect(activeVm.id) {
            app.engine.health(activeVm.id).collectLatest { health = it }
        }

        when (mode) {
            HoverMode.Bubble -> HoverBubble(health)
            HoverMode.Edge -> HoverEdgeTab()
            HoverMode.Expanded -> HoverPanel(activeVm, list, health)
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun HoverBubble(health: Health?) {
        val fpsText = health?.fps?.takeIf { it > 0 }?.toString() ?: "VM"
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(Color(0xEB1B1F27))
                .border(1.5.dp, Nb.Accent, CircleShape)
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        dragBubbleBy(dragAmount.x, dragAmount.y)
                    }
                }
                .combinedClickable(
                    onClick = { applyLayoutForMode(HoverMode.Expanded) },
                    onLongClick = { minimizeToSide() },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                StatusDot(Nb.Accent, 7.dp)
                Text(fpsText, style = mono(Nb.T11, 600, Nb.Text))
            }
        }
    }

    @Composable
    private fun HoverEdgeTab() {
        val shape = if (dockedRight) {
            RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp)
        } else {
            RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp)
        }
        Box(
            Modifier
                .size(width = 24.dp, height = 72.dp)
                .clip(shape)
                .background(Color(0xE81B1F27))
                .border(1.dp, Nb.Accent, shape)
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        dragEdgeBy(dragAmount.y)
                    }
                }
                .clickable { applyLayoutForMode(HoverMode.Expanded) },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusDot(Nb.Accent, 6.dp)
                Text(if (dockedRight) "‹" else "›", style = ui(Nb.T16, 600, Nb.Text))
            }
        }
    }

    @Composable
    private fun HoverPanel(vm: VmConfig, allRunning: List<VmConfig>, health: Health?) {
        val scopeUi = rememberCoroutineScope()
        val settings by app.settings.settings.collectAsState()
        var tab by remember { mutableStateOf(HoverTab.Info) }
        var statusMsg by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }

        Column(
            Modifier
                .width(336.dp)
                .heightIn(max = 470.dp)
                .clip(RoundedCornerShape(Nb.R24))
                .background(Nb.Bg)
                .border(1.dp, Nb.Surface3, RoundedCornerShape(Nb.R24))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(Nb.Accent, 8.dp)
                Text(
                    vm.name,
                    style = ui(Nb.T15, 600),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .let { m ->
                            if (allRunning.size > 1) m.clickable {
                                val idx = allRunning.indexOfFirst { it.id == vm.id }
                                selectedVmId = allRunning[(idx + 1) % allRunning.size].id
                            } else m
                        },
                )
                HeaderBadge("Dock") { minimizeToSide() }
                HeaderBadge("Hide") { applyLayoutForMode(HoverMode.Bubble) }
            }

            // Segmented Tabs
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.RPill)).background(Nb.Surface).padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HoverTab.entries.forEach { t ->
                    val on = tab == t
                    Box(
                        Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(Nb.RPill))
                            .background(if (on) Nb.SegmentActive else Color.Transparent)
                            .clickable { tab = t },
                        contentAlignment = Alignment.Center,
                    ) { Text(t.label, style = ui(Nb.T12_5, 500, if (on) Nb.Text else Nb.Text3)) }
                }
            }

            statusMsg?.let { msg ->
                Text(
                    msg,
                    style = mono(Nb.T11, 400, Nb.Accent),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Nb.Surface).padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            when (tab) {
                HoverTab.Info -> InfoPanel(vm, health, settings.gpuAcceleration, settings.skiaVulkan, scopeUi) { statusMsg = it }
                HoverTab.Apps -> AppsPanel(vm, busy, onBusy = { busy = it }, onStatus = { statusMsg = it })
                HoverTab.Files -> FilesPanel(vm, busy, onBusy = { busy = it }, onStatus = { statusMsg = it })
            }
        }
    }

    @Composable
    private fun HeaderBadge(label: String, onClick: () -> Unit) {
        Text(
            label,
            style = mono(Nb.T11, 500, Nb.Text2),
            modifier = Modifier
                .clip(RoundedCornerShape(Nb.RPill))
                .background(Nb.Surface2)
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }

    @Composable
    private fun InfoPanel(
        vm: VmConfig,
        health: Health?,
        gpuAccel: Boolean,
        skiaVulkan: Boolean,
        scopeUi: CoroutineScope,
        onStatus: (String) -> Unit,
    ) {
        var adbUp by remember { mutableStateOf<Boolean?>(null) }
        val battery = remember(health) { app.host.battery() }
        val sim = remember(vm.spoof) { Spoof.resolvedSim(vm.spoof, app.host.hostSim()) }
        val preset = Catalog.preset(vm.preset)
        val cores = vm.effectiveCores(app.host.cpuCores)
        val ramCap = vm.effectiveRamGb(app.host.ramGb)

        LaunchedEffect(vm.id) {
            adbUp = GuestAdb.isReachable(this@HoverService)
        }

        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                InfoLine("System", "${Catalog.rom(vm.romId).short} · ${preset.name}")
                InfoLine("Display", "${vm.res} @ ${preset.fps} fps")
                InfoLine("Renderer", when {
                    !gpuAccel -> "Software (CPU)"
                    skiaVulkan -> "Skia (Vulkan) + gfxstream"
                    else -> "Skia (OpenGL) + gfxstream"
                })
                InfoLine("CPU · RAM cap", "$cores cores · $ramCap GB")
                InfoLine("Live FPS", health?.fps?.takeIf { it > 0 }?.let { "$it fps" } ?: "—")
                InfoLine("Guest RAM", health?.let { String.format(Locale.US, "%.2f GB", it.ramBytes / 1e9) } ?: "—")
                InfoLine("Host temp · Bat", "${app.host.tempC()}°C · ${battery?.level ?: app.host.battery()?.level ?: 85}%")
                InfoLine("SIM carrier", sim?.let { "${it.carrier} (${it.mcc}/${it.mnc})" } ?: "Absent")
                InfoLine("Guest ADB", when (adbUp) {
                    true -> "Connected (${GuestAdb.HOST}:${GuestAdb.PORT})"
                    false -> "Offline (${GuestAdb.HOST}:${GuestAdb.PORT})"
                    null -> "Checking…"
                })
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                ActionChip("Enter", Nb.Accent, Nb.OnAccent, Modifier.weight(1f)) {
                    startActivity(
                        Intent(this@HoverService, MainActivity::class.java)
                            .putExtra(Notifications.EXTRA_OPEN_VM, vm.id)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    )
                    applyLayoutForMode(HoverMode.Bubble)
                }
                ActionChip("Home", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                    app.engine.sendKey(vm.id, KeyEvent.KEYCODE_HOME)
                }
                ActionChip("Back", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                    app.engine.sendKey(vm.id, KeyEvent.KEYCODE_BACK)
                }
                ActionChip("Stop", Nb.Surface2, Nb.Red, Modifier.weight(1f)) {
                    onStatus("Stopping ${vm.name}…")
                    scopeUi.launch { app.engine.stop(vm.id) }
                }
            }
        }
    }

    @Composable
    private fun InfoLine(k: String, v: String) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(k, style = ui(Nb.T12, 400, Nb.Text3), modifier = Modifier.weight(1f))
            Text(v, style = mono(Nb.T11_5, 400, Nb.Text), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun ActionChip(label: String, bg: Color, fg: Color, modifier: Modifier, onClick: () -> Unit) {
        Box(
            modifier.height(34.dp).clip(RoundedCornerShape(Nb.R12)).background(bg).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Text(label, style = ui(Nb.T12, 600, fg)) }
    }

    @Composable
    private fun AppsPanel(vm: VmConfig, busy: Boolean, onBusy: (Boolean) -> Unit, onStatus: (String) -> Unit) {
        val scopeUi = rememberCoroutineScope()
        var query by remember { mutableStateOf("") }
        var showApkFiles by remember { mutableStateOf(false) }
        var apps by remember { mutableStateOf<List<HostApp>>(emptyList()) }
        var apkFiles by remember { mutableStateOf<List<File>>(emptyList()) }
        var installedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

        LaunchedEffect(showApkFiles) {
            if (!showApkFiles && apps.isEmpty()) {
                apps = withContext(Dispatchers.IO) { HostApps.list(this@HoverService) }
            } else if (showApkFiles && apkFiles.isEmpty()) {
                apkFiles = withContext(Dispatchers.IO) { findHostApks() }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                SearchBox(query, "Search ${if (showApkFiles) "APK files" else "host apps"}…", Modifier.weight(1f)) { query = it }
                HeaderBadge(if (showApkFiles) "Apps" else ".apk") { showApkFiles = !showApkFiles }
            }

            if (!showApkFiles) {
                val filtered = remember(apps, query) {
                    if (query.isBlank()) apps else apps.filter { it.name.contains(query, true) || it.pkg.contains(query, true) }
                }
                LazyColumn(Modifier.fillMaxWidth().height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(filtered, key = { it.pkg }) { a ->
                        val done = (vm.id + a.pkg) in installedKeys
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (a.icon != null) Image(a.icon.asImageBitmap(), null, Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)))
                            else Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(Nb.Surface3))
                            Column(Modifier.weight(1f)) {
                                Text(a.name, style = ui(Nb.T13, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(formatSize(a.sizeBytes), style = mono(Nb.T10_5, 400, Nb.Text3))
                            }
                            HeaderBadge(if (done) "Done" else if (busy) "…" else "ADB Install") {
                                if (busy) return@HeaderBadge
                                onBusy(true)
                                onStatus("Installing ${a.name} via ADB…")
                                scopeUi.launch {
                                    val res = GuestAdb.installApks(this@HoverService, a.apks, vm.shared)
                                        .let { if (it.isFailure) app.engine.installApk(vm.id, a.apks) else it }
                                    onBusy(false)
                                    res.onSuccess {
                                        installedKeys = installedKeys + (vm.id + a.pkg)
                                        onStatus("Installed ${a.name} via ADB")
                                    }.onFailure {
                                        onStatus("Install failed: ${it.message?.take(60)}")
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val filtered = remember(apkFiles, query) {
                    if (query.isBlank()) apkFiles else apkFiles.filter { it.name.contains(query, true) }
                }
                LazyColumn(Modifier.fillMaxWidth().height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (filtered.isEmpty()) {
                        item {
                            Text("No .apk files found in /sdcard/Download or /sdcard/Nestbox", style = ui(Nb.T12, 400, Nb.Text3), modifier = Modifier.padding(8.dp))
                        }
                    }
                    items(filtered, key = { it.path }) { f ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            NbIcon(NbIcons.UploadFile, 20.dp, Nb.Accent)
                            Column(Modifier.weight(1f)) {
                                Text(f.name, style = ui(Nb.T13, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(formatSize(f.length()), style = mono(Nb.T10_5, 400, Nb.Text3))
                            }
                            HeaderBadge(if (busy) "…" else "Install") {
                                if (busy) return@HeaderBadge
                                onBusy(true)
                                onStatus("Installing ${f.name} via ADB…")
                                scopeUi.launch {
                                    val res = GuestAdb.installApks(this@HoverService, listOf(f), vm.shared)
                                        .let { if (it.isFailure) app.engine.installApk(vm.id, listOf(f)) else it }
                                    onBusy(false)
                                    res.onSuccess { onStatus("Installed ${f.name} via ADB") }
                                        .onFailure { onStatus("Install failed: ${it.message?.take(60)}") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun FilesPanel(vm: VmConfig, busy: Boolean, onBusy: (Boolean) -> Unit, onStatus: (String) -> Unit) {
        val scopeUi = rememberCoroutineScope()
        val extRoot = remember { Environment.getExternalStorageDirectory() }
        var hostToGuest by remember { mutableStateOf(true) }
        var hostDir by remember { mutableStateOf(File(extRoot, "Download").takeIf { it.isDirectory } ?: extRoot) }
        var guestDir by remember { mutableStateOf("/sdcard/Download") }
        var targetGuestDir by remember { mutableStateOf("/sdcard/Download") }
        var targetHostDir by remember { mutableStateOf(SharedFolder.hostDir()) }
        var hostEntries by remember { mutableStateOf<List<File>>(emptyList()) }
        var guestEntries by remember { mutableStateOf<List<GuestEntry>>(emptyList()) }
        var reloadTick by remember { mutableIntStateOf(0) }

        LaunchedEffect(hostToGuest, hostDir, guestDir, reloadTick) {
            if (hostToGuest) {
                hostEntries = withContext(Dispatchers.IO) {
                    hostDir.listFiles()
                        ?.filter { !it.name.startsWith(".nb_") }
                        ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                        .orEmpty()
                }
            } else {
                GuestAdb.listGuestDir(this@HoverService, guestDir)
                    .onSuccess { guestEntries = it }
                    .onFailure { onStatus("Guest ADB list failed: ${it.message?.take(48)}") }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Direction toggle
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.RPill)).background(Nb.Surface).padding(3.dp)) {
                listOf(true to "Host → Guest", false to "Guest → Host").forEach { (dirFlag, label) ->
                    val on = hostToGuest == dirFlag
                    Box(
                        Modifier.weight(1f).height(30.dp).clip(RoundedCornerShape(Nb.RPill))
                            .background(if (on) Nb.Accent else Color.Transparent)
                            .clickable { hostToGuest = dirFlag },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, style = ui(Nb.T12, 600, if (on) Nb.OnAccent else Nb.Text3)) }
                }
            }

            // Source quick shortcuts + Up button
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderBadge("↑ Up") {
                    if (hostToGuest) {
                        hostDir.parentFile?.takeIf { it.path.startsWith(extRoot.path) }?.let { hostDir = it }
                    } else {
                        val p = guestDir.trimEnd('/').substringBeforeLast('/', "")
                        guestDir = if (p.isEmpty() || p == "/storage") "/sdcard" else p
                    }
                }
                if (hostToGuest) {
                    listOf("Download" to File(extRoot, "Download"), "Nestbox" to SharedFolder.hostDir(), "Pictures" to File(extRoot, "Pictures"), "/sdcard" to extRoot).forEach { (lbl, dir) ->
                        if (dir.isDirectory) HeaderBadge(lbl) { hostDir = dir }
                    }
                } else {
                    listOf("Download" to "/sdcard/Download", "Host" to "/sdcard/Host", "Pictures" to "/sdcard/Pictures", "/sdcard" to "/sdcard").forEach { (lbl, path) ->
                        HeaderBadge(lbl) { guestDir = path }
                    }
                }
            }

            // Target selector row
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (hostToGuest) "From: ${hostDir.path.replace(extRoot.path, "/sdcard")}" else "From: $guestDir",
                    style = mono(Nb.T10_5, 400, Nb.Text3),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hostToGuest) {
                    val alt = if (targetGuestDir == "/sdcard/Download") "/sdcard/Host" else "/sdcard/Download"
                    HeaderBadge("To: ${targetGuestDir.substringAfterLast('/')}") { targetGuestDir = alt }
                } else {
                    val dl = File(extRoot, "Download")
                    val isDl = targetHostDir.path == dl.path
                    HeaderBadge("To: ${targetHostDir.name}") { targetHostDir = if (isDl) SharedFolder.hostDir() else dl }
                }
            }

            // File list
            LazyColumn(Modifier.fillMaxWidth().height(235.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (hostToGuest) {
                    items(hostEntries, key = { it.path }) { f ->
                        FileRow(f.name, f.isDirectory, f.length(), busy) {
                            if (f.isDirectory) {
                                hostDir = f
                            } else if (!busy) {
                                onBusy(true)
                                onStatus("Copying ${f.name} → $targetGuestDir…")
                                scopeUi.launch {
                                    GuestAdb.copyHostToGuest(this@HoverService, f, targetGuestDir, vm.shared)
                                        .onSuccess { onStatus("Copied → $it") }
                                        .onFailure { onStatus("Copy failed: ${it.message?.take(48)}") }
                                    onBusy(false)
                                }
                            }
                        }
                    }
                } else {
                    items(guestEntries, key = { it.path }) { e ->
                        FileRow(e.name, e.isDir, e.sizeBytes, busy) {
                            if (e.isDir) {
                                guestDir = e.path
                            } else if (!busy) {
                                onBusy(true)
                                onStatus("Pulling ${e.name} → ${targetHostDir.name}…")
                                scopeUi.launch {
                                    GuestAdb.copyGuestToHost(this@HoverService, e.path, targetHostDir, vm.shared)
                                        .onSuccess {
                                            reloadTick++
                                            onStatus("Saved → ${it.path.replace(extRoot.path, "/sdcard")}")
                                        }
                                        .onFailure { onStatus("Copy failed: ${it.message?.take(48)}") }
                                    onBusy(false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun FileRow(name: String, isDir: Boolean, sizeBytes: Long, busy: Boolean, onClick: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NbIcon(if (isDir) NbIcons.Zip else NbIcons.Text, 18.dp, if (isDir) Nb.Accent else Nb.Text3)
            Column(Modifier.weight(1f)) {
                Text(name, style = ui(Nb.T12_5, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (isDir) "Folder" else formatSize(sizeBytes), style = mono(Nb.T10_5, 400, Nb.Text3))
            }
            Text(
                if (isDir) "Open" else if (busy) "…" else "Copy",
                style = mono(Nb.T11, 500, if (isDir) Nb.Text3 else Nb.Accent),
            )
        }
    }

    @Composable
    private fun SearchBox(value: String, hint: String, modifier: Modifier, onChange: (String) -> Unit) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = ui(Nb.T13, 400, Nb.Text),
            cursorBrush = SolidColor(Nb.Accent),
            modifier = modifier,
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) Text(hint, style = ui(Nb.T12_5, 400, Nb.Text3))
                    inner()
                }
            },
        )
    }

    private fun findHostApks(): List<File> {
        val ext = Environment.getExternalStorageDirectory()
        val roots = listOf(File(ext, "Download"), SharedFolder.hostDir(), ext)
            .filter { it.isDirectory }
            .distinctBy { it.path }
        val out = LinkedHashMap<String, File>()
        for (dir in roots) {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.extension.equals("apk", true)) out[f.path] = f
            }
        }
        return out.values.sortedByDescending { it.lastModified() }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(Locale.US, "%.1f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
        else -> "${(bytes + 999) / 1000} KB"
    }

    companion object {
        private const val NOTIFICATION_ID = 999
        private const val EXTRA_VM_NAME = "vmName"

        /** Starts/updates or stops the floating hover button according to running VMs and settings. */
        fun sync(context: Context, enabled: Boolean, runningVmName: String?) {
            val intent = Intent(context, HoverService::class.java)
            if (enabled && runningVmName != null && Settings.canDrawOverlays(context)) {
                intent.putExtra(EXTRA_VM_NAME, runningVmName)
                runCatching { context.startForegroundService(intent) }
            } else {
                runCatching { context.stopService(intent) }
            }
        }
    }
}
