package com.nhakhoaquangninh.telesales.domain.model

import kotlin.math.abs

data class RecordingCandidate(
    val uri: String,
    val displayName: String,
    val mimeType: String?,
    val relativePath: String?,
    val modifiedAtMillis: Long,
    val durationMillis: Long?,
    val sizeBytes: Long,
    val addedAtMillis: Long? = null
)

data class CallRecordingWindow(
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val durationSeconds: Int
)

enum class RecordingMatchConfidence { STRONG }

enum class RecordingReviewReason {
    SOURCE_NOT_APPROVED,
    AMBIGUOUS_SOURCE,
    MIME_NOT_AUDIO,
    DURATION_UNAVAILABLE,
    DURATION_MISMATCH,
    INVALID_SIZE,
    RECORDING_TOO_LARGE,
    AMBIGUOUS_MATCH;

    val metadataIncomplete: Boolean
        get() = this == INVALID_SIZE || this == DURATION_UNAVAILABLE
}

sealed interface RecordingMatchResult {
    data class Matched(
        val recording: RecordingCandidate,
        val confidence: RecordingMatchConfidence
    ) : RecordingMatchResult

    data class NeedsReview(val reason: RecordingReviewReason) : RecordingMatchResult

    data object NotFound : RecordingMatchResult
}

data class ReviewedRecordingDecision(
    val recording: RecordingCandidate?, val eligibleCount: Int, val reason: String
)

object RecordingMatchPolicy {
    /** Uses the matcher itself so diagnostics cannot drift from matching rules. */
    fun diagnosticReason(call: CallRecordingWindow, phoneNumber: String?, candidate: RecordingCandidate, fallback: Boolean): String {
        if (!fallback && candidate.modifiedAtMillis !in
            (call.endedAtMillis - EARLY_TOLERANCE_MILLIS)..(call.endedAtMillis + LATE_TOLERANCE_MILLIS)) {
            return "end_time_outside_window"
        }
        if (clearlyDifferentPhone(candidate.displayName, phoneNumber)) return "filename_phone_mismatch"
        reviewReason(call, candidate)?.let { return it.name.lowercase() }
        if (fallback && matchFallback(call, phoneNumber, listOf(candidate)) == RecordingMatchResult.NotFound) {
            val phone = normalizePhoneToken(phoneNumber.orEmpty()) ?: return "call_phone_unavailable"
            val matches = Regex("\\+?\\d{10,13}").findAll(candidate.displayName).any {
                candidate.displayName.getOrNull(it.range.first - 1)?.isDigit() != true &&
                    candidate.displayName.getOrNull(it.range.last + 1)?.isDigit() != true &&
                    normalizePhoneToken(it.value) == phone
            }
            return if (!matches) "filename_phone_mismatch" else "fallback_time_outside_window"
        }
        return "eligible_requires_unique_match"
    }
    const val MAX_RECORDING_BYTES = 50L * 1024L * 1024L
    private const val EARLY_TOLERANCE_MILLIS = 15_000L
    private const val LATE_TOLERANCE_MILLIS = 75_000L
    private const val MIN_DURATION_TOLERANCE_MILLIS = 10_000L
    private const val DURATION_TOLERANCE_RATIO = 0.25
    const val FALLBACK_LATE_MILLIS = 90_000L
    const val FALLBACK_EARLY_MILLIS = 15_000L

    private val approvedPathMarkers = setOf(
        "recordings/call/",
        "recordings/call records/",
        "record/call/",
        "record/callrec/",
        "callrecordings/",
        "call_rec/",
        "callrec/",
        "call recording/",
        "call records/",
        "miui/sound_recorder/call_rec/",
        "sound_recorder/call_rec/",
        "vivo/callrecord/",
        "coloros/recorder/call/",
        "recorder/call/",
        "phonerecord/",
        "sounds/call/",
        "sounds/callrecorder/",
        "sounds/callrec/",
        "audio/call/"
    )

    private val ambiguousPathMarkers = setOf(
        "recordings/",
        "miui/sound_recorder/",
        "sound_recorder/",
        "vivo/record/",
        "coloros/recorder/",
        "recorder/",
        "voice recorder/",
        "sounds/",
        "audio/recordings/",
        "music/recordings/",
        "voice/"
    )

    fun match(
        call: CallRecordingWindow,
        candidates: List<RecordingCandidate>,
        phoneNumber: String? = null
    ): RecordingMatchResult {
        return assessCandidates(call, candidates.filter { primaryTimeMatches(call, it, phoneNumber) })
    }

