package com.raju.videocutter

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
class VideoProcessor(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var activeTransformer: Transformer? = null

    @Volatile
    private var activeProgressRunnable: Runnable? = null

    fun resetCancel() {
        cancelFlag.set(false)
    }

    @OptIn(UnstableApi::class)
    fun cancelCurrent() {
        cancelFlag.set(true)
        mainHandler.post {
            activeProgressRunnable?.let { mainHandler.removeCallbacks(it) }
            activeProgressRunnable = null
            runCatching { activeTransformer?.cancel() }
            activeTransformer = null
        }
    }

    fun isCancelled(): Boolean = cancelFlag.get()

    /**
     * Processes a single job safely:
     * 1. Writes output to a hidden temp file (.tmp_*) inside outputDir.
     * 2. Verifies finished temp file exists and is non-empty.
     * 3. Atomically promotes temp file to its final name in outputDir.
     * 4. ONLY AFTER verified completion deletes the original input file.
     * 5. On pause/cancel/error: deletes temp file and leaves original untouched.
     */
    suspend fun processJob(
        job: VideoJob,
        onDetail: (String) -> Unit,
        onProgress: (Int) -> Unit
    ): File {
        val inputFile = File(job.inputPath)
        if (!inputFile.exists()) {
            throw IOException("Input file not found")
        }

        val outDir = File(job.outputDir)
        if (!outDir.isDirectory && !outDir.mkdirs()) {
            throw IOException("Cannot create output folder: ${outDir.absolutePath}")
        }

        val tmpFile = File(outDir, ".tmp_${job.id}.mp4")
        if (tmpFile.exists()) tmpFile.delete()

        val safeStartMs = job.startMs.coerceAtLeast(0L)
        val safeEndMs = when {
            job.durationMs > 0L && job.endMs > 0L -> job.endMs.coerceAtMost(job.durationMs)
            job.endMs > 0L -> job.endMs
            else -> job.durationMs
        }

        try {
            if (job.mode == ProcessMode.ONLY_CUT) {
                onDetail("Fast stream cut (keeps original bitrate)")
                val fastSucceeded = try {
                    fastStreamCut(inputFile, tmpFile, safeStartMs, safeEndMs, onProgress)
                    true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    if (tmpFile.exists()) tmpFile.delete()
                    false
                }

                if (!fastSucceeded) {
                    if (isCancelled()) throw CancellationException("Paused by user")
                    onDetail("Fallback trim (keeps original bitrate)")
                    runTransformerOnlyCut(inputFile, tmpFile, safeStartMs, safeEndMs, onProgress)
                }
            } else {
                val (targetW, targetH) = computeTargetResolution(job.width, job.height)
                // Audio is AAC ~128 kbps; capping video at 1050 kbps keeps total strictly < 1250 kbps
                val maxVideoBps = 1_050_000
                val sourceVideoEstimate = if (job.bitrateBps > 200_000L) {
                    (job.bitrateBps - 128_000L).toInt().coerceAtLeast(300_000)
                } else {
                    maxVideoBps
                }
                val targetVideoBps = minOf(maxVideoBps, sourceVideoEstimate)
                val resAction = if (targetW == job.width && targetH == job.height) {
                    "Keeping ${targetW}x${targetH}"
                } else {
                    "Resizing ${job.width}x${job.height} -> ${targetW}x${targetH}"
                }
                onDetail("$resAction • target ${targetVideoBps / 1000}k video (<1250k total)")
                runTransformerCutAndCompress(
                    inputFile = inputFile,
                    tmpFile = tmpFile,
                    startMs = safeStartMs,
                    endMs = safeEndMs,
                    targetWidth = targetW,
                    targetHeight = targetH,
                    targetVideoBps = targetVideoBps,
                    onProgress = onProgress
                )
            }

            if (isCancelled()) {
                throw CancellationException("Paused by user")
            }

            if (!tmpFile.exists() || tmpFile.length() <= 1024L) {
                throw IOException("Output file was empty or incomplete")
            }

            val baseName = inputFile.nameWithoutExtension
            val finalFile = QueueStore.freeOutputFile(outDir, baseName, "mp4")
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                if (finalFile.length() != tmpFile.length()) {
                    finalFile.delete()
                    throw IOException("Failed to finalize output file")
                }
                tmpFile.delete()
            }

            if (!finalFile.exists() || finalFile.length() <= 1024L) {
                throw IOException("Final output verification failed")
            }

            // Delete original ONLY after the finished output is verified on disk
            if (inputFile.canonicalPath != finalFile.canonicalPath) {
                inputFile.delete()
            }

            onProgress(100)
            return finalFile
        } catch (e: Exception) {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            throw e
        }
    }

    /**
     * Zero-reencode stream copy cut using native MediaExtractor + MediaMuxer.
     * Preserves exact original bitrate, resolution, and orientation.
     */
    private fun fastStreamCut(
        inputFile: File,
        outputFile: File,
        startMs: Long,
        endMs: Long,
        onProgress: (Int) -> Unit
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var samplesWritten = 0L

        try {
            extractor.setDataSource(inputFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) throw IOException("No media tracks found")

            val outMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMuxer

            val rotation = readRotationDegrees(inputFile)
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                outMuxer.setOrientationHint(rotation)
            }

            val trackMap = HashMap<Int, Int>()
            var maxBufferSize = 2 * 1024 * 1024
            var hasVideo = false

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val muxTrackIndex = outMuxer.addTrack(format)
                    trackMap[i] = muxTrackIndex
                    if (mime.startsWith("video/")) hasVideo = true
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val sz = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (sz > maxBufferSize) maxBufferSize = sz
                    }
                }
            }

            if (trackMap.isEmpty() || !hasVideo) {
                throw IOException("No compatible video track for stream copy")
            }

            val startUs = startMs * 1000L
            val endUs = if (endMs > startMs) endMs * 1000L else Long.MAX_VALUE
            val clipDurationUs = (endUs - startUs).coerceAtLeast(1_000_000L)

            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            outMuxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(maxBufferSize.coerceAtMost(8 * 1024 * 1024))
            val bufferInfo = MediaCodec.BufferInfo()
            var basePtsUs = -1L
            val lastPtsByTrack = HashMap<Int, Long>()
            var lastReportedPercent = -1

            while (true) {
                if (isCancelled()) {
                    throw CancellationException("Paused by user")
                }

                val sampleTrack = extractor.sampleTrackIndex
                if (sampleTrack < 0) break

                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs < 0L) break

                if (endUs != Long.MAX_VALUE && sampleTimeUs > endUs) {
                    break
                }

                val muxTrack = trackMap[sampleTrack]
                if (muxTrack == null) {
                    extractor.advance()
                    continue
                }

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                if (basePtsUs < 0L) {
                    basePtsUs = sampleTimeUs
                }

                var normalizedPts = (sampleTimeUs - basePtsUs).coerceAtLeast(0L)
                val prevPts = lastPtsByTrack[muxTrack]
                if (prevPts != null && normalizedPts <= prevPts) {
                    normalizedPts = prevPts + 1L
                }
                lastPtsByTrack[muxTrack] = normalizedPts

                var muxFlags = 0
                val sampleFlags = extractor.sampleFlags
                if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                    muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                }

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = normalizedPts
                bufferInfo.flags = muxFlags

                outMuxer.writeSampleData(muxTrack, buffer, bufferInfo)
                samplesWritten++

                if (endUs != Long.MAX_VALUE) {
                    val pct = (((sampleTimeUs - startUs).coerceAtLeast(0L) * 100L) / clipDurationUs)
                        .toInt()
                        .coerceIn(0, 99)
                    if (pct != lastReportedPercent) {
                        lastReportedPercent = pct
                        onProgress(pct)
                    }
                }

                extractor.advance()
            }

            if (samplesWritten == 0L) {
                throw IOException("Zero samples written during stream cut")
            }
        } finally {
            if (muxer != null) {
                if (muxerStarted && samplesWritten > 0L) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
            runCatching { extractor.release() }
        }
    }

    private fun readRotationDegrees(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun runTransformerOnlyCut(
        inputFile: File,
        tmpFile: File,
        startMs: Long,
        endMs: Long,
        onProgress: (Int) -> Unit
    ) {
        val mediaItem = buildClippedMediaItem(inputFile, startMs, endMs)
        val editedMediaItem = EditedMediaItem.Builder(mediaItem).build()

        runTransformerExport(
            editedMediaItem = editedMediaItem,
            outputPath = tmpFile.absolutePath,
            configureBuilder = { builder ->
                builder.experimentalSetTrimOptimizationEnabled(true)
            },
            onProgress = onProgress
        )
    }

    @OptIn(UnstableApi::class)
    private suspend fun runTransformerCutAndCompress(
        inputFile: File,
        tmpFile: File,
        startMs: Long,
        endMs: Long,
        targetWidth: Int,
        targetHeight: Int,
        targetVideoBps: Int,
        onProgress: (Int) -> Unit
    ) {
        val mediaItem = buildClippedMediaItem(inputFile, startMs, endMs)

        // Presentation scales >720p down cleanly and preserves <=720p dimensions while ensuring
        // the encoder runs with the requested <1250 kbps combined bitrate budget.
        val presentation = Presentation.createForWidthAndHeight(
            targetWidth,
            targetHeight,
            Presentation.LAYOUT_SCALE_TO_FIT
        )
        val effects = Effects(emptyList(), listOf(presentation))

        val editedMediaItem = EditedMediaItem.Builder(mediaItem)
            .setEffects(effects)
            .build()

        val videoEncoderSettings = VideoEncoderSettings.Builder()
            .setBitrate(targetVideoBps)
            .build()

        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(videoEncoderSettings)
            .setEnableFallback(true)
            .build()

        runTransformerExport(
            editedMediaItem = editedMediaItem,
            outputPath = tmpFile.absolutePath,
            configureBuilder = { builder ->
                builder
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoderFactory)
            },
            onProgress = onProgress
        )
    }

    private fun buildClippedMediaItem(inputFile: File, startMs: Long, endMs: Long): MediaItem {
        val clipBuilder = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs.coerceAtLeast(0L))
        if (endMs > startMs) {
            clipBuilder.setEndPositionMs(endMs)
        }
        return MediaItem.Builder()
            .setUri(Uri.fromFile(inputFile))
            .setClippingConfiguration(clipBuilder.build())
            .build()
    }

    @OptIn(UnstableApi::class)
    private suspend fun runTransformerExport(
        editedMediaItem: EditedMediaItem,
        outputPath: String,
        configureBuilder: (Transformer.Builder) -> Transformer.Builder,
        onProgress: (Int) -> Unit
    ) {
        val deferred = CompletableDeferred<Unit>()
        val progressHolder = ProgressHolder()

        mainHandler.post {
            if (isCancelled()) {
                deferred.completeExceptionally(CancellationException("Paused by user"))
                return@post
            }

            try {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        stopProgressPolling()
                        activeTransformer = null
                        onProgress(100)
                        if (!deferred.isCompleted) deferred.complete(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        stopProgressPolling()
                        activeTransformer = null
                        if (!deferred.isCompleted) {
                            if (isCancelled()) {
                                deferred.completeExceptionally(CancellationException("Paused by user"))
                            } else {
                                deferred.completeExceptionally(exportException)
                            }
                        }
                    }
                }

                val transformer = configureBuilder(Transformer.Builder(context))
                    .addListener(listener)
                    .build()
                activeTransformer = transformer

                val poller = object : Runnable {
                    override fun run() {
                        val t = activeTransformer ?: return
                        if (isCancelled()) {
                            runCatching { t.cancel() }
                            stopProgressPolling()
                            activeTransformer = null
                            if (!deferred.isCompleted) {
                                deferred.completeExceptionally(CancellationException("Paused by user"))
                            }
                            return
                        }
                        val state = t.getProgress(progressHolder)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(progressHolder.progress.coerceIn(0, 99))
                        }
                        mainHandler.postDelayed(this, 350L)
                    }
                }
                activeProgressRunnable = poller
                transformer.start(editedMediaItem, outputPath)
                mainHandler.postDelayed(poller, 350L)
            } catch (e: Exception) {
                stopProgressPolling()
                activeTransformer = null
                if (!deferred.isCompleted) deferred.completeExceptionally(e)
            }
        }

        deferred.await()
    }

    private fun stopProgressPolling() {
        activeProgressRunnable?.let { mainHandler.removeCallbacks(it) }
        activeProgressRunnable = null
    }
}
