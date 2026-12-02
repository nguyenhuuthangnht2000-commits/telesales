package com.nhakhoaquangninh.telesales.data.local

import android.content.Context
import com.nhakhoaquangninh.telesales.domain.model.CallRecordingWindow
import com.nhakhoaquangninh.telesales.domain.model.RecordingCandidate
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchPolicy
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult
import com.nhakhoaquangninh.telesales.domain.model.CallRecordMetadata
import com.nhakhoaquangninh.telesales.domain.model.CallType

enum class SyncStatus {
    PENDING,
    UPLOADING,
    SYNCED,
    FAILED,
    NEEDS_REVIEW
}

data class RecordingReservation(val generation: Long, val conflictReason: String? = null)

class SyncStatusManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val database =
        com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase.getDatabase(context)
    private val dao = database.callRecordDao()

    companion object {
        const val USER_SELECTED = "user_selected"
        const val SELECTION_REQUIRED = "selection_required"

        fun automaticRetrySource(previousSource: String?, previousUri: String?, requestedUri: String?): String? {
            if (previousSource != USER_SELECTED) return "auto_matched"
            return USER_SELECTED.takeIf { previousUri != null && previousUri == requestedUri }
        }

        val missingRecordingReasons = listOf("recording_missing", "DURATION_UNAVAILABLE", "INVALID_SIZE",
            "DURATION_MISMATCH", "empty_recording", "recording_unreadable")

        @Volatile
        private var instance: SyncStatusManager? = null

        fun getInstance(context: Context): SyncStatusManager =
            instance ?: synchronized(this) {
                instance ?: SyncStatusManager(context.applicationContext).also { instance = it }
            }
    }

    fun transitionUpload(id: String, generation: Long, status: SyncStatus, reason: String? = null,
                         requireUploading: Boolean = false): Boolean =
        dao.transitionUpload(id, generation, status.name, reason, System.currentTimeMillis(), requireUploading) == 1

    fun isUploading(id: String, generation: Long): Boolean = dao.getById(id)?.let {
        it.uploadGeneration == generation && it.status == SyncStatus.UPLOADING.name
    } == true

    @Synchronized
    fun setFailure(recordingId: String, reason: String, status: SyncStatus = SyncStatus.FAILED) {
        val existing = dao.getById(recordingId)
        val entity = existing?.copy(
            status = status.name,
            failureReason = reason,
            updatedAtMillis = System.currentTimeMillis()
        ) ?: com.nhakhoaquangninh.telesales.data.local.room.CallRecordEntity(
            id = recordingId,
            status = status.name,
            failureReason = reason,
            updatedAtMillis = System.currentTimeMillis()
        )
        dao.insert(entity)
    }

    @Synchronized
    fun reserveRecording(id: String, metadata: CallRecordMetadata, status: SyncStatus,
                         automaticCandidate: RecordingCandidate? = null, replaceReview: Boolean = false,
                         workerGeneration: Long? = null, resolvedAmbiguity: Boolean = false): RecordingReservation? {
        var conflictReason: String? = null
        var conflictingCalls = 0
        val result = database.runInTransaction(java.util.concurrent.Callable {
            val row = dao.getById(id)
            val previous = row?.uploadGeneration ?: 0L
            if (row != null && (row.ownerUserId > 0 && row.ownerUserId != metadata.ownerUserId ||
                    row.callId != null && row.callId != metadata.callId)) return@Callable null
            if (workerGeneration != null && (previous != workerGeneration || row?.status != SyncStatus.UPLOADING.name)) {
                return@Callable null
            }
            val retrySource = automaticRetrySource(row?.recordingDecisionSource, row?.recordingUri, metadata.recordingUri)
            val explicitSelection = replaceReview && automaticCandidate == null
            if (retrySource == null && !explicitSelection) return@Callable null
            if (replaceReview) {
                if (row?.status !in setOf(SyncStatus.NEEDS_REVIEW.name, SyncStatus.FAILED.name)) return@Callable null
                if (resolvedAmbiguity && (automaticCandidate == null || row?.status != SyncStatus.NEEDS_REVIEW.name ||
                        row.failureReason != "AMBIGUOUS_MATCH")) return@Callable null
                if (automaticCandidate != null && (row?.failureReason == SELECTION_REQUIRED ||
                        (row?.status == SyncStatus.NEEDS_REVIEW.name && row.recordingDecisionSource == USER_SELECTED))) return@Callable null
                if (!resolvedAmbiguity && automaticCandidate != null && row?.failureReason == "AMBIGUOUS_MATCH") return@Callable null
            } else if (workerGeneration == null && row != null) {
                if (row.status == SyncStatus.NEEDS_REVIEW.name || row.status == SyncStatus.SYNCED.name ||
                    row.status == SyncStatus.UPLOADING.name) return@Callable null
                if ((row.status == SyncStatus.PENDING.name || row.status == "RETRYABLE") &&
                    row.recordingUri != metadata.recordingUri) return@Callable null
            }
            // A queued job with the legacy hash name may still exist after an upgrade.
            val retiringLegacyWork = workerGeneration == null && row?.usesFullWorkName == false
            val generation = if (replaceReview || retiringLegacyWork) previous + 1 else previous
            val uri = metadata.recordingUri
            val conflict = uri != null && dao.claimedByOtherCall(uri, id, metadata.callId, metadata.ownerUserId)
            val otherMatches = automaticCandidate.takeUnless { retrySource == USER_SELECTED }?.let { candidate ->
                val times = listOfNotNull(candidate.modifiedAtMillis, candidate.addedAtMillis)
                dao.unresolvedNearRecording(id, times.min() - RecordingMatchPolicy.FALLBACK_LATE_MILLIS,
                    times.max() + RecordingMatchPolicy.FALLBACK_EARLY_MILLIS).filter { row ->
                    val window = CallRecordingWindow(row.startedAtMillis,
                        row.startedAtMillis + row.durationSeconds * 1000L, row.durationSeconds)
                    val phone = if (row.callType == CallType.INCOMING.wireValue) row.phoneNumberFrom else row.phoneNumberTo
                    RecordingMatchPolicy.match(window, listOf(candidate), phone) is RecordingMatchResult.Matched ||
                        RecordingMatchPolicy.matchFallback(window, phone, listOf(candidate)) is RecordingMatchResult.Matched
                }
            }.orEmpty()
            for (row in otherMatches) {
                if (row.ownerUserId == metadata.ownerUserId && row.failureReason != SELECTION_REQUIRED) {
                    setFailure(row.id, "AMBIGUOUS_MATCH", SyncStatus.NEEDS_REVIEW)
                }
            }
            if (conflict || otherMatches.isNotEmpty()) {
                conflictReason = if (conflict) "file_claimed_by_other_call" else "overlapping_calls"
                conflictingCalls = otherMatches.size
                val needsSelection = row?.failureReason == SELECTION_REQUIRED ||
                    (replaceReview && automaticCandidate == null) || row?.recordingDecisionSource == USER_SELECTED
                setMetadata(id, SyncStatus.NEEDS_REVIEW, metadata.copy(recordingUri = null),
                    if (needsSelection) SELECTION_REQUIRED else "AMBIGUOUS_MATCH")
            } else {
                val source = when {
                    !replaceReview -> row?.recordingDecisionSource
                    resolvedAmbiguity -> "auto_resolved"
                    automaticCandidate != null -> retrySource
                    else -> USER_SELECTED
                }
                setMetadata(id, status, metadata, generation = generation, source = source,
                    usesFullWorkName = workerGeneration == null || row?.usesFullWorkName == true)
            }
            RecordingReservation(if (conflictReason == null) generation else previous, conflictReason)
        })
        if (conflictReason != null) {
            com.nhakhoaquangninh.telesales.core.FileLogger.logLocal(appContext, "RECORDING_CONFLICT",
                "call_id=${metadata.callId} action=needs_review reason=$conflictReason overlapping_calls=$conflictingCalls room_updated=true")
        }
        return result
    }

    fun decisionSource(id: String): String? = dao.getById(id)?.recordingDecisionSource

    @Synchronized
    fun saveInitialReview(metadata: CallRecordMetadata, reason: String): Boolean =
        database.runInTransaction(java.util.concurrent.Callable {
            if (dao.getByCallId(metadata.callId) != null) return@Callable false
            setMetadata(metadata.callId, SyncStatus.NEEDS_REVIEW, metadata, reason)
            true
        })

    fun existingId(callId: String): String? = dao.getByCallId(callId)?.id

    @Synchronized
    fun setMetadata(
        recordingId: String,
        status: SyncStatus,
        metadata: CallRecordMetadata?,
        reason: String? = null,
        generation: Long? = null,
        source: String? = null,
        usesFullWorkName: Boolean? = null
    ) {
        val existing = dao.getById(recordingId)
        val entity = com.nhakhoaquangninh.telesales.data.local.room.CallRecordEntity(
            id = recordingId,
            usesFullWorkName = usesFullWorkName ?: existing?.usesFullWorkName ?: false,
            recordingDecisionSource = source ?: existing?.recordingDecisionSource,
            lastRecoveryDecision = existing?.takeIf { generation == null || generation == it.uploadGeneration }?.lastRecoveryDecision,
            uploadGeneration = generation ?: existing?.uploadGeneration ?: 0,
            status = status.name,
            updatedAtMillis = System.currentTimeMillis(),
            recordingUri = if (metadata != null) metadata.recordingUri else existing?.recordingUri,
            phoneNumberFrom = metadata?.phoneNumberFrom ?: existing?.phoneNumberFrom,
            phoneNumberTo = metadata?.phoneNumberTo ?: existing?.phoneNumberTo,
            callType = metadata?.callType?.wireValue ?: existing?.callType,
            durationSeconds = metadata?.durationSeconds ?: existing?.durationSeconds ?: 0,
            callAtFormatted = metadata?.callAtFormatted ?: existing?.callAtFormatted,
            failureReason = reason,
            isAnswered = metadata?.isAnswered ?: existing?.isAnswered ?: true,
            callId = metadata?.callId ?: existing?.callId,
            ownerUserId = metadata?.ownerUserId ?: existing?.ownerUserId ?: -1,
            careType = metadata?.careType ?: existing?.careType,
            latitude = metadata?.latitude ?: existing?.latitude,
            longitude = metadata?.longitude ?: existing?.longitude,
            startedAtMillis = metadata?.startedAtMillis ?: existing?.startedAtMillis ?: 0L
        )
        dao.insert(entity)
    }

    @Synchronized
    fun getStatus(recordingId: String): SyncStatus {
        val entity = dao.getById(recordingId) ?: return SyncStatus.PENDING
        return runCatching { SyncStatus.valueOf(entity.status) }.getOrDefault(SyncStatus.PENDING)
    }

    @Synchronized
    fun getMetadata(recordingId: String, allowMissingRecording: Boolean = false): CallRecordMetadata? {
        val entity = dao.getById(recordingId) ?: return null
        return metadataFrom(entity, allowMissingRecording)
    }

    fun metadataFrom(entity: com.nhakhoaquangninh.telesales.data.local.room.CallRecordEntity,
                     allowMissingRecording: Boolean = false): CallRecordMetadata? {
        val callTypeStr = entity.callType ?: return null
        val callType = CallType.fromWire(callTypeStr) ?: return null
        val recordingUri = entity.recordingUri.takeIf { !it.isNullOrBlank() }
        if (!allowMissingRecording && entity.isAnswered && recordingUri == null) return null
        val callId = entity.callId ?: return null

        return CallRecordMetadata(
            callId = callId,
            ownerUserId = entity.ownerUserId,
            startedAtMillis = entity.startedAtMillis,
            recordingUri = recordingUri,
            phoneNumberFrom = entity.phoneNumberFrom,
            phoneNumberTo = entity.phoneNumberTo,
            callType = callType,
            durationSeconds = entity.durationSeconds,
            callAtFormatted = entity.callAtFormatted,
            isAnswered = entity.isAnswered,
            latitude = entity.latitude,
            longitude = entity.longitude,
            careType = entity.careType
        )
    }

    @Synchronized
    fun getFailureReason(recordingId: String): String? {
        return dao.getById(recordingId)?.failureReason
    }

    fun diagnosticSummary(ownerUserId: Int): String {
        val counts = listOf("PENDING", "UPLOADING", "FAILED", "NEEDS_REVIEW", "RETRYABLE")
            .joinToString(" ") { "${it.lowercase()}=${dao.countDiagnosticStatus(ownerUserId, it)}" }
        val oldest = dao.oldestUnresolvedCall(ownerUserId)
        return "$counts oldest_unresolved_age_ms=${oldest?.let { (System.currentTimeMillis() - it).coerceAtLeast(0) } ?: -1}"
    }

    @Synchronized
    fun removeStatus(recordingId: String) {
        dao.delete(recordingId)
    }
}
