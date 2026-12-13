package app.nestbox.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import java.io.File

/** Installed user app on the host phone; [apks] is the base APK followed by split APKs. */
data class HostApp(val pkg: String, val name: String, val sizeBytes: Long, val apks: List<File>, val icon: Bitmap?)

object HostApps {
    fun list(context: Context): List<HostApp> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != context.packageName && (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { ai ->
                val files = listOf(ai.sourceDir) + ai.splitSourceDirs.orEmpty()
                HostApp(
                    pkg = ai.packageName,
                    name = pm.getApplicationLabel(ai).toString(),
                    sizeBytes = files.sumOf { File(it).length() },
                    apks = files.map { File(it) },
                    icon = runCatching { pm.getApplicationIcon(ai).toBitmap(96, 96) }.getOrNull(),
                )
            }
            .sortedBy { it.name.lowercase() }
    }
}
