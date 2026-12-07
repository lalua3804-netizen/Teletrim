package com.teletrim.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.Locale

data class ProcessUiState(
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val status: String = "Ready"
)

private data class TrimTask(
    val url: String,
    val isTrim: Boolean,
    val method: Int,
    val format: String,
    val startStr: String,
    val endStr: String
)

class TeleTrimService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val taskQueue = ArrayDeque<TrimTask>()
    private var workerJob: Job? = null
    private var currentTempFile: File? = null

    @Volatile
    private var isCancelled = false

    companion object {
        const val ACTION_START = "com.teletrim.app.START"
        const val ACTION_CANCEL = "com.teletrim.app.CANCEL"

        const val EXTRA_URL = "extra_url"
        const val EXTRA_IS_TRIM = "extra_is_trim"
        const val EXTRA_METHOD = "extra_method"
        const val EXTRA_FORMAT = "extra_format"
        const val EXTRA_START = "extra_start"
        const val EXTRA_END = "extra_end"

        private const val PROGRESS_CHANNEL_ID = "teletrim_bg_progress"
        private const val DONE_CHANNEL_ID = "teletrim_bg_done"
        private const val NOTIF_ID_PROGRESS = 101
        private const val NOTIF_ID_DONE = 102

        val uiState = MutableStateFlow(ProcessUiState())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val task = TrimTask(
                    url = intent.getStringExtra(EXTRA_URL) ?: "",
                    isTrim = intent.getBooleanExtra(EXTRA_IS_TRIM, true),
                    method = intent.getIntExtra(EXTRA_METHOD, 0),
                    format = intent.getStringExtra(EXTRA_FORMAT) ?: "mp4",
                    startStr = intent.getStringExtra(EXTRA_START) ?: "00:00:00",
                    endStr = intent.getStringExtra(EXTRA_END) ?: "00:00:30"
                )
                if (task.url.isEmpty()) return START_NOT_STICKY

                synchronized(taskQueue) {
                    taskQueue.addLast(task)
                }

                if (workerJob?.isActive != true) {
                    isCancelled = false
                    startForegroundCompat(buildProgressNotif("Download sharu thai...", 0))
                    startQueueWorker()
                } else {
                    val waiting = synchronized(taskQueue) { taskQueue.size }
                    updateProgress(uiState.value.progress, "Line ma add thayu (Baki: $waiting)")
                }
            }

            ACTION_CANCEL -> {
                cancelEverything()
            }
        }
        return START_NOT_STICKY
    }

    private fun startQueueWorker() {
        workerJob = serviceScope.launch {
            var completedCount = 0
            var lastFileName = ""
            var lastSize = 0L

            while (!isCancelled) {
                val nextTask = synchronized(taskQueue) {
                    if (taskQueue.isNotEmpty()) taskQueue.removeFirst() else null
                } ?: break

                val remaining = synchronized(taskQueue) { taskQueue.size }
                val queueTag = if (remaining > 0) " (Line ma: $remaining)" else ""

                val result = if (nextTask.method == 0) {
                    runFFmpegKitSync(nextTask, queueTag)
                } else {
                    runNativeExtractorSync(nextTask, queueTag)
                }

                if (result != null) {
                    completedCount++
                    lastFileName = result.first
                    lastSize = result.second
                }
            }

            if (!isCancelled) {
                if (completedCount > 0) {
                    val summary = if (completedCount == 1) {
                        "$lastFileName (${formatSize(lastSize)})"
                    } else {
                        "Total $completedCount files Downloads ma save thai!"
                    }
                    uiState.value = ProcessUiState(false, 100, "Complete!\n$summary")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    showDoneNotification("TeleTrim Complete!", summary)
                    SoundPlayer.playSuccessSound(applicationContext)
                } else {
                    uiState.value = ProcessUiState(false, 0, "Download fail thayu. Link athva method check karo.")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    showDoneNotification("TeleTrim Error", "Download fail thayu.")
                }
                stopSelf()
            }
        }
    }

    // ==================== METHOD 1: FFMPEGKIT (SEQUENTIAL) ====================
    private suspend fun runFFmpegKitSync(task: TrimTask, queueTag: String): Pair<String, Long>? {
        val fileName = "${if (task.isTrim) "Trim" else "Audio"}_${System.currentTimeMillis()}.${task.format}"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        val startSec = parseTimeToSec(task.startStr)
        val endSec = parseTimeToSec(task.endStr)
        val durSec = (endSec - startSec).coerceAtLeast(1.0)

        val cmd = if (task.isTrim) {
            val fastStart = if (task.format == "mp4") "-movflags +faststart" else ""
            "-y -ss $startSec -i \"${task.url}\" -t $durSec -c copy -avoid_negative_ts make_zero $fastStart \"${outFile.absolutePath}\""
        } else {
            when (task.format) {
                "m4a" -> "-y -i \"${task.url}\" -vn -c:a copy \"${outFile.absolutePath}\""
                "opus" -> "-y -i \"${task.url}\" -vn -c:a libopus -b:a 64k \"${outFile.absolutePath}\""
                else -> "-y -i \"${task.url}\" -vn -c:a libmp3lame -b:a 128k \"${outFile.absolutePath}\""
            }
        }

        updateProgress(0, "FFmpegKit chalu chhe...$queueTag")

        val doneSignal = CompletableDeferred<Boolean>()
        FFmpegKit.executeAsync(cmd, { session ->
            doneSignal.complete(ReturnCode.isSuccess(session.returnCode))
        }, {}, { stats ->
            if (!isCancelled && task.isTrim) {
                val curSec = stats.time / 1000.0
                val pct = ((curSec / durSec) * 100).toInt().coerceIn(0, 99)
                updateProgress(pct, "FFmpegKit: $pct%$queueTag")
            }
        })

        val success = doneSignal.await()
        if (isCancelled || !success || !outFile.exists() || outFile.length() < 1024L) {
            outFile.delete()
            return null
        }

        val size = outFile.length()
        val saved = saveToDownloadsSafely(outFile, fileName)
        outFile.delete()
        return if (saved) Pair(fileName, size) else null
    }

    // ==================== METHOD 2: ANDROID NATIVE (SEQUENTIAL) ====================
    private fun runNativeExtractorSync(task: TrimTask, queueTag: String): Pair<String, Long>? {
        val fileName = "${if (task.isTrim) "NativeTrim" else "NativeAudio"}_${System.currentTimeMillis()}.${task.format}"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        updateProgress(0, "Android Native chalu chhe...$queueTag")

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            extractor.setDataSource(task.url, emptyMap())
            val localMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = localMuxer

            val trackMap = HashMap<Int, Int>()
            var totalDurationUs = 0L

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                val isAudio = mime.startsWith("audio/")
                val isVideo = mime.startsWith("video/")

                if ((task.isTrim && (isVideo || isAudio)) || (!task.isTrim && isAudio)) {
                    extractor.selectTrack(i)
                    trackMap[i] = localMuxer.addTrack(fmt)
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        totalDurationUs = maxOf(totalDurationUs, fmt.getLong(MediaFormat.KEY_DURATION))
                    }
                }
            }

            if (trackMap.isEmpty()) throw IOException("Track malya nathi.")

            val startUs = if (task.isTrim) (parseTimeToSec(task.startStr) * 1_000_000).toLong() else 0L
            val endUs = if (task.isTrim) (parseTimeToSec(task.endStr) * 1_000_000).toLong() else Long.MAX_VALUE
            val targetDurUs = if (task.isTrim) (endUs - startUs).coerceAtLeast(1L) else totalDurationUs.coerceAtLeast(1L)

            if (task.isTrim && startUs > 0) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            localMuxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(512 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var baseTimeUs = -1L
            var lastUi = 0L

            while (!isCancelled) {
                val trackIndex = extractor.sampleTrackIndex
                if (trackIndex < 0) break

                val sampleTime = extractor.sampleTime
                if (task.isTrim && sampleTime > endUs) break

                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break

                if (baseTimeUs < 0) baseTimeUs = sampleTime
                bufferInfo.offset = 0
                bufferInfo.size = size
                bufferInfo.presentationTimeUs = (sampleTime - baseTimeUs).coerceAtLeast(0L)
                bufferInfo.flags = extractor.sampleFlags

                trackMap[trackIndex]?.let { muxIdx ->
                    localMuxer.writeSampleData(muxIdx, buffer, bufferInfo)
                }

                val now = System.currentTimeMillis()
                if (now - lastUi > 400) {
                    lastUi = now
                    val pct = (((sampleTime - baseTimeUs) * 100) / targetDurUs).toInt().coerceIn(0, 99)
                    updateProgress(pct, "Android Native: $pct%$queueTag")
                }
                extractor.advance()
            }

            if (muxerStarted) {
                localMuxer.stop()
                muxerStarted = false
            }
            localMuxer.release()
            muxer = null
            extractor.release()

            if (isCancelled || !outFile.exists() || outFile.length() < 1024L) {
                outFile.delete()
                return null
            }

            val finalSize = outFile.length()
            val saved = saveToDownloadsSafely(outFile, fileName)
            outFile.delete()
            if (saved) Pair(fileName, finalSize) else null
        } catch (_: Exception) {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            outFile.delete()
            null
        }
    }

    // ==================== SAFE DOWNLOAD SAVE (NO CORRUPT LOCK) ====================
    private fun saveToDownloadsSafely(sourceFile: File, fileName: String): Boolean {
        val mime = when {
            fileName.endsWith(".mp4") -> "video/mp4"
            fileName.endsWith(".mkv") -> "video/x-matroska"
            fileName.endsWith(".mp3") -> "audio/mpeg"
            fileName.endsWith(".m4a") -> "audio/mp4"
            fileName.endsWith(".opus") -> "audio/opus"
            else -> "application/octet-stream"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var insertedUri: Uri? = null
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                insertedUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false

                contentResolver.openOutputStream(insertedUri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                } ?: throw IOException("OutputStream null")

                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(insertedUri, values, null, null)
                true
            } catch (_: Exception) {
                insertedUri?.let {
                    try { contentResolver.delete(it, null, null) } catch (_: Exception) {}
                }
                false
            }
        } else {
            return try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                sourceFile.copyTo(File(dir, fileName), overwrite = true)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun cancelEverything() {
        isCancelled = true
        synchronized(taskQueue) { taskQueue.clear() }
        workerJob?.cancel()
        FFmpegKit.cancel()
        currentTempFile?.let { if (it.exists()) it.delete() }
        uiState.value = ProcessUiState(false, 0, "Badha downloads Cancel kari devama aavya.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        showDoneNotification("TeleTrim Cancelled", "Process cancel thayu.")
        stopSelf()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID_PROGRESS, notification)
        }
    }

    private fun updateProgress(pct: Int, msg: String) {
        uiState.value = ProcessUiState(true, pct, msg)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_PROGRESS, buildProgressNotif(msg, pct))
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val progChannel = NotificationChannel(
                PROGRESS_CHANNEL_ID, "TeleTrim Background Progress", NotificationManager.IMPORTANCE_LOW
            )
            val doneChannel = NotificationChannel(
                DONE_CHANNEL_ID, "TeleTrim Complete Alerts", NotificationManager.IMPORTANCE_HIGH
            ).apply { setSound(null, null) }
            nm.createNotificationChannel(progChannel)
            nm.createNotificationChannel(doneChannel)
        }
    }

    private fun buildProgressNotif(text: String, progress: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, PROGRESS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("TeleTrim Background")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, progress == 0)
            .build()
    }

    private fun showDoneNotification(title: String, text: String) {
        val openIntent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, DONE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setSilent(true)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_DONE, notif)
    }

    private fun parseTimeToSec(input: String): Double {
        val parts = input.trim().split(":").mapNotNull { it.toDoubleOrNull() }
        return when (parts.size) {
            1 -> parts[0]
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0.0
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format(Locale.US, "%.2f GB", mb / 1024.0)
        else String.format(Locale.US, "%.1f MB", mb)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