    private fun primaryTimeMatches(call: CallRecordingWindow, candidate: RecordingCandidate, phone: String?) =
        !clearlyDifferentPhone(candidate.displayName, phone) && candidate.modifiedAtMillis in
            (call.endedAtMillis - EARLY_TOLERANCE_MILLIS)..(call.endedAtMillis + LATE_TOLERANCE_MILLIS)

    fun matchAcrossWindows(call: CallRecordingWindow, candidates: List<RecordingCandidate>, phoneNumber: String?): RecordingMatchResult {
        val phone = normalizePhoneToken(phoneNumber.orEmpty())
        return assessCandidates(call, candidates.distinctBy { it.uri }.filter {
            primaryTimeMatches(call, it, phoneNumber) || (phone != null && fallbackTimeMatches(call, it, phone))
        })
    }

    private fun assessCandidates(call: CallRecordingWindow, candidates: List<RecordingCandidate>): RecordingMatchResult {
        if (candidates.isEmpty()) return RecordingMatchResult.NotFound
        val assessed = candidates.map { it to reviewReason(call, it) }
        val strong = assessed.filter { it.second == null }.map { it.first }
        if (strong.size > 1) {
            return RecordingMatchResult.NeedsReview(RecordingReviewReason.AMBIGUOUS_MATCH)
        }
        val incomplete = assessed.firstOrNull { (_, reason) ->
            reason?.metadataIncomplete == true
        }?.second
        if (incomplete != null) return RecordingMatchResult.NeedsReview(incomplete)
        if (strong.size == 1) {
            return RecordingMatchResult.Matched(strong.single(), RecordingMatchConfidence.STRONG)
        }
        return RecordingMatchResult.NeedsReview(
            assessed.firstNotNullOf { it.second }
        )
    }

    // Require a full phone token as extra evidence before considering other timestamps.
    fun matchFallback(
        call: CallRecordingWindow,
        phoneNumber: String?,
        candidates: List<RecordingCandidate>
    ): RecordingMatchResult {
        val phone = normalizePhoneToken(phoneNumber.orEmpty()) ?: return RecordingMatchResult.NotFound
        return assessCandidates(call, candidates.distinctBy { it.uri }.filter { fallbackTimeMatches(call, it, phone) })
    }

    private fun fallbackTimeMatches(call: CallRecordingWindow, candidate: RecordingCandidate, phone: String): Boolean {
        val nameMatches = filenameMatches(candidate.displayName, phone)
        val modifiedNearStart = candidate.modifiedAtMillis in
            (call.startedAtMillis - FALLBACK_EARLY_MILLIS)..(call.startedAtMillis + FALLBACK_EARLY_MILLIS)
        // A delayed index timestamp alone is not enough: it could belong to
        // another call to the same customer. Require it near a call boundary.
        val addedInWindow = candidate.addedAtMillis?.let {
            it in (call.startedAtMillis - FALLBACK_EARLY_MILLIS)..(call.startedAtMillis + FALLBACK_EARLY_MILLIS) ||
                it in (call.endedAtMillis - EARLY_TOLERANCE_MILLIS)..(call.endedAtMillis + LATE_TOLERANCE_MILLIS)
        } == true
        return nameMatches && (modifiedNearStart || addedInWindow)
    }

    fun filenameMatchesPhone(displayName: String, phoneNumber: String?): Boolean {
        val phone = normalizePhoneToken(phoneNumber.orEmpty()) ?: return false
        return filenameMatches(displayName, phone)
    }

    private val phoneToken = Regex("(?<!\\d)\\+?\\d{10,13}(?!\\d)")

    private fun filenamePhones(name: String) =
        phoneToken.findAll(name).mapNotNull { normalizePhoneToken(it.value) }.toSet()

    private fun filenameMatches(displayName: String, phone: String) = phone in filenamePhones(displayName)

    fun clearlyDifferentPhone(name: String, phoneNumber: String?): Boolean {
        val phone = normalizePhoneToken(phoneNumber.orEmpty()) ?: return false
        val named = filenamePhones(name)
        return named.isNotEmpty() && phone !in named
    }

    fun resolveReviewedCall(window: CallRecordingWindow, phoneNumber: String?,
                            candidates: List<RecordingCandidate>): RecordingCandidate? {
        return reviewDecision(window, phoneNumber, candidates).recording
    }

