package app.nestbox.xiaomi

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import app.nestbox.host.HostInfo

/** Reads what the phone allows. null means the OEM gives no way to check, so the user confirms. */
class SetupChecks(private val context: Context) {

    private val oem = HostInfo(context).oem
    val isXiaomi: Boolean = oem == HostInfo.Oem.Xiaomi
    val isColorOS: Boolean = oem == HostInfo.Oem.ColorOS

    /** MIUI keeps autostart in a private app op (10008); ColorOS has no public check. */
    fun autostart(): Boolean? = miuiOp(10008)

    fun battery(): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun popup(): Boolean = Settings.canDrawOverlays(context)

    private fun miuiOp(op: Int): Boolean? {
        if (!isXiaomi) return null
        return runCatching {
            val ops = context.getSystemService(AppOpsManager::class.java)
            val m = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java,
            )
            (m.invoke(ops, op, Process.myUid(), context.packageName) as Int) == AppOpsManager.MODE_ALLOWED
        }.getOrNull()
    }
}
