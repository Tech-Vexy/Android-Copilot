package com.copilot.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.copilot.android.agent.orchestrator.AgentRunner
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Handles Confirm/Cancel taps on [ConfirmationNotifier] notifications.
 * Not exported — only explicit PendingIntents from this app can reach it.
 */
@AndroidEntryPoint
class CopilotConfirmationReceiver : BroadcastReceiver() {

    @Inject
    lateinit var agentRunner: AgentRunner

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onReceive(context: Context, intent: Intent) {
        val actionId = intent.getStringExtra(EXTRA_ACTION_ID) ?: return
        val approve = intent.getBooleanExtra(EXTRA_APPROVE, false)
        val pending = goAsync()
        scope.launch {
            try {
                if (approve) {
                    // confirmAction returns a cold Flow of AgentEvents; collect it
                    // so the resumed observe–act loop actually runs.
                    agentRunner.confirmAction(actionId).collect {}
                } else {
                    agentRunner.rejectAction(actionId)
                }
            } catch (e: Exception) {
                Timber.w(e, "Confirmation decision failed for %s", actionId)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_ACTION_ID = "com.copilot.android.extra.ACTION_ID"
        const val EXTRA_APPROVE = "com.copilot.android.extra.APPROVE"
    }
}
