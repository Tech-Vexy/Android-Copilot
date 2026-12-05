package com.copilot.android.service

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import timber.log.Timber

/**
 * Device admin receiver — the component Android requires before an app can
 * call [android.app.admin.DevicePolicyManager.lockNow] and related admin APIs.
 *
 * The user activates it once via the system "Device admin" consent screen
 * (see [com.copilot.android.core.admin.DeviceAdminManager.activationIntent]).
 * Device-owner-only capabilities (reboot, wipe) additionally require the app
 * to be provisioned as device owner, which ordinary installs cannot self-grant.
 */
class CopilotDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        Timber.i("Device admin activated")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Timber.i("Device admin deactivated")
    }
}
