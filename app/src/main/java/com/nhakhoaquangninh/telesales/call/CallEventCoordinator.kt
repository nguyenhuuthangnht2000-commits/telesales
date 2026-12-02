package com.nhakhoaquangninh.telesales.call

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import com.nhakhoaquangninh.telesales.OwnPhoneNumberResolver
import com.nhakhoaquangninh.telesales.ProcessCallWorker
import com.nhakhoaquangninh.telesales.data.local.FailedCallEvent
import com.nhakhoaquangninh.telesales.data.local.FailedCallEventManager
import com.nhakhoaquangninh.telesales.data.local.TokenManager
import com.nhakhoaquangninh.telesales.domain.model.CallMetadataMapper
import com.nhakhoaquangninh.telesales.domain.model.CallType
import com.nhakhoaquangninh.telesales.domain.model.FailureReason
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

class CallEventCoordinator(
    context: Context,
    private val callLogDataSource: CallLogDataSource,
    private val recordingLocator: RecordingLocator,
    private val uploadScheduler: UploadScheduler,
    private val notifier: ComplianceNotifier
) {
    private val appContext = context.applicationContext
    private val workManager = WorkManager.getInstance(appContext)
    private val failedCallEvents = FailedCallEventManager.getInstance(appContext)

    fun enqueue(transition: CallTransition): Operation? {
        val snapshot = when (transition) {
            is CallTransition.ConnectedEnded -> transition.snapshot
            is CallTransition.MissedIncomingEnded -> transition.snapshot
            CallTransition.None -> return null
        }
        val missedIncoming = transition is CallTransition.MissedIncomingEnded
        val inputBuilder = Data.Builder()
            .putLong(ProcessCallWorker.KEY_SESSION_ID, snapshot.sessionId)
            .putBoolean(ProcessCallWorker.KEY_INCOMING, snapshot.incoming)
            .putString(ProcessCallWorker.KEY_OTHER_PHONE, snapshot.otherPhoneNumber)
            .putLong(ProcessCallWorker.KEY_STARTED_AT, snapshot.startedAtMillis)
            .putLong(ProcessCallWorker.KEY_ENDED_AT, snapshot.endedAtMillis)
            .putBoolean(ProcessCallWorker.KEY_MISSED_INCOMING, missedIncoming)
            .putInt(ProcessCallWorker.KEY_OWNER_USER_ID, snapshot.ownerUserId)
            .putString(ProcessCallWorker.KEY_OWN_PHONE_NUMBER, snapshot.ownPhoneNumber)
            .putBoolean(ProcessCallWorker.KEY_ANSWERED, snapshot.answered)
            
        snapshot.careType?.let { inputBuilder.putInt(ProcessCallWorker.KEY_CARE_TYPE, it) }
        snapshot.latitude?.let { inputBuilder.putDouble(ProcessCallWorker.KEY_LATITUDE, it) }
        snapshot.longitude?.let { inputBuilder.putDouble(ProcessCallWorker.KEY_LONGITUDE, it) }
        val input = inputBuilder.build()
        val request = OneTimeWorkRequestBuilder<ProcessCallWorker>()
            .setInputData(input)
            .setInitialDelay(
                if (missedIncoming) CALL_LOG_RETRY_DELAY_MILLIS else RECORDING_SETTLE_DELAY_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()
        return workManager.enqueueUniqueWork(
            "Telesales_ProcessCall_${snapshot.sessionId}",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    suspend fun process(snapshot: CallSessionSnapshot, missedIncoming: Boolean) {
        val callLog = awaitCallLog(snapshot, missedIncoming)
        val otherPhoneNumberRaw = snapshot.otherPhoneNumber ?: callLog?.phoneNumber
        val otherPhoneNumberNormalized = PhoneNumberNormalizer.normalize(otherPhoneNumberRaw)

        if (missedIncoming) {
            com.nhakhoaquangninh.telesales.core.FileLogger.log(
                appContext,
                "CALL_COORDINATOR",
                "Kết thúc xử lý cuộc gọi nhỡ đến (SĐT: ${com.nhakhoaquangninh.telesales.core.FileLogger.maskPhone(otherPhoneNumberNormalized)}, Chiều: ĐẾN, Thời lượng CallLog: 0s, Match: null) -> Quyết định: SaveNotConnected(MISSED)"
            )
            saveFailedCall(
                snapshot = snapshot,
                callLog = callLog,
                callType = CallType.INCOMING,
                failureReason = FailureReason.MISSED
            )
            return
        }

        val match = if (callLog != null && callLog.durationSeconds > 0) {
            awaitRecordingMatch(callLog)
        } else {
            null
        }
        val decision = CallEventDecisionPolicy.decideConnected(
            snapshot = snapshot,
            callLog = callLog,
            attempt = MAX_CALL_LOG_ATTEMPTS,
            maxAttempts = MAX_CALL_LOG_ATTEMPTS,
            match = match
        )

        com.nhakhoaquangninh.telesales.core.FileLogger.log(
            appContext,
            "CALL_COORDINATOR",
            "Kết thúc xử lý cuộc gọi (SĐT: ${com.nhakhoaquangninh.telesales.core.FileLogger.maskPhone(otherPhoneNumberNormalized)}, Chiều: ${if (snapshot.incoming) "ĐẾN" else "ĐI"}, Thời lượng CallLog: ${callLog?.durationSeconds ?: 0}s, Match: ${match?.javaClass?.simpleName}) -> Quyết định: ${decision.javaClass.simpleName}"
        )

        when (decision) {
            is CallEventDecision.SaveNotConnected -> saveFailedCall(
                snapshot = snapshot,
                callLog = decision.call,
                callType = CallType.OUTGOING,
                failureReason = FailureReason.NOT_CONNECTED
            )

            is CallEventDecision.ScheduleUpload -> {
                val currentCareType = TokenManager.getInstance(appContext).getSelectedCareTypeValue()
                val metadata = CallMetadataMapper.create(
                    ownerUserId = snapshot.ownerUserId,
                    startedAtMillis = decision.call.startedAtMillis,
                    recordingUri = decision.recording.uri,
                    callType = decision.call.callType,
                    otherPhoneNumber = otherPhoneNumberNormalized,
                    ownPhoneNumber = OwnPhoneNumberResolver.resolve(
                        context = appContext,
                        phoneAccountId = decision.call.phoneAccountId,
                        viaNumber = decision.call.viaNumber
                    ),
                    durationSeconds = decision.call.durationSeconds,
                    callAtFormatted = formatCallTime(decision.call.startedAtMillis),
                    isAnswered = true,
                    careType = currentCareType
                ).copy(latitude = snapshot.latitude, longitude = snapshot.longitude)
                com.nhakhoaquangninh.telesales.core.FileLogger.logLocal(appContext, "API_LOG", "location_link session_id=${snapshot.sessionId} call_id=${metadata.callId}")
                if (uploadScheduler.enqueue(metadata, decision.recording)) notifier.notifyRecordingQueued()
            }

            is CallEventDecision.NeedsReview -> {
                val reason = if (callLog != null && callLog.durationSeconds > 0) {
                    FailureReason.NO_RECORDING
                } else {
                    FailureReason.NOT_CONNECTED
                }
                saveFailedCall(
                    snapshot = snapshot,
                    callLog = callLog,
                    callType = callLog?.callType ?: if (snapshot.incoming) CallType.INCOMING else CallType.OUTGOING,
                    failureReason = reason,
                    reviewReason = decision.reason.name
                )
                notifier.notifyHistoryChanged()
            }
            CallEventDecision.RecordingNotFound,
            CallEventDecision.RetryCallLog -> {
                val reason = if (callLog != null && callLog.durationSeconds > 0) {
                    FailureReason.NO_RECORDING
                } else {
                    FailureReason.NOT_CONNECTED
                }
                saveFailedCall(
                    snapshot = snapshot,
                    callLog = callLog,
                    callType = callLog?.callType ?: if (snapshot.incoming) CallType.INCOMING else CallType.OUTGOING,
                    failureReason = reason
                )
                notifier.notifyMissingRecording()
            }
        }
    }

    private suspend fun awaitCallLog(
        snapshot: CallSessionSnapshot,
        missedIncoming: Boolean
    ): CallLogEntry? {
        var latest: CallLogEntry? = null
        for (attempt in 1..MAX_CALL_LOG_ATTEMPTS) {
            latest = callLogDataSource.findClosest(snapshot, missedIncoming)
            val waitingForOutgoingDuration =
                !missedIncoming && latest?.callType == CallType.OUTGOING && latest.durationSeconds == 0
            if (latest != null && !waitingForOutgoingDuration) return latest
            if (attempt < MAX_CALL_LOG_ATTEMPTS) delay(CALL_LOG_RETRY_DELAY_MILLIS.milliseconds)
        }
        return latest
    }

    private suspend fun awaitRecordingMatch(callLog: CallLogEntry): RecordingMatchResult {
        var lastResult: RecordingMatchResult = RecordingMatchResult.NotFound
        val retryDelays = listOf(0L, 3_000L, 7_000L, 15_000L, 25_000L)
        for ((index, delayMillis) in retryDelays.withIndex()) {
            if (delayMillis > 0L) {
                delay(delayMillis.milliseconds)
            }
            val match = recordingLocator.findMatch(callLog)
            if (match is RecordingMatchResult.NeedsReview && match.reason.name == "AMBIGUOUS_MATCH") return match
            lastResult = match
            if (match is RecordingMatchResult.Matched) {
                com.nhakhoaquangninh.telesales.core.FileLogger.log(
                    appContext,
                    "RECORDING_LOCATOR",
                    "Tìm thấy file ghi âm thành công ở lần thử ${index + 1} (${
                        com.nhakhoaquangninh.telesales.core.FileLogger.maskUri(
                            match.recording.uri
                        )
                    })"
                )
                return match
            }
        }
        return lastResult
    }

    private fun saveFailedCall(
        snapshot: CallSessionSnapshot,
        callLog: CallLogEntry?,
        callType: CallType,
        failureReason: FailureReason,
        reviewReason: String? = null
    ) {
        val eventTime = callLog?.startedAtMillis?.takeIf { it > 0L }
            ?: snapshot.startedAtMillis.takeIf { it > 0L }
            ?: System.currentTimeMillis()
        val currentCareType = TokenManager.getInstance(appContext).getSelectedCareTypeValue()
        val rawOtherPhone = callLog?.phoneNumber ?: snapshot.otherPhoneNumber
        val normalizedOtherPhone = PhoneNumberNormalizer.normalize(rawOtherPhone)
        val durationSeconds = callLog?.durationSeconds?.coerceAtLeast(0) ?: 0
        val isAnswered = durationSeconds > 0
        val metadata = CallMetadataMapper.create(
            ownerUserId = snapshot.ownerUserId,
            startedAtMillis = eventTime,
            recordingUri = null,
            callType = callType,
            otherPhoneNumber = normalizedOtherPhone,
            ownPhoneNumber = OwnPhoneNumberResolver.resolve(
                context = appContext,
                phoneAccountId = callLog?.phoneAccountId,
                viaNumber = callLog?.viaNumber
            ),
            durationSeconds = durationSeconds,
            callAtFormatted = formatCallTime(eventTime),
            isAnswered = isAnswered,
            careType = currentCareType
        ).copy(latitude = snapshot.latitude, longitude = snapshot.longitude)
        val otherPhone = if (callType == CallType.INCOMING) {
            metadata.phoneNumberFrom
        } else {
            metadata.phoneNumberTo
        }
        val initialReview = if (isAnswered) when (reviewReason) {
            "AMBIGUOUS_MATCH" -> reviewReason
            "RECORDING_TOO_LARGE" -> "recording_too_large"
            else -> null
        } else null
        if (initialReview != null && !com.nhakhoaquangninh.telesales.data.local.SyncStatusManager
                .getInstance(appContext).saveInitialReview(metadata, initialReview)) return
        failedCallEvents.save(
            FailedCallEvent(
                id = "${eventTime}_${otherPhone ?: "unknown"}_${callType.wireValue}",
                phoneNumberFrom = metadata.phoneNumberFrom,
                phoneNumberTo = metadata.phoneNumberTo,
                callAtMillis = eventTime,
                callAtFormatted = requireNotNull(metadata.callAtFormatted),
                callType = callType,
                durationSeconds = durationSeconds,
                failureReason = failureReason,
                callId = metadata.callId,
                latitude = metadata.latitude,
                longitude = metadata.longitude,
                ownerUserId = metadata.ownerUserId
            )
        )
        notifier.notifyHistoryChanged()
        
        if (initialReview != null) return

        com.nhakhoaquangninh.telesales.core.FileLogger.logLocal(appContext, "API_LOG", "location_link session_id=${snapshot.sessionId} call_id=${metadata.callId}")
        uploadScheduler.enqueue(metadata)
    }

    private fun formatCallTime(timestamp: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }.format(Date(timestamp))

    private companion object {
        const val MAX_CALL_LOG_ATTEMPTS = 3
        const val CALL_LOG_RETRY_DELAY_MILLIS = 1_000L
        const val RECORDING_SETTLE_DELAY_MILLIS = 3_000L
    }
}
