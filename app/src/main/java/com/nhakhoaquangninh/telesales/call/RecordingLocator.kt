package com.nhakhoaquangninh.telesales.call

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import com.nhakhoaquangninh.telesales.core.FileLogger
import com.nhakhoaquangninh.telesales.domain.model.CallRecordingWindow
import com.nhakhoaquangninh.telesales.domain.model.RecordingCandidate
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchPolicy
import com.nhakhoaquangninh.telesales.domain.model.RecordingMatchResult

class RecordingLocator(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    fun findMatch(call: CallLogEntry): RecordingMatchResult {
        val window = CallRecordingWindow(
            startedAtMillis = call.startedAtMillis,
            endedAtMillis = call.endedAtMillis,
            durationSeconds = call.durationSeconds
        )
        val candidates = queryRecordings(call.endedAtMillis, window)
        logCandidates(call, window, candidates)
        val result = RecordingMatchPolicy.matchAcrossWindows(window, candidates, call.phoneNumber)
        val readPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_AUDIO
        } else android.Manifest.permission.READ_EXTERNAL_STORAGE
        val canReadAudio = appContext.checkSelfPermission(readPermission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        FileLogger.logLocal(appContext, "RECORDING_SEARCH",
            "search_id=${call.startedAtMillis}_${call.callType.wireValue} candidate_count=${candidates.size} " +
                "read_audio_granted=$canReadAudio " +
                "result=${when (result) {
                    is RecordingMatchResult.Matched -> "matched"
                    is RecordingMatchResult.NeedsReview -> "needs_review:${result.reason}"
                    RecordingMatchResult.NotFound -> "not_found"
                }} device=${Build.MANUFACTURER}/${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")
        return result
    }

    fun resolveReviewedCall(call: CallLogEntry): RecordingCandidate? = reviewDecision(call).recording

    fun reviewDecision(call: CallLogEntry): com.nhakhoaquangninh.telesales.domain.model.ReviewedRecordingDecision {
        val window = CallRecordingWindow(call.startedAtMillis, call.endedAtMillis, call.durationSeconds)
        return RecordingMatchPolicy.reviewDecision(window, call.phoneNumber, queryRecordings(call.endedAtMillis, window))
    }

    fun reviewCandidates(call: CallLogEntry): List<RecordingCandidate> {
        val window = CallRecordingWindow(call.startedAtMillis, call.endedAtMillis, call.durationSeconds)
        val candidates = queryRecordings(call.endedAtMillis, window)
        val result = RecordingMatchPolicy.matchAcrossWindows(window, candidates, call.phoneNumber)
        if (result is RecordingMatchResult.NeedsReview && result.reason.metadataIncomplete) return emptyList()
        return candidates.filter {
            RecordingMatchPolicy.matchAcrossWindows(window, listOf(it), call.phoneNumber) is RecordingMatchResult.Matched
        }
    }

    private fun logCandidates(call: CallLogEntry, window: CallRecordingWindow, candidates: List<RecordingCandidate>) {
        val searchId = "${call.startedAtMillis}_${call.callType.wireValue}"
        FileLogger.logLocal(appContext, "RECORDING_CANDIDATES",
            "search_id=$searchId windows=combined count=${candidates.size} logged=${minOf(candidates.size, 20)} " +
                "call_start_ms=${window.startedAtMillis} call_end_ms=${window.endedAtMillis} duration_s=${window.durationSeconds}")
        candidates.take(20).forEach { candidate ->
            val fallback = RecordingMatchPolicy.match(window, listOf(candidate), call.phoneNumber) == RecordingMatchResult.NotFound
            FileLogger.logLocal(appContext, "RECORDING_CANDIDATE",
                "search_id=$searchId fallback=$fallback uri=${FileLogger.maskUri(candidate.uri)} " +
                    "source_approved=${RecordingMatchPolicy.isApprovedSource(candidate.relativePath)} " +
                    "mime=${FileLogger.safeDiagnostic(candidate.mimeType)} size_bytes=${candidate.sizeBytes} duration_ms=${candidate.durationMillis} " +
                    "modified_ms=${candidate.modifiedAtMillis} added_ms=${candidate.addedAtMillis} " +
                    "reason=${RecordingMatchPolicy.diagnosticReason(window, call.phoneNumber, candidate, fallback)}")
        }
    }

    data class RecordingLookup(
        val recordings: List<RecordingCandidate>,
        val unavailableUris: Set<String>
    )

    fun lookupRecordings(uris: Collection<String>): RecordingLookup {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val ids = uris.mapNotNull { uri ->
            val id = uri.removePrefix("$collection/").toLongOrNull()
            id?.takeIf { ContentUris.withAppendedId(collection, it).toString() == uri }
        }.distinct()
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE
        val canReadAudio = appContext.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val recordings = mutableListOf<RecordingCandidate>()
        val unavailable = mutableSetOf<String>()
        for (batch in ids.chunked(400)) {
            val found = readRecordings(null, ids = batch) ?: continue
            recordings.addAll(found)
            if (!canReadAudio ||
                appContext.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) continue
            val byUri = found.associateBy { it.uri }
            for (id in batch) {
                val uri = ContentUris.withAppendedId(collection, id).toString()
                val file = byUri[uri] ?: continue
                if (RecordingMatchPolicy.selectedFileNeedsReplacement(
                        file.sizeBytes, file.relativePath, file.mimeType, file.displayName)) {
                    unavailable.add(uri)
                }
            }
        }
        return RecordingLookup(approvedRecordings(recordings), unavailable)
    }

    fun getApprovedRecordings(uris: Collection<String>? = null): List<RecordingCandidate> =
        if (uris == null) approvedRecordings(queryRecordings(null)) else lookupRecordings(uris).recordings

    private fun approvedRecordings(recordings: List<RecordingCandidate>): List<RecordingCandidate> =
        recordings.asSequence()
            .filter { RecordingMatchPolicy.isApprovedSource(it.relativePath) }
            .filter { RecordingMatchPolicy.resolveAudioMimeType(it.mimeType, it.displayName) != null }
            .filter { it.sizeBytes > 0L }
            .distinctBy(RecordingCandidate::uri)
            .sortedByDescending(RecordingCandidate::modifiedAtMillis)
            .toList()

    private fun queryRecordings(
        referenceEndMillis: Long?,
        fallbackWindow: CallRecordingWindow? = null
    ): List<RecordingCandidate> = readRecordings(referenceEndMillis, fallbackWindow).orEmpty()

    private fun readRecordings(
        referenceEndMillis: Long?,
        fallbackWindow: CallRecordingWindow? = null,
        ids: List<Long>? = null
    ): List<RecordingCandidate>? {
        val hasRelativePath = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        @Suppress("DEPRECATION")
        val pathColumn = if (hasRelativePath) MediaStore.Audio.Media.RELATIVE_PATH else MediaStore.Audio.Media.DATA
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.DATE_ADDED)
            add(pathColumn)
        }.toTypedArray()
        val selection = if (ids != null) {
            "${MediaStore.Audio.Media._ID} IN (${ids.joinToString(",") { "?" }})"
        } else if (fallbackWindow != null) {
            "(${MediaStore.Audio.Media.DATE_MODIFIED} BETWEEN ? AND ?) OR " +
                "(${MediaStore.Audio.Media.DATE_ADDED} BETWEEN ? AND ?)"
        } else referenceEndMillis?.let {
            "${MediaStore.Audio.Media.DATE_MODIFIED} BETWEEN ? AND ?"
        }
        val selectionArgs = if (ids != null) ids.map(Long::toString).toTypedArray() else if (fallbackWindow != null) {
            val earliest = ((fallbackWindow.startedAtMillis - RecordingMatchPolicy.FALLBACK_EARLY_MILLIS) / 1_000L).toString()
            val latest = ((fallbackWindow.endedAtMillis + RecordingMatchPolicy.FALLBACK_LATE_MILLIS) / 1_000L).toString()
            arrayOf(earliest, latest, earliest, latest)
        } else referenceEndMillis?.let {
            arrayOf(
                ((it - QUERY_EARLY_MILLIS) / 1_000L).toString(),
                ((it + QUERY_LATE_MILLIS) / 1_000L).toString()
            )
        }
        return try {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val modifiedIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val durationIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val addedIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                val pathIndex = cursor.getColumnIndex(pathColumn)
                buildList {
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIndex)
                        val storedPath = pathIndex.takeIf { it >= 0 }?.let(cursor::getString)
                        // Android 9 supplies the full filename. Match only its containing directory.
                        val directory = recordingDirectory(storedPath, hasRelativePath)
                        add(
                            RecordingCandidate(
                                uri = ContentUris.withAppendedId(
                                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                                    id
                                ).toString(),
                                displayName = cursor.getString(nameIndex).orEmpty(),
                                mimeType = cursor.getString(mimeIndex),
                                relativePath = directory,
                                modifiedAtMillis = cursor.getLong(modifiedIndex) * 1_000L,
                                durationMillis = cursor.getLong(durationIndex).takeIf { it > 0L },
                                sizeBytes = if (cursor.isNull(sizeIndex)) -1L else cursor.getLong(sizeIndex),
                                addedAtMillis = addedIndex.takeIf { it >= 0 && !cursor.isNull(it) }
                                    ?.let { cursor.getLong(it).takeIf { seconds -> seconds > 0 }?.times(1_000L) }
                            )
                        )
                    }
                }
            }
        } catch (_: SecurityException) {
            Log.w(TAG, "Không có quyền đọc MediaStore")
            FileLogger.logLocal(appContext, "RECORDING_SEARCH", "outcome=permission_denied sdk=${Build.VERSION.SDK_INT}")
            null
        } catch (_: RuntimeException) {
            Log.e(TAG, "Không thể đọc MediaStore")
            FileLogger.logLocal(appContext, "RECORDING_SEARCH", "outcome=query_failed sdk=${Build.VERSION.SDK_INT}")
            null
        }
    }

    private fun recordingDirectory(path: String?, hasRelativePath: Boolean): String? =
        if (hasRelativePath) path else path?.substringBeforeLast('/', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() }?.plus("/")

    private companion object {
        const val TAG = "RecordingLocator"
        const val QUERY_EARLY_MILLIS = 20_000L
        const val QUERY_LATE_MILLIS = 90_000L
    }
}
