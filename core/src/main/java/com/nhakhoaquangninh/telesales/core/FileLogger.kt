package com.nhakhoaquangninh.telesales.core

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Tiện ích ghi log chẩn đoán sự cố vào thư mục Documents của ứng dụng:
 * Android/data/<applicationId>/files/Documents/telesales_upload_error_log.txt
 */
object FileLogger {
    val diagnosticSessionId: String = java.util.UUID.randomUUID().toString()

    /** One-line diagnostic values; never use for credentials or raw server bodies. */
    fun safeDiagnostic(value: String?): String = value.orEmpty()
        .replace(Regex("[\\r\\n\\t]"), "_")
        .replace(Regex("\\+?\\d{7,}")) { maskPhone(it.value) }
        .take(180).ifEmpty { "unknown" }

    private fun redactPhoneTokens(message: String): String =
        message.replace(Regex("(?<![\\d])\\+?\\d{10,13}(?![\\d])")) { match ->
            val digits = match.value.removePrefix("+")
            if (digits.startsWith("0") || digits.startsWith("84")) maskPhone(match.value) else match.value
        }
    private const val TAG = "FileLogger"
    private val localLogExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "telesales-local-log").apply { isDaemon = true }
    }
    private const val FILE_NAME = "telesales_upload_error_log.txt"
    private const val MAX_LOG_SIZE_BYTES = 10L * 1024L * 1024L // Giới hạn 10MB (~20.000 cuộc gọi)

    /**
     * Tiện ích che giấu số điện thoại (VD: 0912***678)
     */
    fun maskPhone(phone: String?): String {
        if (phone == null || phone.length < 7) return phone ?: "null"
        val start = phone.substring(0, 4)
        val end = phone.substring(phone.length - 3)
        return "$start***$end"
    }

    /**
     * Tiện ích che giấu URI/Path
     */
    fun maskUri(uri: String?): String {
        if (uri == null) return "null"
        val lastSlash = uri.lastIndexOf("/")
        if (lastSlash != -1 && lastSlash < uri.length - 1) {
            return ".../" + uri.substring(lastSlash + 1)
        }
        return uri
    }

    /**
     * Lấy con trỏ File tới tệp log chẩn đoán cục bộ.
     */
    fun getLogFile(context: Context): File? {
        val dir = context.applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: return null
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    /**
     * Đọc toàn bộ nội dung tệp log để hiển thị trực tiếp lên giao diện.
     */
    fun readLogContent(context: Context): String {
        return try {
            val file = getLogFile(context) ?: return "Không tìm thấy thư mục lưu tệp log."
            if (!file.exists() || file.length() == 0L) {
                "Chưa có bản ghi lỗi hoặc hoạt động nào."
            } else {
                val text = file.readText()
                if (text.length > 200_000) {
                    "... [Đã ẩn các bản ghi cũ hơn để tối ưu hiển thị, hãy bấm 'Chia sẻ file' để nhận toàn bộ file 10MB] ...\n\n" + text.takeLast(
                        200_000
                    )
                } else {
                    text
                }
            }
        } catch (e: Exception) {
            "Lỗi khi đọc tệp log: ${e.message}"
        }
    }

    /**
     * Xóa sạch nội dung tệp log chẩn đoán.
     */
    fun clearLog(context: Context): Boolean {
        return try {
            val file = getLogFile(context) ?: return false
            if (file.exists()) file.delete() else true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Ghi log thông thường vào file cục bộ.
     */
    @Synchronized
    fun log(context: Context, tag: String, message: String) {
        appendLocalEntry(context.applicationContext, tag, message, System.currentTimeMillis())
    }

    /** Ghi Logcat và file cục bộ trên luồng nền. */
    fun logLocal(context: Context, tag: String, message: String) {
        val appContext = context.applicationContext
        val timestampMillis = System.currentTimeMillis()
        Log.d(tag, redactPhoneTokens(message))
        try {
            // Location callbacks run on main; disk writes must not delay call processing.
            localLogExecutor.execute { appendLocalEntry(appContext, tag, message, timestampMillis) }
        } catch (_: RuntimeException) {
            Log.e(TAG, "Không thể lên lịch ghi file log cục bộ")
        }
    }

    @Synchronized
    private fun appendLocalEntry(context: Context, tag: String, message: String, timestampMillis: Long) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestampMillis))
        // Also redact phone tokens inside Kotlin data-class dumps and recording filenames.
        val redacted = redactPhoneTokens(message)
        val entry = "[$timestamp] [$tag] schema=2 session=$diagnosticSessionId $redacted\n----------------------------------------\n"
        try {
            val dir =
                context.applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, FILE_NAME)
                // Nếu file quá giới hạn 10MB, giữ lại nửa gần nhất
                if (file.exists() && file.length() > MAX_LOG_SIZE_BYTES) {
                    val lines = file.readLines()
                    if (lines.size > 200) {
                        file.writeText(lines.takeLast(lines.size / 2).joinToString("\n") + "\n")
                    }
                }

                file.appendText(entry)
            }
            Log.d(TAG, "Đã ghi log vào file: $entry")
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi khi ghi file log: ${e.message}")
        }

    }

    /**
     * Ghi nhận Exception kèm stack trace vào file cục bộ.
     */
    @Synchronized
    fun logException(context: Context, tag: String, message: String, throwable: Throwable) {
        val stackTrace = Log.getStackTraceString(throwable)
        log(context, tag, "$message\nStackTrace:\n$stackTrace")
    }

    /**
     * Ghi nhận lỗi phi ngoại lệ (Non-Fatal issue như HTTP 401, 500, lỗi Metadata, lỗi File) vào file cục bộ.
     */
    @Synchronized
    fun logNonFatalError(
        context: Context,
        tag: String,
        message: String,
        customKeys: Map<String, Any?> = emptyMap()
    ) {
        val details = customKeys.entries.joinToString(" ") { (key, value) -> "$key=$value" }
        log(context, tag, if (details.isEmpty()) message else "$message $details")
    }
}
