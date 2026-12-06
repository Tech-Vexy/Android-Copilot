package com.copilot.android.data.db

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import android.content.Context

@Database(
    entities = [WorkflowEntity::class, MemoryEntity::class, AuditLogEntity::class],
    version = 2,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class CopilotDatabase : RoomDatabase() {
    abstract fun workflowDao(): WorkflowDao
    abstract fun memoryDao(): MemoryDao
    abstract fun auditLogDao(): AuditLogDao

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
                ).addMigrations(MIGRATION_1_2).build().also { INSTANCE = it }
            }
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
}

class Converters {
    @TypeConverter
    fun fromStringList(value: String): List<String> =
        if (value.isEmpty()) emptyList() else value.split("||")

    @TypeConverter
    fun toStringList(list: List<String>): String = list.joinToString("||")
}
