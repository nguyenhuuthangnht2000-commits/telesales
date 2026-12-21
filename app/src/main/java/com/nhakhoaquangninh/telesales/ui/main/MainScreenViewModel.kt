package com.nhakhoaquangninh.telesales.ui.main

import android.content.Context
import android.util.Log
import com.nhakhoaquangninh.telesales.R
import com.nhakhoaquangninh.telesales.ServiceLocator
import com.nhakhoaquangninh.telesales.core.BaseViewModel
import com.nhakhoaquangninh.telesales.data.local.FailedCallEvent
import com.nhakhoaquangninh.telesales.data.local.FailedCallEventManager
import com.nhakhoaquangninh.telesales.data.local.SyncStatus
import com.nhakhoaquangninh.telesales.data.local.SyncStatusManager
import com.nhakhoaquangninh.telesales.data.local.TokenManager
import com.nhakhoaquangninh.telesales.domain.common.ErrorSource
import com.nhakhoaquangninh.telesales.domain.common.Resource
import com.nhakhoaquangninh.telesales.domain.model.CallRecordMetadata
import com.nhakhoaquangninh.telesales.domain.model.CallRecordingWindow
import com.nhakhoaquangninh.telesales.domain.model.CareTypeOption
import com.nhakhoaquangninh.telesales.domain.model.RecordingCandidate
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchPolicy
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult
import com.nhakhoaquangninh.telesales.domain.model.UserSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

data class AudioItemState(
    val recording: RecordingCandidate,
    val status: SyncStatus,
    val metadata: CallRecordMetadata? = null,
    val recordId: String = recording.uri
)

class MainScreenViewModel : BaseViewModel() {
    private val requestOtpUseCase = ServiceLocator.requestOtpUseCase
    private val verifyOtpUseCase = ServiceLocator.verifyOtpUseCase

    private val _selectedCareType = MutableStateFlow<CareTypeOption?>(null)
    val selectedCareType: StateFlow<CareTypeOption?> = _selectedCareType

    private val _audioFiles = MutableStateFlow<List<AudioItemState>>(emptyList())
    val audioFiles: StateFlow<List<AudioItemState>> = _audioFiles

    private val _failedCallEvents = MutableStateFlow<List<FailedCallEvent>>(emptyList())
    val failedCallEvents: StateFlow<List<FailedCallEvent>> = _failedCallEvents

    private val _callRecords = MutableStateFlow<List<com.nhakhoaquangninh.telesales.data.local.room.CallRecordEntity>>(emptyList())
    val callRecords: StateFlow<List<com.nhakhoaquangninh.telesales.data.local.room.CallRecordEntity>> = _callRecords

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing

    private val _requestStopServiceOtpState = MutableStateFlow<Resource<String>>(Resource.Idle)
    val requestStopServiceOtpState: StateFlow<Resource<String>> = _requestStopServiceOtpState

    private val _verifyStopServiceOtpState = MutableStateFlow<Resource<UserSession>>(Resource.Idle)
    val verifyStopServiceOtpState: StateFlow<Resource<UserSession>> = _verifyStopServiceOtpState

    private val _stopServiceOtpInput = MutableStateFlow("")
    val stopServiceOtpInput: StateFlow<String> = _stopServiceOtpInput

    private val _stopServiceOtpError = MutableStateFlow<String?>(null)
    val stopServiceOtpError: StateFlow<String?> = _stopServiceOtpError

    fun initCareType(options: List<CareTypeOption>, savedValue: Int? = null, context: Context? = null) {
        if (options.isEmpty()) return
        if (_selectedCareType.value == null) {
            val found = options.find { it.value == savedValue } ?: options.first()
            _selectedCareType.value = found
            context?.let {
                TokenManager.getInstance(it).saveSelectedCareTypeValue(found.value)
            }
        }
    }

    fun onCareTypeSelected(option: CareTypeOption, context: Context? = null) {
        _selectedCareType.value = option
        context?.let {
            TokenManager.getInstance(it).saveSelectedCareTypeValue(option.value)
        }
    }

    fun onStopServiceOtpChanged(input: String) {
        if (input.length <= 6 && input.all { it.isDigit() }) {
            _stopServiceOtpInput.value = input
            if (_stopServiceOtpError.value != null) {
                _stopServiceOtpError.value = null
            }
        }
    }

    fun requestStopServiceOtp(userId: Int) {
        _requestStopServiceOtpState.value = Resource.Loading
        launchSafe(onError = { error -> _requestStopServiceOtpState.value = error }) {
            val result = withContext(Dispatchers.IO) { requestOtpUseCase(userId.toString()) }
            _requestStopServiceOtpState.value = result
        }
    }