    fun reviewDecision(window: CallRecordingWindow, phoneNumber: String?,
                       candidates: List<RecordingCandidate>): ReviewedRecordingDecision {
        val phone = normalizePhoneToken(phoneNumber.orEmpty())
            ?: return ReviewedRecordingDecision(null, 0, "phone_unavailable")
        var chosen: RecordingCandidate? = null
        var eligible = 0
        var incomplete = false
        var oversized = false
        for (candidate in candidates.distinctBy { it.uri }) {
            if (clearlyDifferentPhone(candidate.displayName, phone)) continue
            val primary = match(window, listOf(candidate))
            val result = if (primary == RecordingMatchResult.NotFound) matchFallback(window, phone, listOf(candidate)) else primary
            if (result is RecordingMatchResult.Matched) {
                eligible++
                if (filenamePhones(candidate.displayName).singleOrNull() == phone) chosen = candidate
            } else if (result is RecordingMatchResult.NeedsReview &&
                result.reason.metadataIncomplete) {
                incomplete = true
            } else if (result is RecordingMatchResult.NeedsReview &&
                result.reason == RecordingReviewReason.RECORDING_TOO_LARGE && filenameMatches(candidate.displayName, phone)) {
                oversized = true
            }
        }
        val reason = when {
            incomplete -> "metadata_incomplete"
            eligible == 0 && oversized -> "recording_too_large"
            eligible == 0 -> "no_eligible_recording"
            eligible > 1 -> "multiple_recordings"
            chosen == null -> "phone_unverified"
            else -> "unique_match"
        }
        return ReviewedRecordingDecision(chosen.takeIf { reason == "unique_match" }, eligible, reason)
    }

    private fun normalizePhoneToken(value: String): String? {
        val digits = value.filter(Char::isDigit)
        val local = if (digits.startsWith("84") && digits.length == 11) "0" + digits.drop(2) else digits
        return local.takeIf { it.length in 10..11 && it.startsWith("0") }
    }

    private fun isUnspecifiedMime(mimeType: String?) =
        mimeType.isNullOrBlank() || mimeType.equals("application/octet-stream", ignoreCase = true)

    fun resolveAudioMimeType(mimeType: String?, displayName: String): String? {
        if (mimeType?.startsWith("audio/", ignoreCase = true) == true) return mimeType
        if (!isUnspecifiedMime(mimeType)) return null
        return when (displayName.substringAfterLast('.', "").lowercase()) {
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "amr" -> "audio/amr"
            "3gp", "3gpp" -> "audio/3gpp"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "opus" -> "audio/opus"
            else -> null
        }
    }

    fun selectedFileNeedsReplacement(sizeBytes: Long?, directory: String?, mimeType: String?,
                                     displayName: String? = null): Boolean =
        sizeBytes == 0L || (!directory.isNullOrBlank() && !isApprovedSource(directory)) ||
            ((!isUnspecifiedMime(mimeType) || !displayName.isNullOrBlank()) &&
                resolveAudioMimeType(mimeType, displayName.orEmpty()) == null)

    fun isApprovedSource(relativePath: String?) = containsDirectory(relativePath, approvedPathMarkers)

    fun isAmbiguousSource(relativePath: String?) = containsDirectory(relativePath, ambiguousPathMarkers)

    private fun containsDirectory(path: String?, markers: Set<String>): Boolean {
        val directory = path?.trim()?.replace('\\', '/')?.trim('/')?.lowercase() ?: return false
        val normalized = "/$directory/"
        return markers.any { normalized.contains("/$it") }
    }

    private fun reviewReason(
        call: CallRecordingWindow,
        candidate: RecordingCandidate
    ): RecordingReviewReason? {
        if (!isApprovedSource(candidate.relativePath)) {
            if (isAmbiguousSource(candidate.relativePath)) {
                return RecordingReviewReason.AMBIGUOUS_SOURCE
            }
            return RecordingReviewReason.SOURCE_NOT_APPROVED
        }
        if (resolveAudioMimeType(candidate.mimeType, candidate.displayName) == null) {
            return RecordingReviewReason.MIME_NOT_AUDIO
        }
        if (candidate.sizeBytes <= 0L) return RecordingReviewReason.INVALID_SIZE
        val recordingDuration = candidate.durationMillis
            ?.takeIf { it > 0L }
            ?: return RecordingReviewReason.DURATION_UNAVAILABLE
        val callDuration = call.durationSeconds.coerceAtLeast(0) * 1_000L
        if (callDuration <= 0L) return RecordingReviewReason.DURATION_MISMATCH
        val tolerance = maxOf(
            MIN_DURATION_TOLERANCE_MILLIS,
            (callDuration * DURATION_TOLERANCE_RATIO).toLong()
        )
        if (abs(recordingDuration - callDuration) > tolerance) {
            return RecordingReviewReason.DURATION_MISMATCH
        }
        if (candidate.sizeBytes > MAX_RECORDING_BYTES) return RecordingReviewReason.RECORDING_TOO_LARGE
        return null
    }
}
