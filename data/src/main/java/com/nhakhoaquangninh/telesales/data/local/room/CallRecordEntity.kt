package com.nhakhoaquangninh.telesales.data.local.room

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.nhakhoaquangninh.telesales.data.local.SyncStatus

@Entity(tableName = "call_records", indices = [
    androidx.room.Index(value = ["startedAtMillis"]),
    androidx.room.Index(value = ["status", "startedAtMillis"])
])
data class CallRecordEntity(
    @PrimaryKey val id: String,
    val status: String = SyncStatus.PENDING.name,
    @androidx.room.ColumnInfo(defaultValue = "0") val uploadGeneration: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "0") val usesFullWorkName: Boolean = false,
    val recordingDecisionSource: String? = null,
    val lastRecoveryDecision: String? = null,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val recordingUri: String? = null,
    val phoneNumberFrom: String? = null,
    val phoneNumberTo: String? = null,
    val callType: String? = null,
    val durationSeconds: Int = 0,
    val callAtFormatted: String? = null,
    val failureReason: String? = null,
    val isAnswered: Boolean = true,
    val callId: String? = null,
    val ownerUserId: Int = -1,
    val careType: Int? = null,
    val startedAtMillis: Long = 0,
    val latitude: Double? = null,
    val longitude: Double? = null,
)