    fun verifyStopServiceOtp(userId: Int, context: Context, onSuccess: () -> Unit) {
        val otp = _stopServiceOtpInput.value
        _verifyStopServiceOtpState.value = Resource.Loading
        launchSafe(onError = { error -> _verifyStopServiceOtpState.value = error }) {
            val result = withContext(Dispatchers.IO) { verifyOtpUseCase(userId, otp) }
            if (result is Resource.Error && result.source == ErrorSource.APP_CLIENT) {
                _stopServiceOtpError.value = result.message
            } else if (result is Resource.Success) {
                TokenManager.getInstance(context).setMonitoringEnabled(false)
                onSuccess()
            }
            _verifyStopServiceOtpState.value = result
        }
    }

    fun resetRequestStopServiceOtpState() {
        _requestStopServiceOtpState.value = Resource.Idle
    }

    fun resetStopServiceOtpState() {
        _requestStopServiceOtpState.value = Resource.Idle
        _verifyStopServiceOtpState.value = Resource.Idle
        _stopServiceOtpInput.value = ""
        _stopServiceOtpError.value = null
    }

    private var loadingHistory = false
    private var refreshRequested = false

    fun loadFiles(context: Context) {
        if (loadingHistory) {
            refreshRequested = true
            return
        }
        loadingHistory = true
        val appContext = context.applicationContext
        launchSafe(onError = { Log.e(TAG, "Không thể tải lịch sử cuộc gọi") }) {
            try {
                do {
                    refreshRequested = false
                    refreshHistory(appContext)
                } while (refreshRequested)
            } finally {
                loadingHistory = false
            }
        }
    }

    private suspend fun refreshHistory(appContext: Context) {
        ServiceLocator.init(appContext)
        val result = withContext(Dispatchers.IO) {
            val syncManager = SyncStatusManager.getInstance(appContext)
            val currentUserId = TokenManager.getInstance(appContext).getUserId()
            val db = com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase.getDatabase(appContext)
            val dao = db.callRecordDao()
            val userRecords = dao.getByOwner(currentUserId)

            val recordsByUri = userRecords.groupBy { it.recordingUri ?: it.id }
            val lookup = ServiceLocator.recordingLocator.lookupRecordings(recordsByUri.keys)
            var changed = false
            for (row in userRecords) {
                val uri = row.recordingUri ?: continue
                if (row.status == SyncStatus.FAILED.name && row.isAnswered &&
                    row.recordingDecisionSource == SyncStatusManager.USER_SELECTED && uri in lookup.unavailableUris) {
                    if (dao.requestMissingFileSelection(row.id, currentUserId, uri, row.uploadGeneration,
                            row.updatedAtMillis, System.currentTimeMillis()) > 0) changed = true
                }
            }
            val states = lookup.recordings.flatMap { recording ->
                recordsByUri[recording.uri].orEmpty().mapNotNull { row ->
                    val metadata = syncManager.metadataFrom(row) ?: return@mapNotNull null
                    AudioItemState(recording, SyncStatus.entries.find { it.name == row.status } ?: SyncStatus.PENDING, metadata, row.id)
                }
            }
            Triple(states, FailedCallEventManager.getInstance(appContext).getByOwner(currentUserId),
                if (changed) dao.getByOwner(currentUserId) else userRecords)
        }
        _audioFiles.value = result.first
        _failedCallEvents.value = result.second
        _callRecords.value = result.third
    }

    fun deleteFailedCallEvent(context: Context, eventId: String) {
        val appContext = context.applicationContext
        launchSafe(onError = { Log.e(TAG, "Không thể xóa lịch sử cuộc gọi") }) {
            _failedCallEvents.value = withContext(Dispatchers.IO) {
                val currentUserId = TokenManager.getInstance(appContext).getUserId()
                FailedCallEventManager.getInstance(appContext).run {
                    remove(eventId, currentUserId)
                    getByOwner(currentUserId)
                }
            }
        }
    }

