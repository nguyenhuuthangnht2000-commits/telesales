package com.nhakhoaquangninh.telesales.data.local.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface CallRecordDao {
    @Query("""UPDATE call_records SET status = 'NEEDS_REVIEW', failureReason = 'selection_required',
        recordingUri = NULL, updatedAtMillis = :now WHERE id = :id AND ownerUserId = :owner
        AND status = 'FAILED' AND isAnswered = 1 AND recordingDecisionSource = 'user_selected'
        AND recordingUri = :uri AND uploadGeneration = :generation AND updatedAtMillis = :previous""")
    fun requestMissingFileSelection(id: String, owner: Int, uri: String, generation: Long, previous: Long, now: Long): Int

    @Query("""UPDATE call_records SET status = 'NEEDS_REVIEW',
        failureReason = CASE WHEN recordingDecisionSource = 'user_selected'
            THEN 'selection_required' ELSE 'recording_missing' END,
        recordingUri = NULL, updatedAtMillis = :now WHERE id = :id AND ownerUserId = :owner
        AND recordingUri = :uri AND updatedAtMillis = :previous AND status IN ('PENDING','FAILED','RETRYABLE')""")
    fun markInvalidBatchCandidate(id: String, owner: Int, uri: String, previous: Long, now: Long): Int

    @Query("SELECT COUNT(*) FROM call_records WHERE ownerUserId = :ownerUserId AND status = :status")
    fun countDiagnosticStatus(ownerUserId: Int, status: String): Int

    @Query("""SELECT COUNT(*) FROM call_records WHERE ownerUserId = :owner AND isAnswered = 1
        AND (status = 'NEEDS_REVIEW' OR (status = 'FAILED' AND COALESCE(recordingUri, '') = ''
            AND failureReason = 'upload_rejected'))""")
    fun observeReviewCount(owner: Int): kotlinx.coroutines.flow.Flow<Int>

    @Query("SELECT MIN(startedAtMillis) FROM call_records WHERE ownerUserId = :ownerUserId AND status IN ('PENDING', 'UPLOADING', 'RETRYABLE', 'FAILED', 'NEEDS_REVIEW') AND startedAtMillis > 0")
    fun oldestUnresolvedCall(ownerUserId: Int): Long?

    @Query("SELECT * FROM call_records WHERE id = :id")
    fun getById(id: String): CallRecordEntity?

    @Query("""SELECT * FROM call_records WHERE ownerUserId = :owner AND isAnswered = 1
        AND status = 'NEEDS_REVIEW' AND failureReason IN (:reasons)
        AND (updatedAtMillis <= :oldCutoff OR (startedAtMillis >= :recent AND updatedAtMillis <= :recentCutoff))
        ORDER BY updatedAtMillis, id LIMIT 24""")
    fun getMissingRecordings(owner: Int, recent: Long, recentCutoff: Long, oldCutoff: Long, reasons: List<String>): List<CallRecordEntity>

    @Query("""UPDATE call_records SET failureReason = :reason, recordingUri = NULL, updatedAtMillis = :now
        WHERE id = :id AND ownerUserId = :owner AND uploadGeneration = :generation AND status = 'NEEDS_REVIEW' AND failureReason = :previousReason""")
    fun updateReviewReason(id: String, owner: Int, generation: Long, previousReason: String?, reason: String, now: Long): Int

    @Query("""SELECT EXISTS(SELECT 1 FROM call_records WHERE recordingUri = :uri
        AND id != :id AND (callId IS NULL OR callId != :callId OR ownerUserId != :owner))""")
    fun claimedByOtherCall(uri: String, id: String, callId: String, owner: Int): Boolean

    @Query("""UPDATE call_records SET updatedAtMillis = :now WHERE id = :id AND ownerUserId = :owner
        AND status = 'NEEDS_REVIEW' AND updatedAtMillis = :previous""")
    fun claimRecoveryScan(id: String, owner: Int, previous: Long, now: Long): Int

    @Query("""SELECT * FROM call_records WHERE id != :id AND isAnswered = 1
        AND recordingUri IS NULL AND status IN ('NEEDS_REVIEW','FAILED','PENDING','UPLOADING','RETRYABLE')
        AND startedAtMillis <= :latest AND startedAtMillis + durationSeconds * 1000 >= :earliest""")
    fun unresolvedNearRecording(id: String, earliest: Long, latest: Long): List<CallRecordEntity>

    @Query("""UPDATE call_records SET status = :status, failureReason = :reason, updatedAtMillis = :now,
        recordingUri = CASE WHEN :status = 'NEEDS_REVIEW' THEN NULL ELSE recordingUri END
        WHERE id = :id AND uploadGeneration = :generation AND status IN ('PENDING','UPLOADING','RETRYABLE')
        AND (:requireUploading = 0 OR status = 'UPLOADING')""")
    fun transitionUpload(id: String, generation: Long, status: String, reason: String?, now: Long,
                         requireUploading: Boolean): Int

    @Query("""UPDATE call_records SET lastRecoveryDecision = :decision
        WHERE id = :id AND uploadGeneration = :generation AND lastRecoveryDecision IS NOT :decision""")
    fun recordRecoveryDecision(id: String, generation: Long, decision: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(record: CallRecordEntity)

    @Query("DELETE FROM call_records WHERE id = :id")
    fun delete(id: String)

    @Query("SELECT * FROM call_records WHERE ownerUserId = :ownerUserId")
    fun getByOwner(ownerUserId: Int): List<CallRecordEntity>

    @Query("SELECT * FROM call_records WHERE ownerUserId = :ownerUserId AND status IN ('PENDING', 'RETRYABLE')")
    fun getPendingByOwner(ownerUserId: Int): List<CallRecordEntity>

    @Query("""SELECT id FROM call_records WHERE ownerUserId = :owner
        AND status IN ('PENDING', 'RETRYABLE', 'UPLOADING')""")
    fun getUploadRecoveryIds(owner: Int): List<String>

    @Query("""UPDATE call_records SET status = 'PENDING', updatedAtMillis = :now
        WHERE id = :id AND ownerUserId = :owner AND status = 'UPLOADING'
        AND uploadGeneration = :generation AND updatedAtMillis = :previous""")
    fun resetInterruptedUpload(id: String, owner: Int, generation: Long, previous: Long, now: Long): Int

    @Query("SELECT * FROM call_records WHERE callId = :callId")
    fun getByCallId(callId: String): CallRecordEntity?

    @Query("""SELECT id, startedAtMillis, durationSeconds, recordingUri FROM call_records
        WHERE startedAtMillis < :cutoff AND status NOT IN ('PENDING','UPLOADING','RETRYABLE','NEEDS_REVIEW')
          AND NOT (status = 'FAILED' AND isAnswered = 1
                   AND (COALESCE(recordingDecisionSource, '') = 'user_selected'
                        OR (COALESCE(recordingUri, '') = '' AND COALESCE(failureReason, '') = 'upload_rejected')))""")
    fun cleanupCandidates(cutoff: Long): List<CleanupCall>

    @Query("""SELECT id, startedAtMillis, durationSeconds, recordingUri FROM call_records
        WHERE isAnswered = 1 AND (status IN ('PENDING','UPLOADING','RETRYABLE','NEEDS_REVIEW')
            OR (status = 'FAILED' AND (failureReason = 'upload_rejected'
                OR recordingDecisionSource = 'user_selected')))
        ORDER BY startedAtMillis""")
    fun cleanupWaiting(): List<CleanupCall>

    @Query("DELETE FROM call_records WHERE id IN (:ids)")
    fun deleteBatch(ids: List<String>)
}

data class CleanupCall(val id: String, val startedAtMillis: Long, val durationSeconds: Int, val recordingUri: String?) {
    val endMillis: Long get() = startedAtMillis + durationSeconds * 1000L
}
