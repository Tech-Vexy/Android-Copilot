package com.copilot.android.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** A single persisted user fact / preference in the long-term memory store. */
@Entity(
    tableName = "memories",
    indices = [Index(value = ["category", "key"])],
)
data class MemoryEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "category") val category: String, // "contact_pref", "app_pref", "general"
    @ColumnInfo(name = "key") val key: String,
    @ColumnInfo(name = "value") val value: String,
    @ColumnInfo(name = "summary") val summary: String, // human-readable, shown in profile screen
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "source_session_id") val sourceSessionId: String? = null,
)

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY updated_at DESC")
    fun getAllMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE category = :category ORDER BY updated_at DESC")
    fun getByCategory(category: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE `key` = :key AND category = :category LIMIT 1")
    suspend fun findByKey(category: String, key: String): MemoryEntity?

    @Query("SELECT * FROM memories WHERE summary LIKE '%' || :query || '%' ORDER BY updated_at DESC LIMIT :limit")
    suspend fun search(query: String, limit: Int = 10): List<MemoryEntity>

    @Query("SELECT * FROM memories ORDER BY updated_at DESC LIMIT :limit")
    suspend fun getTopK(limit: Int = 20): List<MemoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(memory: MemoryEntity)

    @Update
    suspend fun update(memory: MemoryEntity)

    @Delete
    suspend fun delete(memory: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM memories")
    suspend fun deleteAll()
}
