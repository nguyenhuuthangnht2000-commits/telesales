package com.nhakhoaquangninh.telesales.call

import android.content.Context
import com.nhakhoaquangninh.telesales.domain.model.RecordingCandidate
import com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase
import com.nhakhoaquangninh.telesales.core.FileLogger
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.nhakhoaquangninh.telesales.UploadAudioWorker
import com.nhakhoaquangninh.telesales.data.local.SyncStatus
import com.nhakhoaquangninh.telesales.data.local.SyncStatusManager
import com.nhakhoaquangninh.telesales.data.local.TokenManager
import com.nhakhoaquangninh.telesales.domain.model.CallRecordMetadata

class UploadScheduler(context: Context) {
    private val appContext = context.applicationContext
    private val workManager = WorkManager.getInstance(appContext)
    private val syncStatusManager = SyncStatusManager.getInstance(appContext)

    @Synchronized
    fun restorePending(owner: Int, recordingId: String) {
        if (TokenManager.getInstance(appContext).getUserId() != owner) return
        val dao = TelesalesDatabase.getDatabase(appContext).callRecordDao()
        val row = dao.getById(recordingId) ?: return
        if (row.ownerUserId != owner || row.status !in setOf(SyncStatus.PENDING.name, "RETRYABLE", SyncStatus.UPLOADING.name)) return
        if (hasActiveWork(workName(recordingId))) return
        if (row.status == SyncStatus.UPLOADING.name && !row.usesFullWorkName &&
            hasActiveWork("Telesales_Upload_${recordingId.hashCode()}")) return
        if (TokenManager.getInstance(appContext).getUserId() != owner) return
        val metadata = syncStatusManager.metadataFrom(row, allowMissingRecording = true) ?: return
        if (row.status == SyncStatus.UPLOADING.name) {
            if (dao.resetInterruptedUpload(recordingId, owner, row.uploadGeneration,
                    row.updatedAtMillis, System.currentTimeMillis()) != 1) return
            FileLogger.logLocal(appContext, "UPLOAD_RECOVERY",
                "call_id=${metadata.callId} generation=${row.uploadGeneration} outcome=interrupted_reset")
        }
        enqueue(metadata, recordingId)
    }

    private fun hasActiveWork(name: String): Boolean =
        workManager.getWorkInfosForUniqueWork(name).get().any { !it.state.isFinished }

    private fun workName(id: String) = "Telesales_Upload_v2_$id"

    @Synchronized
    fun resumeReview(metadata: CallRecordMetadata, recordingId: String, missingOnly: Boolean = false,
                     automaticCandidate: RecordingCandidate? = null, resolvedAmbiguity: Boolean = false,
                     selectedUri: String? = null): Boolean {
        if (automaticCandidate == null && (selectedUri == null || selectedUri != metadata.recordingUri)) return false
        if (automaticCandidate != null && (selectedUri != null || automaticCandidate.uri != metadata.recordingUri)) return false
        if (metadata.ownerUserId != TokenManager.getInstance(appContext).getUserId()) return false
        val status = syncStatusManager.getStatus(recordingId)
        if (missingOnly && (status != SyncStatus.NEEDS_REVIEW ||
                syncStatusManager.getFailureReason(recordingId) !in SyncStatusManager.missingRecordingReasons)) return false
        if (status != SyncStatus.FAILED && status != SyncStatus.NEEDS_REVIEW) return false
        return enqueue(metadata, recordingId, automaticCandidate, replaceReview = true, resolvedAmbiguity = resolvedAmbiguity)
    }

    fun enqueue(metadata: CallRecordMetadata, automaticCandidate: RecordingCandidate? = null) =
        enqueue(metadata, syncStatusManager.existingId(metadata.callId) ?: metadata.callId, automaticCandidate)

