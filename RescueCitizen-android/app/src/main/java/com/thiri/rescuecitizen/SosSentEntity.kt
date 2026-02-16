package com.thiri.rescuecitizen

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sos_sent")
data class SosSentEntity(
    @PrimaryKey val id: String,
    val caseId: String,
    val region: String,
    val type: String,
    val note: String?,
    val lat: Double,
    val lng: Double,
    val createdAt: Long
)
