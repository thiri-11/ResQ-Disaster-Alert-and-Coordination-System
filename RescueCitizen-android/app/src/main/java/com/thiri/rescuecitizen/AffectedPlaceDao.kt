package com.thiri.rescuecitizen

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AffectedPlaceDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(place: AffectedPlaceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(list: List<AffectedPlaceEntity>)

    // ✅ LAST 24 HOURS ONLY
    @Query("""
        SELECT * FROM affected_places
        WHERE region = :region
          AND createdAt >= :cutoffUnixSec
        ORDER BY createdAt DESC
        LIMIT 300
    """)
    fun observeByRegionLast24h(
        region: String,
        cutoffUnixSec: Long
    ): Flow<List<AffectedPlaceEntity>>

    @Query("DELETE FROM affected_places WHERE createdAt < :cutoffUnixSec")
    suspend fun deleteOlderThan(cutoffUnixSec: Long)

    @Query("DELETE FROM affected_places WHERE id = :id")
    suspend fun deleteById(id: String)
}