    fun recoverRecording(
        context: Context,
        recordId: String,
        selectedUri: String?,
        onChoices: (List<RecordingCandidate>) -> Unit,
        onMessage: (String) -> Unit
    ) {
        val app = context.applicationContext
        launchSafe(onError = { onMessage(it.message) }) {
            val choices = withContext(Dispatchers.IO) {
                val manager = SyncStatusManager.getInstance(app)
                val metadata = manager.getMetadata(recordId, allowMissingRecording = true)
                fun logReview(action: String, reason: String, count: Int? = null) {
                    val fileId = selectedUri?.substringAfterLast('/')?.toLongOrNull()
                    com.nhakhoaquangninh.telesales.core.FileLogger.logLocal(app, "MANUAL_REVIEW",
                        "call_id=${metadata?.callId ?: "unknown"} action=$action reason=$reason " +
                            "eligible=${count ?: "unknown"} selected_file_id=${fileId ?: "none"}")
                }
                if (metadata == null || metadata.ownerUserId != TokenManager.getInstance(app).getUserId() ||
                    manager.getStatus(recordId) !in setOf(SyncStatus.FAILED, SyncStatus.NEEDS_REVIEW)
                ) {
                    logReview("skip", "record_or_session_changed")
                    return@withContext emptyList<RecordingCandidate>()
                }
                val phone = if (metadata.callType == com.nhakhoaquangninh.telesales.domain.model.CallType.INCOMING)
                    metadata.phoneNumberFrom else metadata.phoneNumberTo
                val call = com.nhakhoaquangninh.telesales.call.CallLogEntry(phone, metadata.callType,
                    metadata.startedAtMillis, metadata.durationSeconds)
                val eligible = ServiceLocator.recordingLocator.reviewCandidates(call)
                if (eligible.isEmpty()) {
                    logReview("wait", "not_found", 0)
                    return@withContext emptyList<RecordingCandidate>()
                }
                if (selectedUri == null && (eligible.size > 1 || manager.decisionSource(recordId) == SyncStatusManager.USER_SELECTED ||
                        manager.getFailureReason(recordId) in setOf("AMBIGUOUS_MATCH", SyncStatusManager.SELECTION_REQUIRED))) {
                    logReview("present_choices", "confirmation_required", eligible.size)
                    return@withContext eligible
                }
                val selected = eligible.singleOrNull { it.uri == selectedUri }
                if (selectedUri != null && selected == null) {
                    logReview("wait", "selection_no_longer_eligible", eligible.size)
                    return@withContext emptyList()
                }
                if (!ServiceLocator.uploadScheduler.resumeReview(
                        metadata.copy(recordingUri = (selected ?: eligible.single()).uri), recordId,
                        automaticCandidate = if (selected == null) eligible.single() else null,
                        selectedUri = selected?.uri)) {
                    logReview("wait", "reservation_declined", eligible.size)
                    return@withContext emptyList()
                }
                logReview("enqueue_requested", if (selected != null) "user_selected" else "unique_candidate", eligible.size)
                null
            }
            when {
                choices == null -> {
                    loadFiles(app)
                    onMessage(app.getString(R.string.msg_upload_queued))
                }
                choices.isEmpty() -> onMessage(app.getString(R.string.msg_recording_needs_review))
                else -> onChoices(choices)
            }
        }
    }

    fun syncFiles(
        context: Context,
        files: List<AudioItemState>,
        onResult: (String, Boolean) -> Unit
    ) {
        val appContext = context.applicationContext
        launchSafe(onError = { error ->
            _isSyncing.value = false
            onResult(error.message, false)
        }) {
            _isSyncing.value = true
            ServiceLocator.init(appContext)
            val currentCareType = _selectedCareType.value?.value ?: TokenManager.getInstance(appContext).getSelectedCareTypeValue()
            val scheduledCount = withContext(Dispatchers.IO) {
                val syncManager = SyncStatusManager.getInstance(appContext)
                val dao = com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase
                    .getDatabase(appContext).callRecordDao()
                val owner = TokenManager.getInstance(appContext).getUserId()
                files.count { item ->
                    val row = dao.getById(item.recordId) ?: return@count false
                    if (row.ownerUserId != owner || row.recordingUri != item.recording.uri ||
                        row.failureReason == "AMBIGUOUS_MATCH") return@count false
                    val metadata = syncManager.metadataFrom(row) ?: return@count false
                    val enriched = metadata.copy(careType = metadata.careType ?: currentCareType)
                    if (!isStrongUploadCandidate(item.copy(metadata = metadata))) {
                        dao.markInvalidBatchCandidate(row.id, owner, item.recording.uri, row.updatedAtMillis,
                            System.currentTimeMillis())
                        return@count false
                    }
                    when (row.status) {
                        "FAILED", "NEEDS_REVIEW" -> ServiceLocator.uploadScheduler.resumeReview(
                            enriched, row.id, automaticCandidate = item.recording)
                        "PENDING", "RETRYABLE" -> ServiceLocator.uploadScheduler.enqueue(
                            enriched, row.id, automaticCandidate = item.recording)
                        else -> false
                    }
                }
            }
            loadFiles(appContext)
            _isSyncing.value = false
            if (scheduledCount == files.size && scheduledCount > 0) {
                onResult(appContext.getString(R.string.msg_upload_queued), true)
            } else {
                onResult(appContext.getString(R.string.msg_recording_needs_review), false)
            }
        }
    }

    private fun isStrongUploadCandidate(item: AudioItemState): Boolean {
        val metadata = item.metadata ?: return false
        if (metadata.recordingUri != item.recording.uri || metadata.durationSeconds <= 0 || metadata.startedAtMillis <= 0) {
            return false
        }
        val durationMillis = metadata.durationSeconds * 1_000L
        val match = RecordingMatchPolicy.matchAcrossWindows(
            CallRecordingWindow(
                startedAtMillis = metadata.startedAtMillis,
                endedAtMillis = metadata.startedAtMillis + durationMillis,
                durationSeconds = metadata.durationSeconds
            ),
            listOf(item.recording),
            if (metadata.callType == com.nhakhoaquangninh.telesales.domain.model.CallType.INCOMING) metadata.phoneNumberFrom else metadata.phoneNumberTo
        )
        return match is RecordingMatchResult.Matched
    }

    private companion object {
        const val TAG = "MainScreenViewModel"
    }
}