package com.thiri.rescuecitizen

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SosSentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(x: SosSentEntity)

    @Query("SELECT * FROM sos_sent WHERE caseId = :caseId ORDER BY createdAt DESC LIMIT :limit")
    fun observeMine(caseId: String, limit: Int = 200): Flow<List<SosSentEntity>>

    @Query("DELETE FROM sos_sent WHERE caseId = :caseId")
    suspend fun clearMine(caseId: String)
}
