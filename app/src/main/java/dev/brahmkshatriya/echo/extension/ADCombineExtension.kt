package dev.brahmkshatriya.echo.extension

import android.annotation.SuppressLint
import android.app.Application

@Suppress("unused")
class ADCombineExtension : CombineExtension() {
    @SuppressLint("PrivateApi")
    private fun getApplication(): Application = Class.forName("android.app.ActivityThread")
        .getMethod("currentApplication").invoke(null) as Application

    protected override suspend fun copyDiagnosticReport(report: String): Boolean {
        val context = runCatching { getApplication() }.getOrNull() ?: return false
        return DiagnosticReportAndroid.copy(context, report)
    }
    protected override suspend fun exportDiagnosticReport(report: String): String? {
        val context = runCatching { getApplication() }.getOrNull() ?: return null
        return DiagnosticReportAndroid.export(context, report)
    }
}
