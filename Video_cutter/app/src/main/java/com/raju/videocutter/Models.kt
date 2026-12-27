package com.raju.videocutter

import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.Locale

enum class ProcessMode(val label: String) {
    ONLY_CUT("Only Cut"),
    CUT_COMPRESS("Cut & Compress")
}

enum class JobStatus {
    PENDING,
    DONE,
    FAILED,
    SKIPPED
}

data class FolderConfig(
    val inputDir: String,
    val outputDir: String,
    val dltDir: String
)

data class VideoMeta(
    val file: File,
    val sizeBytes: Long,
    val bitrateBps: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long
) {
    val sizeLabel: String
        get() = formatBytes(sizeBytes)

    val bitrateKbps: Long
        get() = bitrateBps / 1000L

    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width}x${height}" else "Unknown"

    val durationSec: Long
        get() = maxOf(1L, durationMs / 1000L)
}

data class VideoJob(
    val id: String,
    val inputPath: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val startMs: Long,
    val endMs: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val bitrateBps: Long,
    val mode: ProcessMode,
    val outputDir: String,
    val status: JobStatus = JobStatus.PENDING,
    val note: String = ""
)

data class ProcessingUiState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val currentFileName: String = "",
    val currentMode: ProcessMode? = null,
    val currentDetail: String = "",
    val currentPercent: Int = 0,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val pendingCount: Int = 0,
    val finishedAll: Boolean = false,
    val logs: List<String> = emptyList()
)

object ProcessingStateHolder {
    val state = MutableStateFlow(ProcessingUiState())
}

fun formatBytes(bytes: Long): String {
    val gb = 1024.0 * 1024.0 * 1024.0
    val mb = 1024.0 * 1024.0
    return if (bytes >= gb) {
        String.format(Locale.US, "%.2f GB", bytes / gb)
    } else {
        String.format(Locale.US, "%.2f MB", bytes / mb)
    }
}

fun splitHhMmSs(totalSeconds: Long): Triple<String, String, String> {
    val clamped = totalSeconds.coerceAtLeast(0L)
    val h = clamped / 3600L
    val m = (clamped % 3600L) / 60L
    val s = clamped % 60L
    return Triple(
        String.format(Locale.US, "%02d", h),
        String.format(Locale.US, "%02d", m),
        String.format(Locale.US, "%02d", s)
    )
}

fun formatClock(totalSeconds: Long): String {
    val (h, m, s) = splitHhMmSs(totalSeconds)
    return "$h:$m:$s"
}

fun parseHhMmSsStrict(hStr: String, mStr: String, sStr: String): Long? {
    val h = hStr.trim().ifEmpty { "0" }.toLongOrNull() ?: return null
    val m = mStr.trim().ifEmpty { "0" }.toLongOrNull() ?: return null
    val s = sStr.trim().ifEmpty { "0" }.toLongOrNull() ?: return null
    if (h < 0L || m < 0L || s < 0L || m >= 60L || s >= 60L) return null
    return h * 3600L + m * 60L + s
}

/**
 * Resolution rule for Cut & Compress:
 * - Landscape (>1280x720): downscale preserving aspect ratio to fit inside 1280x720.
 * - Portrait (>720x1280): downscale preserving aspect ratio to fit inside 720x1280.
 * - Already <= 720p target: keep original resolution (rounded to even pixels for H.264).
 */
fun computeTargetResolution(width: Int, height: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 1280 to 720
    fun even(v: Int): Int = ((v / 2) * 2).coerceAtLeast(16)

    val isLandscape = width >= height
    val maxW = if (isLandscape) 1280 else 720
    val maxH = if (isLandscape) 720 else 1280

    return if (width > maxW || height > maxH) {
        val scale = minOf(maxW.toDouble() / width.toDouble(), maxH.toDouble() / height.toDouble())
        even((width * scale).toInt()) to even((height * scale).toInt())
    } else {
        even(width) to even(height)
    }
}
