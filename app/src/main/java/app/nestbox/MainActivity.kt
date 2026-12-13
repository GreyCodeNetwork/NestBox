package app.nestbox

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import app.nestbox.service.Notifications
import app.nestbox.ui.AppViewModel
import app.nestbox.ui.NestboxRoot
import app.nestbox.ui.theme.NestboxTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        preferHighRefreshRate()
        if (savedInstanceState == null) handle(intent)
        setContent {
            NestboxTheme { NestboxRoot(vm) }
        }
    }

    /** Ask ColorOS / LTPO compositors not to pin NestBox to 60 Hz when higher modes exist. */
    private fun preferHighRefreshRate() {
        val d = if (Build.VERSION.SDK_INT >= 30) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
        val cur = d?.mode ?: return
        val best = d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        if (best.modeId != cur.modeId) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as? NestboxApp)?.syncHover()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** A tap on a machine's notification opens its display. */
    private fun handle(intent: Intent?) {
        intent?.getStringExtra(Notifications.EXTRA_OPEN_VM)?.let { vm.openVm.value = it }
    }
}
