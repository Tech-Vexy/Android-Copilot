package com.copilot.android.core.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.copilot.android.agent.device.ActionResult
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.service.CopilotDeviceAdminReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Device-administration capabilities for Android Copilot.
 *
 * Privilege ladder:
 *  - **Device admin** (user-granted via [activationIntent]): screen lock via
 *    [DevicePolicyManager.lockNow].
 *  - **Profile owner**: additionally reboot via `dpm.reboot` and wipe the
 *    managed profile via `dpm.wipeData`.
 *  - **Device owner**: reboot and full-device wipe via `dpm`.
 *  - **Shizuku bridge** (optional): shell fallbacks for lock (`input keyevent`),
 *    reboot and shutdown (`svc power ...`) when DPM rights are absent.
 *
 * Ordinary apps cannot shut down or reboot the device — Android requires the
 * `SHUTDOWN`/`REBOOT` signature permissions. Those paths go through the
 * Shizuku shell bridge and degrade to a clear failure when it is not running.
 */
@Singleton
class DeviceAdminManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager? = null,
) {

    /** Coarse privilege level, ordered by capability. */
    enum class Privilege { NONE, ADMIN, PROFILE_OWNER, DEVICE_OWNER }

    private val devicePolicyManager: DevicePolicyManager?
        get() = context.getSystemService(DevicePolicyManager::class.java)

    private val adminComponent: ComponentName
        get() = ComponentName(context, CopilotDeviceAdminReceiver::class.java)

    fun isAdminActive(): Boolean =
        devicePolicyManager?.isAdminActive(adminComponent) == true

    fun isDeviceOwner(): Boolean =
        devicePolicyManager?.isDeviceOwnerApp(context.packageName) == true

    fun isProfileOwner(): Boolean =
        devicePolicyManager?.isProfileOwnerApp(context.packageName) == true

    fun privilege(): Privilege = when {
        isDeviceOwner() -> Privilege.DEVICE_OWNER
        isProfileOwner() -> Privilege.PROFILE_OWNER
        isAdminActive() -> Privilege.ADMIN
        else -> Privilege.NONE
    }

    /** Intent that opens the system device-admin consent screen. */
    fun activationIntent(): Intent =
        Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Android Copilot uses device admin rights to lock the screen " +
                    "and, when provisioned as device owner, reboot or wipe the device.",
            )
        }

    /** Human-readable privilege + reachable-capability report for the agent. */
    fun statusReport(): ActionResult {
        val dpm = devicePolicyManager
            ?: return ActionResult.Failure("DevicePolicyManager unavailable")
        val level = when (privilege()) {
            Privilege.DEVICE_OWNER -> "device owner"
            Privilege.PROFILE_OWNER -> "profile owner"
            Privilege.ADMIN -> "device admin"
            Privilege.NONE -> "not enabled"
        }
        val shizukuReady = shizukuManager?.isReady() == true
        return ActionResult.Success(
            buildString {
                append("Device admin: $level (adminActive=${isAdminActive()}, ")
                append("deviceOwner=${isDeviceOwner()}, profileOwner=${isProfileOwner()})\n")
                append("lockScreen: ${if (isAdminActive() || shizukuReady) "available" else "needs device admin or Shizuku"}\n")
                append("rebootDevice: ${if (isDeviceOwner() || shizukuReady) "available" else "needs device owner or Shizuku"}\n")
                append("shutdownDevice: ${if (shizukuReady) "available (Shizuku)" else "needs Shizuku"}\n")
                append("wipeDevice: ${if (isDeviceOwner() || isProfileOwner()) "available" else "needs device/profile owner"}\n")
                if (level == "not enabled") {
                    append("To enable: open Settings > Security > Device admin apps, or call the activation intent from the app UI.")
                }
            }.trimEnd(),
        )
    }

    /**
     * Locks the screen immediately. Uses `DevicePolicyManager.lockNow` when
     * the admin receiver is active; falls back to a shell sleep keyevent via
     * Shizuku when available.
     */
    fun lockScreen(): ActionResult {
        if (isAdminActive()) {
            return try {
                devicePolicyManager?.lockNow()
                ActionResult.Success("Screen locked")
            } catch (e: SecurityException) {
                Timber.w(e, "lockNow denied")
                ActionResult.Failure("Device admin lock denied: ${e.message}")
            }
        }
        if (shizukuManager?.isReady() == true) {
            shizukuManager.exec("input keyevent 223") // KEYCODE_SLEEP
            return ActionResult.Success("Screen locked via Shizuku (device admin not active)")
        }
        return ActionResult.Failure(
            "Screen lock requires device admin — enable it in Settings > " +
                "Security > Device admin apps, or start Shizuku",
        )
    }

    /**
     * Reboots the device. Device owners reboot through
     * `DevicePolicyManager.reboot`; otherwise falls back to the Shizuku shell.
     */
    fun reboot(): ActionResult {
        // DevicePolicyManager.reboot is device-owner only; profile owners and
        // plain admins fall through to the Shizuku shell path.
        if (isDeviceOwner()) {
            return try {
                devicePolicyManager?.reboot(adminComponent, null)
                ActionResult.Success("Reboot requested")
            } catch (e: SecurityException) {
                Timber.w(e, "dpm.reboot denied")
                ActionResult.Failure("Device owner reboot denied: ${e.message}")
            }
        }
        if (shizukuManager?.isReady() == true) {
            shizukuManager.exec("svc power reboot || reboot")
            return ActionResult.Success("Reboot requested via Shizuku")
        }
        return ActionResult.Failure(
            "Reboot requires device owner rights or a running Shizuku bridge",
        )
    }

    /**
     * Powers the device off. No public API exists for ordinary apps or device
     * admins — this only works through the Shizuku shell (`svc power shutdown`).
     */
    fun shutdown(): ActionResult {
        if (shizukuManager?.isReady() == true) {
            shizukuManager.exec("svc power shutdown || reboot -p")
            return ActionResult.Success("Shutdown requested via Shizuku")
        }
        return ActionResult.Failure(
            "Shutdown is not available to ordinary apps — start Shizuku " +
                "(ADB or root mode) to enable it",
        )
    }

    /**
     * Factory-resets the device (device owner) or wipes the managed profile
     * (profile owner). IRREVERSIBLE — callers must confirm first.
     */
    fun wipeData(): ActionResult {
        if (!isDeviceOwner() && !isProfileOwner()) {
            return ActionResult.Failure(
                "Wipe requires device owner or profile owner provisioning",
            )
        }
        return try {
            devicePolicyManager?.wipeData(0)
            val scope = if (isDeviceOwner()) "device" else "managed profile"
            ActionResult.Success("Wipe of $scope requested")
        } catch (e: SecurityException) {
            Timber.w(e, "wipeData denied")
            ActionResult.Failure("Wipe denied: ${e.message}")
        }
    }
}
