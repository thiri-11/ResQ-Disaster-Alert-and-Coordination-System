package com.thiri.rescuecitizen

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "affected_places")
data class AffectedPlaceEntity(
    @PrimaryKey val id: String,

    val region: String,

    // link to SOS case (optional, but very useful)
    val caseId: String? = null,

    // IN_PROGRESS / RESOLVED (optional)
    val status: String? = null,

    // FIRE / FLOOD / EARTHQUAKE
    val type: String,

    val severity: Int,

    val title: String,

    val note: String? = null,

    val lat: Double,
    val lng: Double,

    val createdAt: Long
)