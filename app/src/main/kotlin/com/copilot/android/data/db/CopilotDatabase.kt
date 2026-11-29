package com.copilot.android.data.db

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import android.content.Context

@Database(
    entities = [WorkflowEntity::class, MemoryEntity::class],
    version = 1,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class CopilotDatabase : RoomDatabase() {
    abstract fun workflowDao(): WorkflowDao
    abstract fun memoryDao(): MemoryDao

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
                ).build().also { INSTANCE = it }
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
