package com.nhakhoaquangninh.telesales

import android.content.Context
import com.nhakhoaquangninh.telesales.data.local.room.CleanupCall
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.nhakhoaquangninh.telesales.core.FileLogger
import com.nhakhoaquangninh.telesales.data.local.room.TelesalesDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DailyCallCleanupWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            ServiceLocator.init(applicationContext)
            val startOfTodayMillis = DailyCallCleanupPolicy.startOfCurrentDayMillis()
            withContext(Dispatchers.IO) {
                val database = TelesalesDatabase.getDatabase(applicationContext)
                database.runInTransaction {
                    val dao = database.callRecordDao()
                    val candidates = dao.cleanupCandidates(startOfTodayMillis)
                    if (candidates.isNotEmpty()) {
                        val ids = deletableCalls(candidates, dao.cleanupWaiting())
                        ids.chunked(400).forEach(dao::deleteBatch)
                    }
                    database.failedCallDao().deleteBefore(startOfTodayMillis)
                }
            }
            DailyCallCleanupScheduler.markCompleted(applicationContext)
            applicationContext.sendBroadcast(
                android.content.Intent(REFRESH_RECORDINGS_ACTION).setPackage(applicationContext.packageName)
            )
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            FileLogger.logException(
                applicationContext,
                "DAILY_CALL_CLEANUP_FAILED",
                "Không thể dọn dữ liệu cuộc gọi ngày cũ: ${error.message}",
                error
            )
            Result.retry()
        } finally {
            DailyCallCleanupScheduler.schedule(applicationContext)
        }
    }

    private fun deletableCalls(candidates: List<CleanupCall>, waiting: List<CleanupCall>): List<String> {
        var next = 0
        var latest: CleanupCall? = null
        var runnerUpEnd = Long.MIN_VALUE
        val deletable = mutableListOf<String>()
        for (call in candidates.sortedBy { it.endMillis }) {
            if (call.recordingUri == null) {
                deletable.add(call.id)
                continue
            }
            // Waiting rows are ordered by start. Only the two latest ends matter when excluding this row.
            while (next < waiting.size && waiting[next].startedAtMillis <= call.endMillis + OVERLAP_MARGIN_MS) {
                val other = waiting[next++]
                val previous = latest
                if (previous == null || other.endMillis >= previous.endMillis) {
                    runnerUpEnd = previous?.endMillis ?: Long.MIN_VALUE
                    latest = other
                } else {
                    runnerUpEnd = maxOf(runnerUpEnd, other.endMillis)
                }
            }
            val furthestOtherEnd = latest?.takeIf { it.id != call.id }?.endMillis ?: runnerUpEnd
            if (furthestOtherEnd < call.startedAtMillis - OVERLAP_MARGIN_MS) deletable.add(call.id)
        }
        return deletable
    }

    companion object {
        private const val OVERLAP_MARGIN_MS = 90_000L
        const val REFRESH_RECORDINGS_ACTION = "com.nhakhoaquangninh.telesales.REFRESH_RECORDINGS"
    }
}
