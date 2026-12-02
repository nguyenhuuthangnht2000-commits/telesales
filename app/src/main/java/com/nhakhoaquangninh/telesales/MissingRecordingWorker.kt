package com.nhakhoaquangninh.telesales

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.nhakhoaquangninh.telesales.core.FileLogger
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.nhakhoaquangninh.telesales.call.CallLogEntry
import com.nhakhoaquangninh.telesales.data.local.SyncStatusManager
import com.nhakhoaquangninh.telesales.data.local.TokenManager
import com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase
import com.nhakhoaquangninh.telesales.domain.model.CallType
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult
import com.nhakhoaquangninh.telesales.domain.model.RecordingReviewReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MissingRecordingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        val owner = TokenManager.getInstance(app).getUserId()
        if (owner <= 0) return@withContext Result.success()
        val dao = TelesalesDatabase.getDatabase(app).callRecordDao()
        val manager = SyncStatusManager.getInstance(app)
        val reconcilePending = inputData.getBoolean(RECONCILE_PENDING, true)
        if (reconcilePending) {
            try {
                for (recordingId in dao.getUploadRecoveryIds(owner)) {
                    ServiceLocator.uploadScheduler.restorePending(owner, recordingId)
                }
            } catch (error: java.util.concurrent.ExecutionException) {
                FileLogger.logLocal(app, "UPLOAD_RECOVERY", "outcome=query_failed error=${error.cause?.javaClass?.simpleName}")
                return@withContext Result.retry()
            }
        }
        val now = System.currentTimeMillis()
        val recent = now - TimeUnit.DAYS.toMillis(1)
        val recentCutoff = if (reconcilePending) now - TimeUnit.MINUTES.toMillis(1) else now
        val batch = dao.getMissingRecordings(owner, recent, recentCutoff, now - TimeUnit.HOURS.toMillis(6),
            SyncStatusManager.missingRecordingReasons + "AMBIGUOUS_MATCH")
        var scanned = 0
        var requested = 0
        var skipped = 0
        for (row in batch) {
            if (dao.claimRecoveryScan(row.id, owner, row.updatedAtMillis, now) == 0) {
                skipped++
                continue
            }
            scanned++
            fun record(action: String, reason: String, count: Int? = null) {
                val decision = "action=$action reason=$reason eligible=${count ?: "unknown"}"
                if (dao.recordRecoveryDecision(row.id, row.uploadGeneration, decision) > 0) {
                    FileLogger.logLocal(app, "RECOVERY_DECISION", "scan_id=$id call_id=${row.callId ?: "unknown"} " +
                        "generation=${row.uploadGeneration} $decision")
                }
            }
            fun moveToReview(reason: String) {
                if (dao.updateReviewReason(row.id, owner, row.uploadGeneration, row.failureReason, reason, now) > 0) {
                    ServiceLocator.complianceNotifier.notifyHistoryChanged()
                }
            }
            if (row.recordingDecisionSource == SyncStatusManager.USER_SELECTED) {
                moveToReview(SyncStatusManager.SELECTION_REQUIRED)
                continue
            }
            val metadata = manager.metadataFrom(row, allowMissingRecording = true)
            if (metadata == null) {
                record("skip", "invalid_metadata")
                continue
            }
            val phone = if (metadata.callType == CallType.INCOMING) metadata.phoneNumberFrom else metadata.phoneNumberTo
            val call = CallLogEntry(phone, metadata.callType, metadata.startedAtMillis, metadata.durationSeconds)
            val ambiguous = row.failureReason == "AMBIGUOUS_MATCH"
            val candidate = if (ambiguous) {
                val decision = ServiceLocator.recordingLocator.reviewDecision(call)
                val resolved = decision.recording
                if (resolved == null) {
                    if (decision.reason == "recording_too_large") moveToReview(decision.reason)
                    record("wait", decision.reason, decision.eligibleCount)
                    continue
                }
                resolved
            } else {
                when (val match = ServiceLocator.recordingLocator.findMatch(call)) {
                    is RecordingMatchResult.Matched -> match.recording
                    is RecordingMatchResult.NeedsReview -> {
                        when (match.reason) {
                            RecordingReviewReason.AMBIGUOUS_MATCH -> moveToReview("AMBIGUOUS_MATCH")
                            RecordingReviewReason.RECORDING_TOO_LARGE -> moveToReview("recording_too_large")
                            else -> Unit
                        }
                        record("wait", match.reason.name)
                        continue
                    }
                    RecordingMatchResult.NotFound -> {
                        record("wait", "not_found", 0)
                        continue
                    }
                }
            }
            val accepted = ServiceLocator.uploadScheduler.resumeReview(metadata.copy(recordingUri = candidate.uri), row.id,
                missingOnly = !ambiguous, automaticCandidate = candidate, resolvedAmbiguity = ambiguous)
            if (accepted) {
                requested++
                // A successful reservation advances the generation and cannot be repeated for this row.
                FileLogger.logLocal(app, "RECOVERY_DECISION", "scan_id=$id call_id=${metadata.callId} " +
                    "previous_generation=${row.uploadGeneration} action=enqueue_requested reason=unique_match eligible=1")
            } else {
                val reason = when {
                    dao.claimedByOtherCall(candidate.uri, row.id, metadata.callId, owner) -> "file_claimed_by_other_call"
                    manager.getFailureReason(row.id) == "AMBIGUOUS_MATCH" -> "ambiguous_or_competing_call"
                    else -> "reservation_declined"
                }
                record("wait", reason, 1)
            }
        }
        FileLogger.logLocal(app, "RECOVERY_SCAN",
            "scan_id=$id batch=${batch.size} scanned=$scanned skipped=$skipped enqueue_requested=$requested")
        Result.success()
    }

    companion object {
        private const val RECONCILE_PENDING = "reconcile_pending"

        fun observe(context: Context) {
            val app = context.applicationContext
            val work = WorkManager.getInstance(app)
            work.enqueueUniquePeriodicWork("missing-recording-catchup", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<MissingRecordingWorker>(15, TimeUnit.MINUTES).build())
            work.enqueueUniqueWork("pending-upload-startup", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<MissingRecordingWorker>()
                    .setInputData(androidx.work.workDataOf(RECONCILE_PENDING to true)).build())
            val handler = Handler(Looper.getMainLooper())
            val changes = Channel<Unit>(Channel.CONFLATED)
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    changes.trySend(Unit)
                }
            }
            try {
                app.contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
                CoroutineScope(Dispatchers.IO).launch {
                    for (change in changes) {
                        delay(1500L)
                        changes.tryReceive()
                        val request = OneTimeWorkRequestBuilder<MissingRecordingWorker>()
                            .setInputData(androidx.work.workDataOf(RECONCILE_PENDING to false)).build()
                        try {
                            work.enqueueUniqueWork("missing-recording-change", ExistingWorkPolicy.APPEND_OR_REPLACE,
                                request).result.get()
                            work.getWorkInfoByIdFlow(request.id).first { it == null || it.state.isFinished }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            FileLogger.logLocal(app, "RECOVERY_OBSERVER",
                                "outcome=scan_failed error=${error.javaClass.simpleName} fallback=periodic")
                        }
                    }
                }
            } catch (error: SecurityException) {
                FileLogger.logLocal(app, "RECOVERY_OBSERVER", "outcome=permission_denied fallback=periodic")
            }
        }
    }
}
