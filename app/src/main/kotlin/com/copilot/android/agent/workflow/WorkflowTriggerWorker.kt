package com.copilot.android.agent.workflow

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.copilot.android.data.db.WorkflowDao
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber

/**
 * Fires a scheduled workflow once, then re-arms the daily schedule via
 * [WorkflowScheduler]. Runs with whatever privileges the app currently has —
 * privileged steps simply fail if e.g. Shizuku is down, same as a manual run.
 */
@HiltWorker
class WorkflowTriggerWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val workflowDao: WorkflowDao,
    private val workflowAgent: WorkflowAgent,
    private val scheduler: WorkflowScheduler,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val workflowId = inputData.getString(KEY_WORKFLOW_ID)
            ?: return Result.failure()
        val entity = workflowDao.getById(workflowId)
        if (entity == null || entity.scheduleTime == null) {
            Timber.i("Scheduled workflow %s gone or unscheduled — not running", workflowId)
            return Result.success()
        }

        Timber.i("Scheduled trigger firing for workflow '%s'", entity.name)
        val results = workflowAgent.executeWorkflow(entity, WorkflowAgent.TRIGGER_SCHEDULED)
        val failures = results.filterIsInstance<StepResult.Failure>()
        Timber.i(
            "Scheduled workflow '%s' finished: %d/%d steps ok",
            entity.name, results.size - failures.size, results.size,
        )

        // Re-arm for the next day regardless of outcome — a failed run
        // shouldn't silently disable the schedule.
        scheduler.schedule(entity)
        return Result.success()
    }

    companion object {
        const val KEY_WORKFLOW_ID = "workflow_id"
    }
}
