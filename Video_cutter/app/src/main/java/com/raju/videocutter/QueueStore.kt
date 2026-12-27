package com.raju.videocutter

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

object QueueStore {
    private const val PREFS_NAME = "video_cutter_prefs"
    private const val KEY_INPUT_DIR = "input_dir"
    private const val KEY_OUTPUT_DIR = "output_dir"
    private const val KEY_DLT_DIR = "dlt_dir"
    private const val KEY_LOCKED_MODE = "locked_mode"
    private const val QUEUE_FILE_NAME = "pending_jobs.json"

    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "m4v", "ts", "webm", "3gp")
    private val lock = Any()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun queueFile(context: Context) =
        File(context.applicationContext.filesDir, QUEUE_FILE_NAME)

    fun loadFolders(context: Context): FolderConfig {
        val p = prefs(context)
        val root = Environment.getExternalStorageDirectory().absolutePath
        return FolderConfig(
            inputDir = p.getString(KEY_INPUT_DIR, "$root/Download") ?: "$root/Download",
            outputDir = p.getString(KEY_OUTPUT_DIR, "$root/Movies/Video_cutter_out") ?: "$root/Movies/Video_cutter_out",
            dltDir = p.getString(KEY_DLT_DIR, "$root/Movies/Video_cutter_dlt") ?: "$root/Movies/Video_cutter_dlt"
        )
    }

    fun saveFolders(context: Context, config: FolderConfig) {
        prefs(context).edit()
            .putString(KEY_INPUT_DIR, config.inputDir.trim())
            .putString(KEY_OUTPUT_DIR, config.outputDir.trim())
            .putString(KEY_DLT_DIR, config.dltDir.trim())
            .apply()
    }

    fun getLockedMode(context: Context): ProcessMode? {
        val raw = prefs(context).getString(KEY_LOCKED_MODE, "") ?: ""
        return runCatching { if (raw.isBlank()) null else ProcessMode.valueOf(raw) }.getOrNull()
    }

    fun setLockedMode(context: Context, mode: ProcessMode?) {
        prefs(context).edit()
            .putString(KEY_LOCKED_MODE, mode?.name ?: "")
            .apply()
    }

    fun loadJobs(context: Context): List<VideoJob> = synchronized(lock) {
        val file = queueFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        VideoJob(
                            id = o.getString("id"),
                            inputPath = o.getString("inputPath"),
                            fileName = o.getString("fileName"),
                            fileSizeBytes = o.optLong("fileSizeBytes", 0L),
                            startMs = o.optLong("startMs", 0L),
                            endMs = o.optLong("endMs", 0L),
                            durationMs = o.optLong("durationMs", 0L),
                            width = o.optInt("width", 0),
                            height = o.optInt("height", 0),
                            bitrateBps = o.optLong("bitrateBps", 0L),
                            mode = runCatching { ProcessMode.valueOf(o.getString("mode")) }
                                .getOrDefault(ProcessMode.CUT_COMPRESS),
                            outputDir = o.getString("outputDir"),
                            status = runCatching { JobStatus.valueOf(o.getString("status")) }
                                .getOrDefault(JobStatus.PENDING),
                            note = o.optString("note", "")
                        )
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    fun saveJobs(context: Context, jobs: List<VideoJob>) = synchronized(lock) {
        val sorted = jobs.sortedByDescending { it.fileSizeBytes }
        val arr = JSONArray()
        for (j in sorted) {
            val o = JSONObject().apply {
                put("id", j.id)
                put("inputPath", j.inputPath)
                put("fileName", j.fileName)
                put("fileSizeBytes", j.fileSizeBytes)
                put("startMs", j.startMs)
                put("endMs", j.endMs)
                put("durationMs", j.durationMs)
                put("width", j.width)
                put("height", j.height)
                put("bitrateBps", j.bitrateBps)
                put("mode", j.mode.name)
                put("outputDir", j.outputDir)
                put("status", j.status.name)
                put("note", j.note)
            }
            arr.put(o)
        }
        val target = queueFile(context)
        val tmp = File(target.parentFile, "$QUEUE_FILE_NAME.tmp")
        tmp.writeText(arr.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(arr.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun enqueueJob(context: Context, job: VideoJob) = synchronized(lock) {
        val existing = loadJobs(context).filterNot { it.inputPath == job.inputPath }
        saveJobs(context, existing + job)
    }

    fun updateJobStatus(context: Context, jobId: String, status: JobStatus, note: String = "") = synchronized(lock) {
        val updated = loadJobs(context).map {
            if (it.id == jobId) it.copy(status = status, note = note) else it
        }
        saveJobs(context, updated)
    }

    fun pendingJobsLargestFirst(context: Context): List<VideoJob> = synchronized(lock) {
        loadJobs(context)
            .filter { it.status == JobStatus.PENDING }
            .sortedByDescending { it.fileSizeBytes }
    }

    fun counts(context: Context): Triple<Int, Int, Int> = synchronized(lock) {
        val all = loadJobs(context)
        val pending = all.count { it.status == JobStatus.PENDING }
        val done = all.count { it.status == JobStatus.DONE }
        Triple(pending, done, all.size)
    }

    fun clearAll(context: Context) = synchronized(lock) {
        saveJobs(context, emptyList())
    }

    fun listReviewVideosLargestFirst(context: Context, inputDir: File): List<File> {
        val queuedPaths = loadJobs(context)
            .filter { it.status == JobStatus.PENDING || it.status == JobStatus.DONE }
            .map { it.inputPath }
            .toSet()

        return inputDir.listFiles()
            ?.filter { f ->
                f.isFile &&
                    !f.name.startsWith(".tmp_") &&
                    f.extension.lowercase() in VIDEO_EXTENSIONS &&
                    f.absolutePath !in queuedPaths
            }
            ?.sortedByDescending { it.length() }
            .orEmpty()
    }

    fun readVideoMeta(file: File): VideoMeta {
        val size = file.length()
        val retriever = MediaMetadataRetriever()
        var width = 0
        var height = 0
        var durationMs = 0L
        var bitrateBps = 0L
        try {
            retriever.setDataSource(file.absolutePath)
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) {
                val tmp = width
                width = height
                height = tmp
            }
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            if (bitrateBps <= 0L && durationMs > 0L) {
                bitrateBps = (size * 8000L) / durationMs
            }
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }
        return VideoMeta(
            file = file,
            sizeBytes = size,
            bitrateBps = bitrateBps,
            width = width,
            height = height,
            durationMs = durationMs
        )
    }

    fun freeOutputFile(dir: File, baseName: String, ext: String = "mp4"): File {
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Cannot create folder: ${dir.absolutePath}")
        }
        val cleanBase = baseName.ifBlank { "video" }
        val cleanExt = ext.trimStart('.').ifBlank { "mp4" }
        var index = 0
        while (true) {
            val candidateName = if (index == 0) "$cleanBase.$cleanExt" else "$cleanBase ($index).$cleanExt"
            val candidate = File(dir, candidateName)
            if (!candidate.exists()) return candidate
            index++
        }
    }

    fun safeMoveFile(src: File, destDir: File, newName: String = src.name): File {
        if (!src.exists()) throw IOException("Source file missing: ${src.name}")
        if (!destDir.isDirectory && !destDir.mkdirs()) {
            throw IOException("Cannot create folder: ${destDir.absolutePath}")
        }
        val base = newName.substringBeforeLast('.', newName)
        val ext = newName.substringAfterLast('.', "mp4")
        val dest = freeOutputFile(destDir, base, ext)
        if (src.renameTo(dest)) return dest

        // Cross-volume fallback (Internal <-> SD card)
        try {
            src.inputStream().buffered(256 * 1024).use { input ->
                dest.outputStream().buffered(256 * 1024).use { output ->
                    input.copyTo(output, 256 * 1024)
                }
            }
            if (dest.length() != src.length()) {
                throw IOException("Copied size mismatch for ${src.name}")
            }
            if (!src.delete()) {
                throw IOException("Could not remove original after move: ${src.name}")
            }
            return dest
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }
}
