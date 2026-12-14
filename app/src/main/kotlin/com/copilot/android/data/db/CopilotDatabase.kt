package com.copilot.android.data.db

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import android.content.Context

@Database(
    entities = [
        WorkflowEntity::class,
        MemoryEntity::class,
        AuditLogEntity::class,
        ChatSessionEntity::class,
        ChatMessageEntity::class,
        WorkflowRunEntity::class,
        ToolStatEntity::class,
    ],
    version = 4,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class CopilotDatabase : RoomDatabase() {
    abstract fun workflowDao(): WorkflowDao
    abstract fun memoryDao(): MemoryDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun chatSessionDao(): ChatSessionDao
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun workflowRunDao(): WorkflowRunDao
    abstract fun toolStatDao(): ToolStatDao

    companion object {
        const val DATABASE_NAME = "copilot_db"

        @Volatile
        private var INSTANCE: CopilotDatabase? = null

        fun getDatabase(context: Context): CopilotDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CopilotDatabase::class.java,
                    DATABASE_NAME
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build().also { INSTANCE = it }
            }

        /** v1 → v2: adds the audit_log table (new entity, no column changes). */
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `audit_log` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`timestamp` INTEGER NOT NULL, " +
                        "`tool_name` TEXT NOT NULL, " +
                        "`args_summary` TEXT NOT NULL, " +
                        "`success` INTEGER NOT NULL, " +
                        "`result_summary` TEXT NOT NULL, " +
                        "`risk_tier` TEXT NOT NULL)",
                )
            }
        }

        /** v2 → v3: adds workflows.schedule_time for daily scheduled runs. */
        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `workflows` ADD COLUMN `schedule_time` TEXT")
            }
        }

        /**
         * v3 → v4: adds chat history (chat_sessions/chat_messages), workflow
         * run history (workflow_runs), persisted tool stats (tool_stats), and
         * indexes on audit_log.timestamp and memories(category, key).
         */
        val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chat_sessions` (" +
                        "`id` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "`message_count` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chat_messages` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`session_id` TEXT NOT NULL, " +
                        "`client_id` TEXT NOT NULL, " +
                        "`from_user` INTEGER NOT NULL, " +
                        "`text` TEXT NOT NULL, " +
                        "`timestamp` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_chat_messages_session_id_timestamp` " +
                        "ON `chat_messages` (`session_id`, `timestamp`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `workflow_runs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`workflow_id` TEXT NOT NULL, " +
                        "`started_at` INTEGER NOT NULL, " +
                        "`finished_at` INTEGER NOT NULL, " +
                        "`trigger_source` TEXT NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "`steps_total` INTEGER NOT NULL, " +
                        "`steps_succeeded` INTEGER NOT NULL, " +
                        "`error_summary` TEXT)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_workflow_runs_workflow_id_started_at` " +
                        "ON `workflow_runs` (`workflow_id`, `started_at`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tool_stats` (" +
                        "`tool_name` TEXT NOT NULL, " +
                        "`successes` INTEGER NOT NULL, " +
                        "`failures` INTEGER NOT NULL, " +
                        "`last_used_at` INTEGER NOT NULL, " +
                        "`last_duration_ms` INTEGER NOT NULL, " +
                        "`last_succeeded` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`tool_name`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_audit_log_timestamp` " +
                        "ON `audit_log` (`timestamp`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_memories_category_key` " +
                        "ON `memories` (`category`, `key`)",
                )
            }
        }
    }
}

class Converters {
    @TypeConverter
    fun fromStringList(value: String): List<String> =
        if (value.isEmpty()) emptyList() else value.split("||")

    @TypeConverter
    fun toStringList(list: List<String>): String = list.joinToString("||")
}
