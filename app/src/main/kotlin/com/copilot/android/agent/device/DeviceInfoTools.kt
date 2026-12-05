package com.copilot.android.agent.device

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.StatFs
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import com.copilot.android.core.RiskTier
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Low-level Android platform API tools: device vitals, storage, memory,
 * network detail, date/time, clipboard, vibration and fused location.
 *
 * Risk tiers:
 *  SAFE (execute immediately):   getDeviceInfo, getBatteryStatus,
 *                                  getNetworkStatus, getStorageStatus,
 *                                  getCurrentDateTime, copyToClipboard,
 *                                  vibrateDevice
 *  CONFIRM (confirm once):       getClipboardText, getCurrentLocation
 */
@Singleton
class DeviceInfoTools @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    // -----------------------------------------------------------------------
    // Device identity / vitals
    // -----------------------------------------------------------------------

    fun getDeviceInfo(): ActionResult {
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)
        return ActionResult.Success(
            buildString {
                append("${Build.MANUFACTURER} ${Build.MODEL} ")
                append("(Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}, ")
                append("device=${Build.DEVICE})\n")
                append("RAM: ${formatBytes(memInfo.availMem)} free of ${formatBytes(memInfo.totalMem)}")
            }
        )
    }

    fun getBatteryStatus(): ActionResult {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return ActionResult.Failure("Battery status unavailable")
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE)
        if (level < 0 || scale <= 0) return ActionResult.Failure("Battery status unavailable")

        val pct = level * 100 / scale
        val state = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not charging"
            BatteryManager.BATTERY_STATUS_UNKNOWN -> "unknown"
            else -> "unknown"
        }
        return ActionResult.Success(
            buildString {
                append("Battery: $pct% ($state)")
                if (temp != Int.MIN_VALUE) append(", ${(temp / 10f).let { "%.1f".format(it) }}°C")
                if (voltage != Int.MIN_VALUE) append(", ${voltage}mV")
            }
        )
    }

    fun getNetworkStatus(): ActionResult {
        val network = connectivityManager.activeNetwork
            ?: return ActionResult.Success("No active network")
        val caps = connectivityManager.getNetworkCapabilities(network)
            ?: return ActionResult.Success("Network capabilities unavailable")

        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("Bluetooth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
        }
        val type = transports.joinToString("+").ifBlank { "unknown" }
        val validated = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            "validated"
        } else "unvalidated"
        val metered = if (connectivityManager.isActiveNetworkMetered) "metered" else "unmetered"
        return ActionResult.Success("Network: $type ($validated, $metered)")
    }

    /**
     * Deep network diagnostic: transport/capability detail, link properties
     * (DNS servers, interfaces), captive-portal state, Wi-Fi signal when
     * readable, and timed DNS resolution as a reachability probe.
     */
    suspend fun diagnoseNetwork(): ActionResult = withContext(Dispatchers.IO) {
        val report = StringBuilder("=== NETWORK DIAGNOSTICS ===\n")
        val network = connectivityManager.activeNetwork
        if (network == null) {
            return@withContext ActionResult.Success("No active network connection.")
        }
        val caps = connectivityManager.getNetworkCapabilities(network)
        if (caps == null) {
            return@withContext ActionResult.Success("Active network has no readable capabilities.")
        }

        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("Bluetooth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
        }
        report.append("Transport: ${transports.joinToString("+").ifBlank { "unknown" }}\n")
        report.append("Validated: ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}\n")
        report.append("Internet: ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}\n")
        report.append(
            "Captive portal: ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)}\n",
        )
        report.append("Metered: ${connectivityManager.isActiveNetworkMetered}\n")

        connectivityManager.getLinkProperties(network)?.let { lp ->
            if (lp.dnsServers.isNotEmpty()) {
                report.append("DNS servers: ${lp.dnsServers.joinToString(", ")}\n")
            }
            lp.linkAddresses.takeIf { it.isNotEmpty() }?.let { addrs ->
                report.append("Addresses: ${addrs.joinToString(", ") { it.address.hostAddress ?: "?" }}\n")
            }
        }

        // Wi-Fi RSSI needs location permission on modern Android; report it
        // only when readable rather than failing the whole diagnostic.
        runCatching {
            val wifi = context.applicationContext
                .getSystemService(android.net.wifi.WifiManager::class.java)
            wifi?.connectionInfo?.rssi?.let { rssi ->
                report.append("Wi-Fi signal: $rssi dBm\n")
            }
        }

        // DNS resolution timing doubles as a reachability probe.
        listOf("dns.google", "connectivitycheck.gstatic.com").forEach { host ->
            val elapsed = try {
                val start = System.nanoTime()
                val addresses = InetAddress.getAllByName(host)
                "${(System.nanoTime() - start) / 1_000_000} ms -> " +
                    addresses.joinToString(",") { it.hostAddress ?: "?" }
            } catch (e: Exception) {
                "FAILED (${e.javaClass.simpleName})"
            }
            report.append("Resolve $host: $elapsed\n")
        }

        ActionResult.Success(report.toString().trimEnd())
    }

    /**
     * Memory pressure check used before launching apps: when available memory
     * is below the system's low-memory threshold, cached background processes
     * are killed via [ActivityManager.killBackgroundProcesses] (requires the
     * KILL_BACKGROUND_PROCESSES permission, which is install-time granted).
     *
     * Returns a human-readable note when apps were closed, null when memory
     * was already sufficient.
     */
    fun reclaimMemoryIfLow(): String? {
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        if (info.availMem > info.threshold) return null

        val ownPackage = context.packageName
        val cachedPackages = activityManager.runningAppProcesses
            ?.filter {
                it.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED &&
                    (it.pkgList ?: emptyArray()).none { pkg -> pkg == ownPackage }
            }
            ?.flatMap { it.pkgList?.toList() ?: emptyList() }
            ?.filter { it != ownPackage }
            ?.distinct()
            ?: emptyList()

        if (cachedPackages.isEmpty()) {
            return "Memory low (${formatBytes(info.availMem)} free) but no cached apps to close"
        }
        cachedPackages.forEach { pkg ->
            runCatching { activityManager.killBackgroundProcesses(pkg) }
        }
        Timber.i("Memory reclaim: killed %d cached packages", cachedPackages.size)
        return "Low memory — closed ${cachedPackages.size} background apps"
    }

    /** Explicit memory cleanup tool: reports pressure and reclaims if needed. */
    fun freeMemory(): ActionResult {
        val before = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(before)
        val note = reclaimMemoryIfLow()
        val after = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(after)
        return ActionResult.Success(
            buildString {
                append("Memory: ${formatBytes(before.availMem)} free of ${formatBytes(before.totalMem)}")
                append(" (threshold ${formatBytes(before.threshold)})\n")
                append(note ?: "Memory is sufficient — no apps closed")
                append("\nAfter: ${formatBytes(after.availMem)} free")
            },
        )
    }

    /**
     * Reports this app's DevicePolicyManager privilege level — device owner,
     * profile owner, or plain device admin. Used by the agent to know which
     * privileged capabilities are actually reachable on this install.
     */
    fun getDevicePolicyStatus(): ActionResult {
        val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
            ?: return ActionResult.Failure("DevicePolicyManager unavailable")
        val owner = dpm.isDeviceOwnerApp(context.packageName)
        val profileOwner = dpm.isProfileOwnerApp(context.packageName)
        val level = when {
            owner -> "device owner"
            profileOwner -> "profile owner"
            else -> "standard app (level 1)"
        }
        return ActionResult.Success(
            "Device policy: $level (deviceOwner=$owner, profileOwner=$profileOwner)",
        )
    }

    fun getStorageStatus(): ActionResult {
        val stat = StatFs(context.filesDir.absolutePath)
        val total = stat.totalBytes
        val free = stat.availableBytes
        val usedPct = if (total > 0) (total - free) * 100 / total else 0
        return ActionResult.Success(
            "Storage: ${formatBytes(free)} free of ${formatBytes(total)} (${usedPct}% used)"
        )
    }

    fun getCurrentDateTime(): ActionResult {
        val now = Date()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(now)
        val friendly = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.getDefault()).format(now)
        return ActionResult.Success("$friendly ($iso)")
    }

    // -----------------------------------------------------------------------
    // Clipboard
    // -----------------------------------------------------------------------

    fun copyToClipboard(text: String): ActionResult {
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText("copilot", text))
            ActionResult.Success("Copied to clipboard")
        } catch (e: Exception) {
            Timber.e(e, "copyToClipboard failed")
            ActionResult.Failure("Failed to copy: ${e.message}")
        }
    }

    fun getClipboardText(): ActionResult {
        return try {
            val clip = clipboard.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            if (text.isNullOrBlank()) ActionResult.Success("Clipboard is empty")
            else ActionResult.Success("Clipboard: $text")
        } catch (e: Exception) {
            Timber.e(e, "getClipboardText failed")
            ActionResult.Failure("Failed to read clipboard: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Vibration
    // -----------------------------------------------------------------------

    fun vibrateDevice(durationMs: Int = 200): ActionResult {
        return try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            } ?: return ActionResult.Failure("Vibrator not available")
            vibrator.vibrate(
                VibrationEffect.createOneShot(
                    durationMs.coerceIn(1, 5000).toLong(),
                    VibrationEffect.DEFAULT_AMPLITUDE,
                )
            )
            ActionResult.Success("Vibrated for ${durationMs.coerceIn(1, 5000)}ms")
        } catch (e: Exception) {
            Timber.e(e, "vibrateDevice failed")
            ActionResult.Failure("Vibration failed: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Location (Google Play services fused provider)
    // -----------------------------------------------------------------------

    suspend fun getCurrentLocation(): ActionResult {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return ActionResult.Failure("Location permission not granted")
        }
        return try {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val location = suspendCancellableCoroutine<android.location.Location?> { cont ->
                client
                    .getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { e ->
                        Timber.w(e, "Fused location request failed")
                        cont.resume(null)
                    }
            } ?: return ActionResult.Failure("Location unavailable — location services may be off")
            ActionResult.Success(
                "Location: %.5f, %.5f (accuracy ±%.0fm)".format(
                    Locale.US,
                    location.latitude,
                    location.longitude,
                    location.accuracy,
                )
            )
        } catch (e: Exception) {
            Timber.e(e, "getCurrentLocation failed")
            ActionResult.Failure("Location lookup failed: ${e.message}", e)
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private val activityManager: ActivityManager by lazy {
        context.getSystemService(ActivityManager::class.java)
    }

    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService(ConnectivityManager::class.java)
    }

    private val clipboard: ClipboardManager by lazy {
        context.getSystemService(ClipboardManager::class.java)
    }

    companion object {
        val TOOL_RISKS = mapOf(
            "getDeviceInfo" to RiskTier.SAFE,
            "getBatteryStatus" to RiskTier.SAFE,
            "getNetworkStatus" to RiskTier.SAFE,
            "diagnoseNetwork" to RiskTier.SAFE,
            "getDevicePolicyStatus" to RiskTier.SAFE,
            "freeMemory" to RiskTier.SAFE,
            "getStorageStatus" to RiskTier.SAFE,
            "getCurrentDateTime" to RiskTier.SAFE,
            "copyToClipboard" to RiskTier.SAFE,
            "getClipboardText" to RiskTier.CONFIRM,
            "vibrateDevice" to RiskTier.SAFE,
            "getCurrentLocation" to RiskTier.CONFIRM,
        )

        private fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var unit = -1
            do {
                value /= 1024
                unit++
            } while (value >= 1024 && unit < units.lastIndex)
            return "%.1f %s".format(Locale.US, value, units[unit])
        }
    }
}
