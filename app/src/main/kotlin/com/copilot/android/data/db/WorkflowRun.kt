package com.copilot.android.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * One row per workflow execution — the run history behind the aggregate
 * `run_count`/`last_run_at` columns on [WorkflowEntity].
 */
@Entity(
    tableName = "workflow_runs",
    indices = [Index(value = ["workflow_id", "started_at"])],
)
data class WorkflowRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "workflow_id") val workflowId: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "finished_at") val finishedAt: Long,
    /** "manual" (Workflows screen), "scheduled" (WorkManager), "assistant" (chat). */
    @ColumnInfo(name = "trigger_source") val triggerSource: String,
    /** "success" | "partial" | "failed" */
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "steps_total") val stepsTotal: Int,
    @ColumnInfo(name = "steps_succeeded") val stepsSucceeded: Int,
    @ColumnInfo(name = "error_summary") val errorSummary: String?,
)

@Dao
interface WorkflowRunDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(run: WorkflowRunEntity)

    @Query("SELECT * FROM workflow_runs WHERE workflow_id = :workflowId ORDER BY started_at DESC LIMIT :limit")
    fun recentForWorkflow(workflowId: String, limit: Int = 20): Flow<List<WorkflowRunEntity>>

    @Query("SELECT * FROM workflow_runs ORDER BY started_at DESC LIMIT :limit")
    fun recent(limit: Int = 50): Flow<List<WorkflowRunEntity>>

    @Query("DELETE FROM workflow_runs WHERE workflow_id = :workflowId")
    suspend fun deleteForWorkflow(workflowId: String)

    @Query("DELETE FROM workflow_runs")
    suspend fun deleteAll()
}
