package com.nhakhoaquangninh.telesales

import com.nhakhoaquangninh.telesales.data.local.SyncStatusManager
import org.junit.Assert.assertEquals
import org.junit.Test

class UploadRecordingReviewPolicyTest {
    @Test fun batchRetryOfSelectedRecordingCannotReplaceItAfterFileLoss() {
        val selected = SyncStatusManager.USER_SELECTED
        val source = SyncStatusManager.automaticRetrySource(selected, "uri:A", "uri:A")
        assertEquals(selected, source)
        assertEquals(SyncStatusManager.SELECTION_REQUIRED,
            UploadWorkPolicy.recordingReviewReason(source, "recording_missing"))
        org.junit.Assert.assertNull(SyncStatusManager.automaticRetrySource(selected, "uri:A", "uri:B"))
        org.junit.Assert.assertNull(SyncStatusManager.automaticRetrySource(selected, "uri:A", null))
        assertEquals("auto_matched", SyncStatusManager.automaticRetrySource(null, null, "uri:B"))
    }

    @Test fun rejectedManualFileRequiresAnotherSelection() {
        for (reason in listOf("AMBIGUOUS_MATCH", "recording_missing", "recording_too_large")) {
            assertEquals(SyncStatusManager.SELECTION_REQUIRED,
                UploadWorkPolicy.recordingReviewReason(SyncStatusManager.USER_SELECTED, reason))
        }
    }

    @Test fun automaticFileKeepsItsRecoveryReason() {
        for (source in listOf(null, "auto_matched", "auto_resolved")) {
            for (reason in listOf("AMBIGUOUS_MATCH", "recording_missing", "recording_too_large")) {
                assertEquals(reason, UploadWorkPolicy.recordingReviewReason(source, reason))
            }
        }
    }
}
