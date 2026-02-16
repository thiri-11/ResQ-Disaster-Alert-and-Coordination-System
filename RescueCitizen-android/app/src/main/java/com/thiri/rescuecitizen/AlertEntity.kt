package com.thiri.rescuecitizen

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "alerts")
data class AlertEntity(
    @PrimaryKey val id: String,

    // optional but useful if you later filter by region
    val region: String? = null,

    val message: String,
    val severity: String,     // LOW / MEDIUM / HIGH / CRITICAL
    val createdAt: Long       // unix seconds
)