package app.nestbox.host

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.telephony.TelephonyManager
import app.nestbox.bridge.Spoof

/** The phone Nestbox runs on, shown in the home host card and setup. */
class HostInfo(private val context: Context) {

    enum class Oem { Xiaomi, ColorOS, Other }

    val oem: Oem = run {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        when {
            prop("ro.mi.os.version.name").isNotBlank() || m == "xiaomi" || b in setOf("xiaomi", "redmi", "poco") -> Oem.Xiaomi
            prop("ro.build.version.oplusrom").isNotBlank() || prop("ro.build.version.oplusrom.display").isNotBlank() ||
                m in setOf("oneplus", "oppo", "realme") || b in setOf("oneplus", "oppo", "realme") -> Oem.ColorOS
            else -> Oem.Other
        }
    }

    /** "OnePlus 12R" / "Redmi Note 14 Pro+" from OEM market name, else the model. */
    val deviceName: String = prop("ro.oplus.market.name")
        .ifBlank { prop("ro.vendor.oplus.market.name") }
        .ifBlank { prop("ro.product.marketname") }
        .ifBlank { Build.MODEL }

    private val oplusVer: Pair<String, String>? = run {
        val disp = prop("ro.build.version.oplusrom.display")
        val raw = prop("ro.build.version.oplusrom")
        val src = disp.ifBlank { raw }
        if (src.isBlank()) return@run null
        val brand = if (disp.contains("OxygenOS", true)) "OxygenOS" else "ColorOS"
        val m = Regex("""(\d+)(?:\.(\d+))?""").find(src) ?: return@run null
        val major = m.groupValues[1]
        val minor = m.groupValues[2].ifEmpty { "0" }
        "$brand $major" to "$brand $major.$minor"
    }

    /** "HyperOS 3" / "ColorOS 17", else "Android 17". */
    val osName: String = prop("ro.mi.os.version.name").let { v ->
        Regex("""OS(\d+)(?:\.(\d+))?""").find(v)?.let { "HyperOS " + it.groupValues[1] }
            ?: oplusVer?.first
            ?: "Android ${Build.VERSION.RELEASE}"
    }

    /** "HyperOS 3.0" / "ColorOS 17.0" for the setup check line. */
    val osVersion: String = prop("ro.mi.os.version.name").let { v ->
        Regex("""OS(\d+\.\d+)""").find(v)?.let { "HyperOS " + it.groupValues[1] }
            ?: oplusVer?.second
            ?: "Android ${Build.VERSION.RELEASE}"
    }

    val socModel: String = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE

    val socName: String = SOC_NAMES[socModel.uppercase()] ?: socModel

    val gpu: String = when (socModel.uppercase()) {
        "SM7635" -> "Adreno 810"
        "SM8550" -> "Adreno 740"
        "SM8650" -> "Adreno 750"
        else -> prop("ro.hardware.egl").ifBlank { "GPU" }
    }

    val isArm64: Boolean = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /** Marketing RAM size: 11.1 GiB of usable memory is sold as 12 GB. */
    val ramGb: Int = run {
        val mi = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        val gib = mi.totalMem / (1024.0 * 1024 * 1024)
        listOf(2, 3, 4, 6, 8, 12, 16, 24, 32).firstOrNull { it >= gib } ?: gib.toInt()
    }

    data class BatterySnapshot(val level: Int, val tempDeciC: Int, val ac: Boolean, val usb: Boolean, val wireless: Boolean, val status: Int)

    /** Reads current host battery state from the sticky battery broadcast (no permission needed). */
    fun battery(): BatterySnapshot? {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val rawLevel = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 85)
        val level = ((rawLevel * 100f) / scale).toInt().coerceIn(0, 100)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 370)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        return BatterySnapshot(
            level = level,
            tempDeciC = temp,
            ac = (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0,
            usb = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0,
            wireless = (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0,
            status = status,
        )
    }

    /** Reads host SIM / network operator name and MCC/MNC when available (no privileged permissions). */
    fun hostSim(): Spoof.SimInfo? = runCatching {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return@runCatching null
        val op = tm.simOperator.ifBlank { tm.networkOperator }.filter(Char::isDigit)
        if (op.length < 5) return@runCatching null
        val mcc = op.substring(0, 3)
        val mnc = op.substring(3)
        val carrier = tm.simOperatorName.ifBlank { tm.networkOperatorName }.ifBlank { "Carrier" }
        val country = tm.simCountryIso.ifBlank { tm.networkCountryIso }.ifBlank { "in" }.lowercase()
        Spoof.SimInfo(carrier, mcc, mnc, country)
    }.getOrNull()

    /** Battery temperature, the closest phone temperature an app can read. */
    fun tempC(): Int = ((battery()?.tempDeciC ?: 370) / 10.0).toInt()

    companion object {
        /**
         * The real engines need a native arm64 phone. x86_64 emulators also list arm64 (through
         * translation), so only the primary ABI counts; everything else uses the demo engine.
         */
        val realEngines: Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

        private val SOC_NAMES = mapOf(
            "SM7635" to "Snapdragon 7s Gen 3",
            "SM8475" to "Snapdragon 8+ Gen 1",
            "SM8550" to "Snapdragon 8 Gen 2",
            "SM8650" to "Snapdragon 8 Gen 3",
            "SM8750" to "Snapdragon 8 Elite",
            "SM8635" to "Snapdragon 8s Gen 3",
            "SM7675" to "Snapdragon 7+ Gen 3",
        )

        @SuppressLint("PrivateApi")
        fun prop(key: String): String = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, key) as String
        }.getOrDefault("")
    }
}