    @Synchronized
    fun enqueue(metadata: CallRecordMetadata, recordingId: String, automaticCandidate: RecordingCandidate? = null,
                replaceReview: Boolean = false, resolvedAmbiguity: Boolean = false): Boolean {
        val effectiveCareType = metadata.careType
            ?: TokenManager.getInstance(appContext).getSelectedCareTypeValue()
        val enrichedMetadata = if (metadata.careType == null && effectiveCareType != null) {
            metadata.copy(careType = effectiveCareType)
        } else {
            metadata
        }
        val reservation = syncStatusManager.reserveRecording(recordingId, enrichedMetadata, SyncStatus.PENDING,
            automaticCandidate, replaceReview, resolvedAmbiguity = resolvedAmbiguity)
        if (reservation == null || reservation.conflictReason != null) {
            if (syncStatusManager.getStatus(recordingId) == SyncStatus.NEEDS_REVIEW) {
                com.nhakhoaquangninh.telesales.ServiceLocator.complianceNotifier.notifyHistoryChanged()
            }
            return false
        }
        val generation = reservation.generation
        val policy = if (replaceReview) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        val source = syncStatusManager.decisionSource(recordingId) ?: "initial"
        val strictReview = source == "auto_resolved" || source == "legacy_review"
        val input = Data.Builder()
            .putLong(UploadAudioWorker.KEY_GENERATION, generation)
            .putBoolean(UploadAudioWorker.KEY_RESOLVED_AMBIGUITY, strictReview)
            .putString(UploadAudioWorker.KEY_RECORDING_URI, enrichedMetadata.recordingUri)
            .putString(UploadAudioWorker.KEY_RECORDING_ID, recordingId)
            .putString(UploadAudioWorker.KEY_PHONE_FROM, enrichedMetadata.phoneNumberFrom)
            .putString(UploadAudioWorker.KEY_PHONE_TO, enrichedMetadata.phoneNumberTo)
            .putString(UploadAudioWorker.KEY_CALL_TYPE, enrichedMetadata.callType.wireValue)
            .putInt(UploadAudioWorker.KEY_DURATION, enrichedMetadata.durationSeconds)
            .putString(UploadAudioWorker.KEY_CALL_AT, enrichedMetadata.callAtFormatted)
            .putBoolean(UploadAudioWorker.KEY_IS_ANSWERED, enrichedMetadata.isAnswered)
            .putString(UploadAudioWorker.KEY_CALL_ID, enrichedMetadata.callId)
            .putInt(UploadAudioWorker.KEY_OWNER_USER_ID, enrichedMetadata.ownerUserId)
            .putLong(UploadAudioWorker.KEY_STARTED_AT_MILLIS, enrichedMetadata.startedAtMillis)
            .apply {
                enrichedMetadata.latitude?.let { putDouble(UploadAudioWorker.KEY_LATITUDE, it) }
                enrichedMetadata.longitude?.let { putDouble(UploadAudioWorker.KEY_LONGITUDE, it) }
                if (effectiveCareType != null) {
                    putInt(UploadAudioWorker.KEY_CARE_TYPE, effectiveCareType)
                }
            }
            .build()
        val request = OneTimeWorkRequestBuilder<UploadAudioWorker>()
            .addTag("owner_${metadata.ownerUserId}")
            .setInputData(input)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(
                androidx.work.BackoffPolicy.EXPONENTIAL,
                15_000L,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
            .build()
        com.nhakhoaquangninh.telesales.core.FileLogger.logLocal(appContext, "UPLOAD_ENQUEUE",
            "call_id=${metadata.callId} search_id=${metadata.startedAtMillis}_${metadata.callType.wireValue} " +
                "requested_work_id=${request.id} generation=$generation source=$source policy=$policy network=CONNECTED backoff=EXPONENTIAL base_backoff_s=15 " +
                "enqueue_outcome=requested")
        return try {
            workManager.enqueueUniqueWork(workName(recordingId), policy, request).result.get()
            true
        } catch (error: java.util.concurrent.ExecutionException) {
            FileLogger.logLocal(appContext, "UPLOAD_ENQUEUE",
                "call_id=${metadata.callId} generation=$generation outcome=failed error=${error.cause?.javaClass?.simpleName}")
            false
        }
    }
}
