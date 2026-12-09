package dev.brahmkshatriya.echo.extension

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

internal object DiagnosticReportAndroid {
    suspend fun copy(context: Context, report: String): Boolean = suspendCoroutine { continuation ->
        val task = Runnable {
            val result = runCatching {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@runCatching false
                clipboard.setPrimaryClip(ClipData.newPlainText("Combine Diagnostic Report", report))
                true
            }.getOrDefault(false)
            continuation.resume(result)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run()
        else if (!Handler(Looper.getMainLooper()).post(task)) continuation.resume(false)
    }
    suspend fun export(context: Context, report: String): String? = suspendCoroutine { continuation ->
        if (Build.VERSION.SDK_INT < 29) {
            continuation.resume(null)
            return@suspendCoroutine
        }
        try {
            Thread({ continuation.resume(runCatching { save(context, report) }.getOrNull()) }, "combine-diagnostic-export").start()
        } catch (_: Exception) {
            continuation.resume(null)
        }
    }
    @android.annotation.TargetApi(29)
    private fun save(context: Context, report: String): String? {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val filename = "Combine-Diagnostic-$timestamp-${UUID.randomUUID().toString().take(8)}.txt"
        val folder = "${Environment.DIRECTORY_DOWNLOADS}/Combine-Diagnostics"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            val output = resolver.openOutputStream(uri, "w") ?: error("Output unavailable")
            output.use { it.write(report.toByteArray(Charsets.UTF_8)) }
            val published = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            if (published != 1) error("Export not published")
            return "$folder/$filename"
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
    }
}
