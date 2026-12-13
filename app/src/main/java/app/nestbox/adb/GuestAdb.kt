package app.nestbox.adb

import android.content.Context
import android.util.Base64
import app.nestbox.bridge.SharedFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Entry returned when browsing folders inside the running guest over ADB. */
data class GuestEntry(val name: String, val path: String, val isDir: Boolean, val sizeBytes: Long)

/**
 * Talks directly to the running Wayondroid guest's adbd on 127.0.0.1:5555 using NestboxAdb.
 * Binary transfers prefer the live /sdcard/Nestbox <-> /sdcard/Host bind mount when available and
 * fall back to base64 over ADB shell when shared storage is disabled.
 */
object GuestAdb {
    const val HOST = "127.0.0.1"
    const val PORT = 5555

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    suspend fun <T> withConnection(context: Context, block: (NestboxAdb) -> T): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val adb = NestboxAdb.newConnection(context)
            try {
                if (!adb.connect(HOST, PORT)) throw IOException("Could not connect to guest ADB ($HOST:$PORT)")
                block(adb)
            } finally {
                runCatching { adb.disconnect() }
            }
        }
    }

    fun shell(adb: NestboxAdb, command: String): String =
        adb.openStream("shell:$command").use { stream ->
            val out = ByteArrayOutputStream()
            val input = stream.openInputStream()
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            } catch (_: IOException) {
                // libadb ends finished shell streams with "Stream closed"
            }
            out.toString(Charsets.UTF_8.name())
        }

    suspend fun isReachable(context: Context): Boolean =
        withConnection(context) { adb -> shell(adb, "echo nb_ok").contains("nb_ok") }.getOrDefault(false)

    /** Installs one base APK (and optional split APKs) into the guest via ADB (`127.0.0.1:5555`). */
    suspend fun installApks(context: Context, apks: List<File>, sharedMounted: Boolean): Result<String> =
        withConnection(context) { adb ->
            if (apks.isEmpty()) throw IOException("No APK provided")
            val tag = ".nb_adb_${System.currentTimeMillis()}"
            val guestTmpDir = "/data/local/tmp/$tag"
            val hostStageDir = if (sharedMounted) File(SharedFolder.hostDir(), tag) else null
            try {
                shell(adb, "mkdir -p $guestTmpDir")
                val guestFiles = apks.mapIndexed { idx, src ->
                    val name = if (idx == 0) "base.apk" else "split_$idx.apk"
                    val guestDst = "$guestTmpDir/$name"
                    pushIntoGuest(adb, src, guestDst, hostStageDir?.let { File(it, name) }, "/sdcard/Host/$tag/$name")
                    name to guestDst
                }
                val out = if (guestFiles.size == 1) {
                    shell(adb, "pm install -r -t ${quote(guestFiles.first().second)}")
                } else {
                    val created = shell(adb, "pm install-create -r -t")
                    val sid = Regex("""\[(\d+)]""").find(created)?.groupValues?.get(1)
                        ?: throw IOException("install-create failed: ${created.trim()}")
                    for ((idx, pair) in guestFiles.withIndex()) {
                        val size = apks[idx].length()
                        val wr = shell(adb, "pm install-write -S $size $sid ${quote(pair.first)} ${quote(pair.second)}")
                        if (!wr.contains("Success")) {
                            runCatching { shell(adb, "pm install-abandon $sid") }
                            throw IOException("install-write failed: ${wr.trim()}")
                        }
                    }
                    shell(adb, "pm install-commit $sid")
                }
                if (!out.contains("Success")) throw IOException(out.trim().ifBlank { "pm install failed" })
                "Success"
            } finally {
                runCatching { shell(adb, "rm -rf $guestTmpDir") }
                runCatching { hostStageDir?.deleteRecursively() }
            }
        }

    /** Lists files and folders in [guestDir] inside the guest via ADB. */
    suspend fun listGuestDir(context: Context, guestDir: String): Result<List<GuestEntry>> =
        withConnection(context) { adb ->
            val dir = guestDir.trimEnd('/').ifEmpty { "/" }
            val cmd = "for f in ${quote(dir)}/*; do [ -e \"\$f\" ] || continue; stat -L -c '%F|%s|%n' \"\$f\"; done"
            val out = shell(adb, cmd)
            out.lineSequence()
                .map { it.trim() }
                .filter { it.contains('|') }
                .mapNotNull { line ->
                    val parts = line.split('|', limit = 3)
                    if (parts.size < 3) return@mapNotNull null
                    val isDir = parts[0].contains("directory", ignoreCase = true)
                    val size = parts[1].toLongOrNull() ?: 0L
                    val path = parts[2]
                    val name = path.substringAfterLast('/')
                    if (name.startsWith(".nb_")) return@mapNotNull null
                    GuestEntry(name = name, path = path, isDir = isDir, sizeBytes = size)
                }
                .sortedWith(compareBy<GuestEntry> { !it.isDir }.thenBy { it.name.lowercase() })
                .toList()
        }

    /** Copies [hostFile] from the phone into [guestDirPath] in the guest via ADB. */
    suspend fun copyHostToGuest(context: Context, hostFile: File, guestDirPath: String, sharedMounted: Boolean): Result<String> =
        withConnection(context) { adb ->
            if (!hostFile.isFile) throw IOException("Source file missing: ${hostFile.name}")
            val dstDir = guestDirPath.trimEnd('/').ifEmpty { "/sdcard/Download" }
            val dstPath = "$dstDir/${hostFile.name}"
            val tag = ".nb_xfer_${System.currentTimeMillis()}"
            val stageDir = if (sharedMounted) SharedFolder.hostDir() else null
            try {
                shell(adb, "mkdir -p ${quote(dstDir)}")
                pushIntoGuest(adb, hostFile, dstPath, stageDir?.let { File(it, tag) }, "/sdcard/Host/$tag")
                dstPath
            } finally {
                if (stageDir != null) runCatching { File(stageDir, tag).deleteRecursively() }
            }
        }

    /** Copies [guestFilePath] from the guest into [hostDir] on the phone via ADB. */
    suspend fun copyGuestToHost(context: Context, guestFilePath: String, hostDir: File, sharedMounted: Boolean): Result<File> =
        withConnection(context) { adb ->
            val name = guestFilePath.substringAfterLast('/').ifBlank { "file" }
            if (!hostDir.isDirectory && !hostDir.mkdirs()) throw IOException("Cannot access ${hostDir.path}")
            val dst = File(hostDir, name)
            val sharedDir = SharedFolder.hostDir()
            if (sharedMounted && (sharedDir.isDirectory || sharedDir.mkdirs())) {
                val tag = ".nb_pull_${System.currentTimeMillis()}"
                val stageHost = File(sharedDir, tag)
                try {
                    val res = shell(adb, "cp -f ${quote(guestFilePath)} ${quote("/sdcard/Host/$tag")} && sync && echo NB_OK")
                    if (!res.contains("NB_OK") || !stageHost.isFile) {
                        throw IOException(res.trim().ifBlank { "Could not read $guestFilePath" })
                    }
                    stageHost.copyTo(dst, overwrite = true)
                    dst
                } finally {
                    runCatching { stageHost.delete() }
                }
            } else {
                val b64 = shell(adb, "base64 ${quote(guestFilePath)}").replace("\r", "").replace("\n", "")
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                dst.writeBytes(bytes)
                dst
            }
        }

    private fun pushIntoGuest(adb: NestboxAdb, src: File, guestDst: String, stageHostFile: File?, guestStagePath: String) {
        if (stageHostFile != null) {
            stageHostFile.parentFile?.mkdirs()
            src.copyTo(stageHostFile, overwrite = true)
            stageHostFile.setReadable(true, false)
            val res = shell(adb, "cp -f ${quote(guestStagePath)} ${quote(guestDst)} && echo NB_OK")
            if (res.contains("NB_OK")) return
        }
        // Fallback when /sdcard/Host is disabled: stream base64 chunks through one ADB shell stream.
        adb.openStream("shell:base64 -d > ${quote(guestDst)} 2>/dev/null; echo NB_OK").use { stream ->
            val os = stream.openOutputStream()
            val buf = ByteArray(12 * 1024)
            src.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val enc = Base64.encode(buf, 0, n, Base64.NO_WRAP)
                    os.write(enc)
                    os.write('\n'.code)
                }
            }
            os.flush()
            os.close()
        }
    }
}
