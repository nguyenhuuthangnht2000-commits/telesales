package com.nhakhoaquangninh.telesales.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingDiagnosticTest {
    private val call = CallRecordingWindow(100_000L, 130_000L, 30)
    private val candidate = RecordingCandidate(
        uri = "content://media/external/audio/media/1",
        displayName = "Call_0901234567.m4a",
        mimeType = "audio/mp4",
        relativePath = "Recordings/Call/",
        modifiedAtMillis = 130_000L,
        durationMillis = 30_000L,
        sizeBytes = 100_000L
    )

    @Test fun renamedSelectedFileWithGenericMimeRequiresReselection() {
        val generic = "application/octet-stream"
        val folder = "Recordings/Call/"
        assertEquals(true, RecordingMatchPolicy.selectedFileNeedsReplacement(1024, folder, generic, "call.bin"))
        assertEquals(false, RecordingMatchPolicy.selectedFileNeedsReplacement(1024, folder, generic, null))
        assertEquals(false, RecordingMatchPolicy.selectedFileNeedsReplacement(1024, folder, generic, " "))
    }

    @Test fun genericMimeKeepsSelectedM4aEligibleForRetry() {
        val generic = "application/octet-stream"
        val file = candidate.copy(displayName = "call.M4A", mimeType = generic)
        assertEquals("audio/mp4", RecordingMatchPolicy.resolveAudioMimeType(generic, file.displayName))
        assertEquals(false, RecordingMatchPolicy.selectedFileNeedsReplacement(file.sizeBytes, file.relativePath, generic, file.displayName))
        assertEquals(RecordingMatchResult.Matched(file, RecordingMatchConfidence.STRONG),
            RecordingMatchPolicy.matchAcrossWindows(call, listOf(file), "0901234567"))
        assertEquals(null, RecordingMatchPolicy.resolveAudioMimeType(generic, "unknown.bin"))
        assertEquals(null, RecordingMatchPolicy.resolveAudioMimeType("video/mp4", file.displayName))
    }

    @Test fun selectedRecordingRequiresConfirmedInvalidMetadataBeforeReselection() {
        val folder = "Recordings/Call/"
        assertEquals(true, RecordingMatchPolicy.selectedFileNeedsReplacement(0, folder, "audio/mp4"))
        assertEquals(true, RecordingMatchPolicy.selectedFileNeedsReplacement(1024, "Download/", "audio/mp4"))
        assertEquals(true, RecordingMatchPolicy.selectedFileNeedsReplacement(1024, folder, "video/mp4"))
        assertEquals(false, RecordingMatchPolicy.selectedFileNeedsReplacement(1024, folder, "audio/mp4"))
        assertEquals(false, RecordingMatchPolicy.selectedFileNeedsReplacement(null, null, null))
        assertEquals(false, RecordingMatchPolicy.selectedFileNeedsReplacement(-1, "", null))
    }

    @Test fun rejectMultipleForeignNumbersButAcceptCustomerAmongNumbers() {
        val file = candidate.copy(displayName = "0902222222_0903333333.m4a")
        assertEquals(RecordingMatchResult.NotFound,
            RecordingMatchPolicy.matchAcrossWindows(call, listOf(file), "0901111111"))
        assertEquals(RecordingMatchResult.Matched(file, RecordingMatchConfidence.STRONG),
            RecordingMatchPolicy.matchAcrossWindows(call, listOf(file), "+84902222222"))
    }

    @Test fun sourceMarkersRequireCompleteDirectoryNames() {
        assertEquals(false, RecordingMatchPolicy.isApprovedSource("Downloads/OldCallRecordings/"))
        assertEquals(false, RecordingMatchPolicy.isAmbiguousSource("Downloads/OldRecordings/"))
        assertEquals(true, RecordingMatchPolicy.isApprovedSource("/storage/emulated/0/CallRecordings/"))
        assertEquals(true, RecordingMatchPolicy.isApprovedSource("Recordings/Call"))
        assertEquals(true, RecordingMatchPolicy.isAmbiguousSource("Music/Recordings/2026/"))
    }

    @Test fun combinedWindowsDetectSeparateFilesAndCountEachUriOnce() {
        val end = candidate.copy(displayName = "call.m4a")
        val start = candidate.copy(uri = "content://media/external/audio/media/2", modifiedAtMillis = call.startedAtMillis)
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.AMBIGUOUS_MATCH),
            RecordingMatchPolicy.matchAcrossWindows(call, listOf(end, start), "0901234567"))
        val both = candidate.copy(addedAtMillis = call.startedAtMillis)
        assertEquals(RecordingMatchResult.Matched(both, RecordingMatchConfidence.STRONG),
            RecordingMatchPolicy.matchAcrossWindows(call, listOf(both, both), "0901234567"))
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.INVALID_SIZE),
            RecordingMatchPolicy.matchAcrossWindows(call, listOf(end, start.copy(sizeBytes = 0)), "0901234567"))
    }

    @Test fun incompleteCompetitorBlocksAutomaticMatchUntilIndexed() {
        val other = candidate.copy(uri = "content://media/external/audio/media/2", durationMillis = null)
        val unnamed = candidate.copy(displayName = "call.m4a")
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.DURATION_UNAVAILABLE),
            RecordingMatchPolicy.match(call, listOf(unnamed, other)))
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.AMBIGUOUS_MATCH),
            RecordingMatchPolicy.match(call, listOf(unnamed, other.copy(durationMillis = 30_000L))))
    }

    @Test fun fallbackAndReviewBothWaitForIncompleteCompetitor() {
        val ready = candidate.copy(modifiedAtMillis = call.startedAtMillis)
        val pending = ready.copy(uri = "content://media/external/audio/media/2", sizeBytes = 0)
        val recordings = listOf(pending, ready)
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.INVALID_SIZE),
            RecordingMatchPolicy.matchFallback(call, "0901234567", recordings))
        assertEquals("metadata_incomplete",
            RecordingMatchPolicy.reviewDecision(call, "0901234567", recordings).reason)
    }

    @Test fun outsideOriginalWindowIsExplained() {
        assertEquals("end_time_outside_window", RecordingMatchPolicy.diagnosticReason(
            call, "0901234567", candidate.copy(modifiedAtMillis = 10_000L), false))
    }

    @Test fun invalidAudioIsExplainedWithoutChangingMatch() {
        val invalid = candidate.copy(sizeBytes = 0)
        assertEquals("invalid_size", RecordingMatchPolicy.diagnosticReason(call, "0901234567", invalid, false))
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.INVALID_SIZE),
            RecordingMatchPolicy.match(call, listOf(invalid)))
    }

    @Test fun fallbackPhoneMismatchIsDistinguishedFromTimeMismatch() {
        assertEquals("filename_phone_mismatch", RecordingMatchPolicy.diagnosticReason(
            call, "0987654321", candidate, true))
        assertEquals("fallback_time_outside_window", RecordingMatchPolicy.diagnosticReason(
            call, "0901234567", candidate, true))
    }

    @Test fun fallbackEligibleCandidateStillRequiresUniqueMatch() {
        assertEquals("eligible_requires_unique_match", RecordingMatchPolicy.diagnosticReason(
            call, "0901234567", candidate.copy(addedAtMillis = 130_000L), true))
    }
    @Test fun reviewResolvesWhenOnlyOneNumberMatches() {
        val other = candidate.copy(uri = "content://media/external/audio/media/2", displayName = "Call_0987654321.m4a")
        assertEquals(candidate, RecordingMatchPolicy.resolveReviewedCall(call, "+84901234567", listOf(other, candidate)))
    }

    @Test fun reviewWaitsWhenAnotherFileCouldStillBelongToTheCall() {
        val other = candidate.copy(uri = "content://media/external/audio/media/2")
        for (alternative in listOf(other, other.copy(displayName = "Call.m4a"), other.copy(durationMillis = null))) {
            org.junit.Assert.assertNull(RecordingMatchPolicy.resolveReviewedCall(call, "0901234567", listOf(candidate, alternative)))
        }
    }

    @Test fun primaryMatchRejectsExplicitlyDifferentCustomer() {
        assertEquals(RecordingMatchResult.NotFound,
            RecordingMatchPolicy.match(call, listOf(candidate), "0987654321"))
    }

    @Test fun recordingSizeLimitAppliesToMatchingAndRecovery() {
        val atLimit = candidate.copy(sizeBytes = RecordingMatchPolicy.MAX_RECORDING_BYTES)
        val oversized = atLimit.copy(sizeBytes = atLimit.sizeBytes + 1)
        assertEquals(atLimit, RecordingMatchPolicy.resolveReviewedCall(call, "0901234567", listOf(atLimit)))
        assertEquals(RecordingMatchResult.NeedsReview(RecordingReviewReason.RECORDING_TOO_LARGE),
            RecordingMatchPolicy.match(call, listOf(oversized), "0901234567"))
        assertEquals("recording_too_large",
            RecordingMatchPolicy.reviewDecision(call, "0901234567", listOf(oversized)).reason)
    }
}
