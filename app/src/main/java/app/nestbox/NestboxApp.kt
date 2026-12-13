package app.nestbox

import android.app.Application
import app.nestbox.engine.ServiceEngine
import app.nestbox.engine.VmEngine
import app.nestbox.engine.VmState
import app.nestbox.host.HostInfo
import app.nestbox.overlay.HoverService
import app.nestbox.service.Notifications
import app.nestbox.settings.SettingsStore
import app.nestbox.settings.SetupStore
import app.nestbox.vm.VmRepository
import app.nestbox.xiaomi.SetupChecks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Manual wiring; the app is small enough not to need Hilt.
 * This class also runs in every machine process (":vm1"…), where none of the UI objects are needed.
 */
class NestboxApp : Application() {
    lateinit var host: HostInfo
    lateinit var repo: VmRepository
    lateinit var engine: VmEngine
    lateinit var settings: SettingsStore
    lateinit var setup: SetupStore
    lateinit var checks: SetupChecks

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateWatchers = mutableMapOf<String, Job>()

    val isUiProcess: Boolean get() = getProcessName() == packageName

    override fun onCreate() {
        super.onCreate()
        if (!isUiProcess) return
        Notifications.ensureChannels(this)
        host = HostInfo(this)
        repo = VmRepository(this)
        settings = SettingsStore(this)
        setup = SetupStore(this)
        checks = SetupChecks(this)
        // Each machine runs in its own VmService process with the container engine.
        engine = ServiceEngine(this) { settings.settings.value }
        observeHover()
    }

    private fun observeHover() {
        appScope.launch { settings.settings.collect { syncHover() } }
        appScope.launch {
            repo.vms.collect { list ->
                val ids = list.map { it.id }.toSet()
                stateWatchers.keys.filter { it !in ids }.toList().forEach { stateWatchers.remove(it)?.cancel() }
                for (vm in list) {
                    if (vm.id !in stateWatchers) {
                        stateWatchers[vm.id] = appScope.launch {
                            engine.state(vm.id).collect { syncHover() }
                        }
                    }
                }
                syncHover()
            }
        }
    }

    fun syncHover() {
        if (!isUiProcess) return
        val enabled = settings.settings.value.hoverButton
        val running = repo.vms.value.firstOrNull { engine.state(it.id).value == VmState.Running }
        HoverService.sync(this, enabled, running?.name)
    }
}
