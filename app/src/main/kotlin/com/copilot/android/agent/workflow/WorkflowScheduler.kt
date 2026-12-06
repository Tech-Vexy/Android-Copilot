package com.copilot.android.agent.workflow

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.copilot.android.data.db.WorkflowDao
import com.copilot.android.data.db.WorkflowEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.Calendar
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules daily runs of workflows that have a [WorkflowEntity.scheduleTime]
 * ("HH:mm", 24h). Each workflow gets a unique WorkManager one-shot request
 * whose delay targets the next occurrence; [WorkflowTriggerWorker] re-arms
 * the schedule after every run, so the chain repeats daily.
 *
 * WorkManager persists requests across reboots and doze, which is why this
 * uses it instead of AlarmManager.
 */
@Singleton
class WorkflowScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /** (Re)schedules [entity] for its next daily occurrence, or cancels any
     *  pending run when it has no schedule. */
    fun schedule(entity: WorkflowEntity) {
        val uniqueName = uniqueName(entity.id)
        workManager.cancelUniqueWork(uniqueName)
        val time = entity.scheduleTime?.let(::parseScheduleTime)
        if (time == null) return

        val delayMs = millisUntilNextRun(time.first, time.second)
        val request = OneTimeWorkRequestBuilder<WorkflowTriggerWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(WorkflowTriggerWorker.KEY_WORKFLOW_ID to entity.id))
            .addTag(TAG_PREFIX + entity.id)
            .build()
        workManager.enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
        Timber.i(
            "Scheduled workflow '%s' daily at %02d:%02d (in %.1fh)",
            entity.name, time.first, time.second, delayMs / 3_600_000.0,
        )
    }

    fun cancel(workflowId: String) {
        workManager.cancelUniqueWork(uniqueName(workflowId))
    }

    /** Re-arms every scheduled workflow — call on app start so schedules
     *  survive process death even if WorkManager state was reset. */
    suspend fun rescheduleAll(dao: WorkflowDao) {
        dao.getScheduled().forEach { schedule(it) }
    }

    /** Parses "HH:mm" → (hour, minute); null when malformed. */
    private fun parseScheduleTime(raw: String): Pair<Int, Int>? {
        val parts = raw.trim().split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return if (h in 0..23 && m in 0..59) h to m else null
    }

    private fun millisUntilNextRun(hour: Int, minute: Int): Long {
        val now = Calendar.getInstance()
        val target = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (!target.after(now)) target.add(Calendar.DAY_OF_YEAR, 1)
        return target.timeInMillis - now.timeInMillis
    }

    private fun uniqueName(workflowId: String) = "workflow_schedule_$workflowId"

    companion object {
        const val TAG_PREFIX = "workflow_schedule_"
    }
}
