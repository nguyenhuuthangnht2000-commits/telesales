package com.nhakhoaquangninh.telesales

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.nhakhoaquangninh.telesales.call.RecordingUriValidation
import com.nhakhoaquangninh.telesales.call.RecordingUriValidator
import com.nhakhoaquangninh.telesales.core.FileLogger
import com.nhakhoaquangninh.telesales.data.local.SyncStatus
import com.nhakhoaquangninh.telesales.data.local.SyncStatusManager
import com.nhakhoaquangninh.telesales.domain.common.Resource
import com.nhakhoaquangninh.telesales.domain.model.CallRecordMetadata
import com.nhakhoaquangninh.telesales.domain.model.CallMetadataMapper
import com.nhakhoaquangninh.telesales.domain.model.CallType
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult
import com.nhakhoaquangninh.telesales.domain.model.RecordingReviewReason
import kotlinx.coroutines.CancellationException

class UploadAudioWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        ServiceLocator.init(applicationContext)
        val isAnswered = inputData.getBoolean(KEY_IS_ANSWERED, true)
        val recordingUri = inputData.getString(KEY_RECORDING_URI)
        val recordingId = inputData.getString(KEY_RECORDING_ID)
            ?: recordingUri
            ?: "call_${System.currentTimeMillis()}"
        val syncStatusManager = SyncStatusManager.getInstance(applicationContext)
        var statusCommitted = false
        var terminalStatus = SyncStatus.FAILED
        var failureReason: String? = null
        val callId = inputData.getString(KEY_CALL_ID) ?: ""
        val ownerUserId = inputData.getInt(KEY_OWNER_USER_ID, -1)
        val generation = inputData.getLong(KEY_GENERATION, 0L)
        if (ownerUserId <= 0 || com.nhakhoaquangninh.telesales.data.local.TokenManager
                .getInstance(applicationContext).getUserId() != ownerUserId) {
            val updated = syncStatusManager.transitionUpload(recordingId, generation, SyncStatus.PENDING)
            logWorkResult(callId, generation, updated, SyncStatus.PENDING, "owner_unavailable")
            return Result.failure()
        }
        if (!syncStatusManager.transitionUpload(recordingId, generation, SyncStatus.UPLOADING)) {
            logWorkResult(callId, generation, false, null, "start_guard")
            return Result.success()
        }

        val callType = CallType.fromWire(inputData.getString(KEY_CALL_TYPE))
        val duration = inputData.getInt(KEY_DURATION, 0)
        val careType = inputData.getInt(KEY_CARE_TYPE, -1).takeIf { it >= 0 }
        val rawPhoneFrom = inputData.getString(KEY_PHONE_FROM)
        val rawPhoneTo = inputData.getString(KEY_PHONE_TO)
        
        val startedAtMillis = inputData.getLong(KEY_STARTED_AT_MILLIS, -1L).takeIf { it > 0 }
            ?: parseCallAtMillis(inputData.getString(KEY_CALL_AT)) ?: System.currentTimeMillis()

        val queuedMetadata = CallRecordMetadata(
            callId = callId,
            ownerUserId = ownerUserId,
            startedAtMillis = startedAtMillis,
            recordingUri = recordingUri,
            phoneNumberFrom = com.nhakhoaquangninh.telesales.call.PhoneNumberNormalizer.normalize(rawPhoneFrom) ?: rawPhoneFrom,
            phoneNumberTo = com.nhakhoaquangninh.telesales.call.PhoneNumberNormalizer.normalize(rawPhoneTo) ?: rawPhoneTo,
            callType = callType ?: CallType.OUTGOING,
            durationSeconds = duration,
            callAtFormatted = inputData.getString(KEY_CALL_AT),
            isAnswered = isAnswered,
            latitude = inputData.getDouble(KEY_LATITUDE, Double.NaN).takeIf { it.isFinite() },
            longitude = inputData.getDouble(KEY_LONGITUDE, Double.NaN).takeIf { it.isFinite() },
            careType = careType
        )
        val otherPhoneForLookup = if (queuedMetadata.callType == CallType.INCOMING) {
            queuedMetadata.phoneNumberFrom
        } else {
            queuedMetadata.phoneNumberTo
        }
        var metadata = queuedMetadata
        return try {
            val matchedCallLog = ServiceLocator.callLogDataSource.findCallAccount(
                startedAtMillis = startedAtMillis,
                otherPhoneNumber = otherPhoneForLookup,
                callType = queuedMetadata.callType
            )
            metadata = CallMetadataMapper.applyOwnPhoneNumber(
                queuedMetadata,
                OwnPhoneNumberResolver.resolve(
                    context = applicationContext,
                    phoneAccountId = matchedCallLog?.phoneAccountId,
                    viaNumber = matchedCallLog?.viaNumber
                )
            )
            val appVersion = runCatching {
                val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    applicationContext.packageManager.getPackageInfo(applicationContext.packageName,
                        android.content.pm.PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0)
                }
                "${info.versionName}/${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)}"
            }.getOrDefault("unknown")
            FileLogger.logLocal(applicationContext, "WORK_CONTEXT",
                "call_id=$callId work_id=$id attempt=${runAttemptCount + 1} owner_user_id=$ownerUserId " +
                    "device=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT} " +
                    "app_version=$appVersion backend=${com.nhakhoaquangninh.telesales.data.remote.RetrofitClient.BASE_URL} " +
                    "call_age_ms=${(System.currentTimeMillis() - startedAtMillis).coerceAtLeast(0)} " +
                    "search_id=${startedAtMillis}_${metadata.callType.wireValue} " +
                    "queued_from=${FileLogger.maskPhone(queuedMetadata.phoneNumberFrom)} queued_to=${FileLogger.maskPhone(queuedMetadata.phoneNumberTo)} " +
                    "effective_from=${FileLogger.maskPhone(metadata.phoneNumberFrom)} effective_to=${FileLogger.maskPhone(metadata.phoneNumberTo)}")
            OwnPhoneNumberResolver.logDiagnostics(
                context = applicationContext,
                callId = callId,
                workId = id.toString(),
                phoneAccountId = matchedCallLog?.phoneAccountId,
                viaNumber = matchedCallLog?.viaNumber
            )
            FileLogger.setCustomKey("call_phone_from", FileLogger.maskPhone(metadata.phoneNumberFrom))
            FileLogger.setCustomKey("call_phone_to", FileLogger.maskPhone(metadata.phoneNumberTo))
            FileLogger.setCustomKey("call_type", metadata.callType.wireValue)
            FileLogger.setCustomKey("call_duration", metadata.durationSeconds)
            FileLogger.setCustomKey("call_is_answered", metadata.isAnswered)
            FileLogger.setCustomKey("call_care_type", metadata.careType ?: -1)

            if (!CallMetadataMapper.hasOwnPhoneNumber(metadata)) {
                terminalStatus = SyncStatus.PENDING
                FileLogger.logNonFatalError(
                    context = applicationContext,
                    tag = "EMPLOYEE_PHONE_MISSING",
                    message = "Chưa xác định được số điện thoại nhân viên. Giữ bản ghi chờ đồng bộ lại sau.",
                    customKeys = mapOf(
                        "call_type" to metadata.callType.wireValue,
                        "call_id" to metadata.callId
                    )
                )
                return Result.retry()
            }

            var recoveredCandidate: com.nhakhoaquangninh.telesales.domain.model.RecordingCandidate? = null
            var effectiveRecordingUri = recordingUri
            val source = syncStatusManager.decisionSource(recordingId)
            val resolvedAmbiguity = inputData.getBoolean(KEY_RESOLVED_AMBIGUITY, false) ||
                source in setOf("auto_resolved", "legacy_review")
            if (isAnswered) {
                val validation = RecordingUriValidator.validate(applicationContext, effectiveRecordingUri)
                if (validation is RecordingUriValidation.Invalid && validation.reason == "recording_too_large") {
                    terminalStatus = SyncStatus.NEEDS_REVIEW
                    failureReason = UploadWorkPolicy.recordingReviewReason(source, validation.reason)
                    return Result.failure()
                }
                if (validation is RecordingUriValidation.Valid &&
                    com.nhakhoaquangninh.telesales.domain.model.RecordingMatchPolicy.clearlyDifferentPhone(
                        validation.displayName, otherPhoneForLookup)) {
                    terminalStatus = SyncStatus.NEEDS_REVIEW
                    failureReason = UploadWorkPolicy.recordingReviewReason(source, "AMBIGUOUS_MATCH")
                    return Result.failure()
                }
                if (resolvedAmbiguity) {
                    val call = com.nhakhoaquangninh.telesales.call.CallLogEntry(otherPhoneForLookup,
                        metadata.callType, startedAtMillis, duration)
                    val review = ServiceLocator.recordingLocator.reviewDecision(call)
                    recoveredCandidate = review.recording
                    FileLogger.logLocal(applicationContext, "UPLOAD_RECHECK",
                        "call_id=$callId work_id=$id generation=$generation eligible=${review.eligibleCount} " +
                            "reason=${review.reason} same_file=${recoveredCandidate != null && recoveredCandidate.uri == recordingUri}")
                    if (recoveredCandidate == null || recoveredCandidate.uri != recordingUri) {
                        terminalStatus = SyncStatus.NEEDS_REVIEW
                        failureReason = if (review.reason == "recording_too_large") review.reason else "AMBIGUOUS_MATCH"
                        return Result.failure()
                    }
                }
                if (!resolvedAmbiguity && source != SyncStatusManager.USER_SELECTED && validation is RecordingUriValidation.Valid) {
                    val call = com.nhakhoaquangninh.telesales.call.CallLogEntry(otherPhoneForLookup,
                        metadata.callType, startedAtMillis, duration)
                    val match = ServiceLocator.recordingLocator.findMatch(call)
                    recoveredCandidate = (match as? RecordingMatchResult.Matched)?.recording
                    if (recoveredCandidate == null || recoveredCandidate.uri != recordingUri) {
                        terminalStatus = SyncStatus.NEEDS_REVIEW
                        failureReason = when (match) {
                            RecordingMatchResult.NotFound -> "recording_missing"
                            is RecordingMatchResult.Matched -> "AMBIGUOUS_MATCH"
                            is RecordingMatchResult.NeedsReview -> if (match.reason == RecordingReviewReason.RECORDING_TOO_LARGE)
                                "recording_too_large" else match.reason.name
                        }
                        FileLogger.logLocal(applicationContext, "UPLOAD_RECHECK", "call_id=$callId reason=$failureReason")
                        return Result.failure()
                    }
                }
                if (validation is RecordingUriValidation.Invalid) {
                    if (recordingUri != null && (resolvedAmbiguity || source == SyncStatusManager.USER_SELECTED)) {
                        if (validation.reason in SyncStatusManager.missingRecordingReasons &&
                            runAttemptCount < MAX_RECORDING_RECOVERY_RETRIES) {
                            terminalStatus = SyncStatus.PENDING
                            FileLogger.logLocal(applicationContext, "RECORDING_WAIT",
                                "call_id=$callId reason=${validation.reason} action=retry_selected_uri")
                            return Result.retry()
                        }
                        terminalStatus = SyncStatus.NEEDS_REVIEW
                        failureReason = UploadWorkPolicy.recordingReviewReason(source, "AMBIGUOUS_MATCH")
                        return Result.failure()
                    }
                    val startedAtMillis = inputData.getLong(KEY_STARTED_AT_MILLIS, -1L).takeIf { it > 0 }
                        ?: parseCallAtMillis(metadata.callAtFormatted)
                    val otherPhone = if (metadata.callType == CallType.INCOMING) metadata.phoneNumberFrom else metadata.phoneNumberTo

                    var reviewReason = validation.reason.takeIf { it in SyncStatusManager.missingRecordingReasons } ?: "recording_missing"
                    var reMatchedUri: String? = null
                    if (startedAtMillis != null && duration > 0) {
                        val callLogEntry = com.nhakhoaquangninh.telesales.call.CallLogEntry(
                            phoneNumber = otherPhone,
                            callType = metadata.callType,
                            startedAtMillis = startedAtMillis,
                            durationSeconds = duration
                        )
                        val reMatchResult = ServiceLocator.recordingLocator.findMatch(callLogEntry)
                        if (reMatchResult is com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult.NeedsReview) {
                            reviewReason = reMatchResult.reason.name
                            if (reviewReason == "RECORDING_TOO_LARGE") {
                                terminalStatus = SyncStatus.NEEDS_REVIEW
                                failureReason = "recording_too_large"
                                return Result.failure()
                            }
                            if (reviewReason == "AMBIGUOUS_MATCH") {
                                terminalStatus = SyncStatus.NEEDS_REVIEW
                                failureReason = reviewReason
                                ServiceLocator.complianceNotifier.notifyHistoryChanged()
                                return Result.failure()
                            }
                        }
                        if (reMatchResult is com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult.Matched) {
                            val newCandidate = reMatchResult.recording
                            val reValidation = RecordingUriValidator.validate(applicationContext, newCandidate.uri)
                            if (reValidation is RecordingUriValidation.Invalid) {
                                reviewReason = reValidation.reason
                                if (reviewReason == "recording_too_large") {
                                    terminalStatus = SyncStatus.NEEDS_REVIEW
                                    failureReason = reviewReason
                                    return Result.failure()
                                }
                            }
                            if (reValidation is RecordingUriValidation.Valid) {
                                recoveredCandidate = newCandidate
                                effectiveRecordingUri = newCandidate.uri
                                reMatchedUri = newCandidate.uri
                                FileLogger.log(
                                    applicationContext,
                                    "RECORDING_RELOCATED",
                                    "call_id=$callId generation=$generation file=${
                                        FileLogger.maskUri(
                                            newCandidate.uri
                                        )
                                    }"
                                )
                            }
                        }
                    }

                    if (reMatchedUri == null) {
                        // Keep existing successful uploads untouched. Only wait for a missing
                        // recording when the queued call metadata is valid.
                        if (callType != null && duration > 0 && runAttemptCount < MAX_RECORDING_RECOVERY_RETRIES) {
                            terminalStatus = SyncStatus.PENDING
                            FileLogger.logLocal(applicationContext, "RECORDING_WAIT",
                                "call_id=$callId reason=${validation.reason} attempt=${runAttemptCount + 1} " +
                                    "max_retries=$MAX_RECORDING_RECOVERY_RETRIES outcome=pending")
                            return Result.retry()
                        }
                        if (callType != null && duration > 0) {
                            terminalStatus = SyncStatus.NEEDS_REVIEW
                            failureReason = reviewReason
                            ServiceLocator.complianceNotifier.notifyMissingRecording()
                            return Result.failure()
                        }
                    }
                }
                if (callType == null || duration <= 0) {
                    failureReason = "invalid_call_metadata"
                    FileLogger.logNonFatalError(
                        context = applicationContext,
                        tag = "METADATA_ERROR",
                        message = "Metadata không hợp lệ (callType=$callType, duration=$duration) - URI: ${FileLogger.maskUri(recordingUri)}",
                        customKeys = mapOf("callType" to (callType?.wireValue ?: "null"), "duration" to duration)
                    )
                    ServiceLocator.complianceNotifier.notifyUploadFailed(metadata, failureReason)
                    return Result.failure()
                }
            } else {
                if (callType == null) {
                    failureReason = "invalid_call_metadata"
                    FileLogger.logNonFatalError(
                        context = applicationContext,
                        tag = "METADATA_ERROR",
                        message = "Metadata cuộc gọi không hợp lệ (callType=null) - ID: $recordingId",
                        customKeys = mapOf("recordingId" to recordingId)
                    )
                    ServiceLocator.complianceNotifier.notifyUploadFailed(metadata, failureReason)
                    return Result.failure()
                }
            }

            val finalMetadata = metadata.copy(recordingUri = effectiveRecordingUri)
            if (effectiveRecordingUri != null) {
                val reservation = syncStatusManager.reserveRecording(recordingId, finalMetadata, SyncStatus.UPLOADING,
                    recoveredCandidate, workerGeneration = generation, resolvedAmbiguity = resolvedAmbiguity)
                    ?: return Result.success()
                if (reservation.conflictReason != null) {
                    statusCommitted = true
                    failureReason = "AMBIGUOUS_MATCH"
                    terminalStatus = SyncStatus.NEEDS_REVIEW
                    ServiceLocator.complianceNotifier.notifyHistoryChanged()
                    return Result.failure()
                }
            }
            Log.d("API_LOG", "Bắt đầu Upload File (isAnswered=$isAnswered, careType=${finalMetadata.careType}, uri=${FileLogger.maskUri(finalMetadata.recordingUri)}) - Từ: ${FileLogger.maskPhone(finalMetadata.phoneNumberFrom)} | Tới: ${FileLogger.maskPhone(finalMetadata.phoneNumberTo)} | Loại: ${finalMetadata.callType} | Thời lượng: ${finalMetadata.durationSeconds}s | Lúc: ${finalMetadata.callAtFormatted}")
            
            if (!syncStatusManager.isUploading(recordingId, generation)) return Result.success()
            val uploadResource = ServiceLocator.uploadCallRecordUseCase(finalMetadata)
            if (!syncStatusManager.isUploading(recordingId, generation)) return Result.success()
            if (uploadResource is Resource.Error && uploadResource.rawDetails == "owner_session_unavailable" &&
                uploadResource.source == com.nhakhoaquangninh.telesales.domain.common.ErrorSource.APP_CLIENT) {
                terminalStatus = SyncStatus.PENDING
                return Result.failure()
            }
            if (uploadResource is Resource.Error && uploadResource.rawDetails == "recording_missing" &&
                uploadResource.source == com.nhakhoaquangninh.telesales.domain.common.ErrorSource.APP_CLIENT) {
                if (runAttemptCount < MAX_RECORDING_RECOVERY_RETRIES) {
                    terminalStatus = SyncStatus.PENDING
                    return Result.retry()
                }
                terminalStatus = SyncStatus.NEEDS_REVIEW
                failureReason = UploadWorkPolicy.recordingReviewReason(source, "recording_missing")
                return Result.failure()
            }
            val decision = UploadWorkPolicy.decide(uploadResource)
            terminalStatus = decision.terminalStatus
            if (terminalStatus == SyncStatus.SYNCED) {
                statusCommitted = syncStatusManager.transitionUpload(
                    recordingId, generation, SyncStatus.SYNCED, requireUploading = true)
                if (!statusCommitted) return Result.success()
            }
            FileLogger.logLocal(applicationContext, "WORK_DECISION",
                "call_id=$callId work_id=$id attempt=${runAttemptCount + 1} next_action=${decision.result} " +
                    "http=${(uploadResource as? Resource.Error)?.code} error_source=${(uploadResource as? Resource.Error)?.source} " +
                    "backoff=exponential base_backoff_s=15")
            when (decision.result) {
                UploadWorkResult.SUCCESS -> {
                    try {
                        ServiceLocator.complianceNotifier.notifyUploadSuccess(metadata)
                        if (callId.isNotBlank()) {
                            val db = com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase
                                .getDatabase(applicationContext)
                            val failedCallDao = db.failedCallDao()
                            failedCallDao.getByCallId(callId)?.let { failedCallDao.delete(it.id) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: RuntimeException) {
                        FileLogger.logLocal(applicationContext, "UPLOAD_POST_SUCCESS",
                            "call_id=$callId error=${error.javaClass.simpleName}")
                    }
                    Result.success()
                }
                UploadWorkResult.RETRY -> {
                    if (uploadResource is Resource.Error) {
                        FileLogger.log(applicationContext, "WORKER_RETRY", "Upload cần retry (HTTP ${uploadResource.code})")
                    }
                    Result.retry()
                }
                UploadWorkResult.UNAUTHORIZED -> {
                    if (uploadResource is Resource.Error) {
                        FileLogger.logNonFatalError(
                            context = applicationContext,
                            tag = "WORKER_UNAUTHORIZED",
                            message = "Upload bị từ chối xác thực (HTTP 401)",
                            customKeys = mapOf(
                                "http_code" to 401,
                                "care_type" to (metadata.careType ?: -1)
                            )
                        )
                    }
                    UnauthorizedEventBus.notifyUnauthorized()
                    failureReason = "unauthorized"
                    ServiceLocator.complianceNotifier.notifyUploadFailed(metadata, failureReason)
                    Result.failure()
                }

                UploadWorkResult.FAILURE -> {
                    if (uploadResource is Resource.Error) {
                        FileLogger.logNonFatalError(
                            context = applicationContext,
                            tag = "WORKER_REJECTED",
                            message = "Upload bị Server từ chối (HTTP ${uploadResource.code})",
                            customKeys = mapOf(
                                "http_code" to (uploadResource.code ?: -1),
                                "care_type" to (metadata.careType ?: -1)
                            )
                        )
                    }
                    failureReason = "upload_rejected"
                    ServiceLocator.complianceNotifier.notifyUploadFailed(metadata, failureReason)
                    Result.failure()
                }
            }
        } catch (cancelled: CancellationException) {
            if (terminalStatus != SyncStatus.SYNCED) terminalStatus = SyncStatus.PENDING
            FileLogger.log(applicationContext, "WORKER_CANCELLED", "call_id=$callId work_id=$id attempt=${runAttemptCount + 1} next_action=pending cancellation_cause=unknown")
            throw cancelled
        } catch (se: SecurityException) {
            failureReason = "recording_permission_denied"
            FileLogger.logNonFatalError(applicationContext, "PERMISSION_DENIED", "call_id=$callId work_id=$id reason=recording_permission_denied")
            ServiceLocator.complianceNotifier.notifyUploadFailed(metadata, failureReason)
            Result.failure()
        } catch (e: RuntimeException) {
            if (terminalStatus == SyncStatus.SYNCED) {
                FileLogger.logLocal(applicationContext, "UPLOAD_POST_SUCCESS",
                    "call_id=$callId error=${e.javaClass.simpleName}")
                return Result.success()
            }
            terminalStatus = SyncStatus.PENDING
            FileLogger.logLocal(applicationContext, "RUNTIME_EXCEPTION",
                "call_id=$callId work_id=$id exception=${e.javaClass.simpleName} next_action=retry")
            Result.retry()
        } finally {
            val updated = statusCommitted || syncStatusManager.transitionUpload(
                recordingId, generation, terminalStatus, failureReason, requireUploading = true)
            logWorkResult(callId, generation, updated, terminalStatus, failureReason)
            try {
                FileLogger.logLocal(applicationContext, "QUEUE_SNAPSHOT",
                    "call_id=$callId owner_user_id=$ownerUserId ${syncStatusManager.diagnosticSummary(ownerUserId)}")
            } catch (_: RuntimeException) {
                FileLogger.logLocal(applicationContext, "QUEUE_SNAPSHOT", "call_id=$callId outcome=query_failed")
            }
            val intent = android.content.Intent("com.nhakhoaquangninh.telesales.REFRESH_RECORDINGS")
            intent.setPackage(applicationContext.packageName)
            applicationContext.sendBroadcast(intent)
        }
    }

    private fun logWorkResult(callId: String, generation: Long, updated: Boolean, status: SyncStatus?, reason: String?) {
        val outcome = if (updated) "applied status=$status" else "skipped_stale_generation_or_state"
        FileLogger.logLocal(applicationContext, "WORK_RESULT",
            "call_id=$callId work_id=$id attempt=${runAttemptCount + 1} generation=$generation " +
                "outcome=$outcome room_updated=$updated reason=${reason ?: "none"}")
    }

    private fun parseCallAtMillis(callAt: String?): Long? {
        if (callAt.isNullOrBlank()) return null
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
            }.parse(callAt)?.time
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val KEY_LATITUDE = "latitude"
        const val KEY_LONGITUDE = "longitude"
        const val KEY_RECORDING_URI = "recording_uri"
        const val KEY_RECORDING_ID = "recording_id"
        const val KEY_PHONE_FROM = "phone_from"
        const val KEY_PHONE_TO = "phone_to"
        const val KEY_CALL_TYPE = "call_type"
        const val KEY_DURATION = "duration"
        const val KEY_CALL_AT = "call_at"
        const val KEY_STARTED_AT_MILLIS = "started_at_millis"
        const val KEY_IS_ANSWERED = "is_answered"
        const val KEY_CARE_TYPE = "care_type"
        const val KEY_CALL_ID = "call_id"
        const val KEY_RESOLVED_AMBIGUITY = "resolved_ambiguity"
        const val KEY_GENERATION = "upload_generation"
        const val KEY_OWNER_USER_ID = "owner_user_id"

        private const val TAG = "UploadAudioWorker"
        private const val MAX_RECORDING_RECOVERY_RETRIES = 4
    }
}
