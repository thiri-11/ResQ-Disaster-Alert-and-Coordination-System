package com.thiri.rescuecitizen

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AlertDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(alert: AlertEntity)

    @Query("SELECT * FROM alerts ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<AlertEntity>>

    @Query("DELETE FROM alerts WHERE id NOT IN (SELECT id FROM alerts ORDER BY createdAt DESC LIMIT :keep)")
    suspend fun keepOnlyLatest(keep: Int = 50)
}
