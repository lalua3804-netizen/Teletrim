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
import java.util.Locale

data class ProcessUiState(
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val status: String = "Ready"
)

class TeleTrimService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var activeJob: Job? = null
    private var currentTempFile: File? = null
    @Volatile
    private var isCancelled = false

    companion object {
        const val ACTION_START = "com.teletrim.app.START"
        const val ACTION_CANCEL = "com.teletrim.app.CANCEL"

        const val EXTRA_URL = "extra_url"
        const val EXTRA_IS_TRIM = "extra_is_trim"
        const val EXTRA_METHOD = "extra_method" // 0 = FFmpegKit, 1 = Native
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
                val url = intent.getStringExtra(EXTRA_URL) ?: ""
                val isTrim = intent.getBooleanExtra(EXTRA_IS_TRIM, true)
                val method = intent.getIntExtra(EXTRA_METHOD, 0)
                val format = intent.getStringExtra(EXTRA_FORMAT) ?: "mp4"
                val startStr = intent.getStringExtra(EXTRA_START) ?: "00:00"
                val endStr = intent.getStringExtra(EXTRA_END) ?: "00:30"

                isCancelled = false
                startForegroundCompat(buildProgressNotif("TeleTrim chalu chhe...", 0))
                uiState.value = ProcessUiState(true, 0, "Background ma process sharu thai...")

                if (method == 0) {
                    runFFmpegKit(url, isTrim, format, startStr, endStr)
                } else {
                    runNativeExtractor(url, isTrim, format, startStr, endStr)
                }
            }

            ACTION_CANCEL -> {
                cancelEverything()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID_PROGRESS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID_PROGRESS, notification)
        }
    }

    // ==================== METHOD 1: FFMPEGKIT (-c copy ZERO LAG) ====================
    private fun runFFmpegKit(url: String, isTrim: Boolean, format: String, startStr: String, endStr: String) {
        val fileName = "${if (isTrim) "Trim" else "Audio"}_${System.currentTimeMillis()}.$format"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        val startSec = parseTimeToSec(startStr)
        val endSec = parseTimeToSec(endStr)
        val durSec = (endSec - startSec).coerceAtLeast(1.0)

        val cmd = if (isTrim) {
            val fastStart = if (format == "mp4") "-movflags +faststart" else ""
            "-y -ss $startSec -i \"$url\" -t $durSec -c copy -avoid_negative_ts make_zero $fastStart \"${outFile.absolutePath}\""
        } else {
            when (format) {
                "m4a" -> "-y -i \"$url\" -vn -c:a copy \"${outFile.absolutePath}\""
                "opus" -> "-y -i \"$url\" -vn -c:a libopus -b:a 64k \"${outFile.absolutePath}\""
                else -> "-y -i \"$url\" -vn -c:a libmp3lame -b:a 128k \"${outFile.absolutePath}\""
            }
        }

        updateProgress(0, "FFmpegKit (-c copy) chalu chhe...")

        FFmpegKit.executeAsync(cmd, { session ->
            val rc = session.returnCode
            serviceScope.launch {
                if (isCancelled) {
                    outFile.delete()
                    return@launch
                }
                if (ReturnCode.isSuccess(rc) && outFile.exists()) {
                    val size = outFile.length()
                    val saved = saveToDownloads(outFile, fileName)
                    outFile.delete()
                    finishSuccess(saved, fileName, size)
                } else {
                    outFile.delete()
                    finishError("FFmpegKit Error. Biji method athva M4A format try karo.")
                }
            }
        }, {}, { stats ->
            if (!isCancelled && isTrim) {
                val curSec = stats.time / 1000.0
                val pct = ((curSec / durSec) * 100).toInt().coerceIn(0, 99)
                updateProgress(pct, "FFmpegKit Trim: $pct%")
            }
        })
    }

    // ==================== METHOD 2: ANDROID NATIVE (MediaExtractor + Muxer) ====================
    private fun runNativeExtractor(url: String, isTrim: Boolean, format: String, startStr: String, endStr: String) {
        val fileName = "${if (isTrim) "NativeTrim" else "NativeAudio"}_${System.currentTimeMillis()}.$format"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        updateProgress(0, "Android Native Engine chalu chhe...")

        activeJob = serviceScope.launch {
            val extractor = MediaExtractor()
            var muxer: MediaMuxer? = null
            try {
                extractor.setDataSource(url, emptyMap())
                val localMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = localMuxer

                val trackMap = HashMap<Int, Int>()
                var totalDurationUs = 0L

                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    val isAudio = mime.startsWith("audio/")
                    val isVideo = mime.startsWith("video/")

                    if ((isTrim && (isVideo || isAudio)) || (!isTrim && isAudio)) {
                        extractor.selectTrack(i)
                        trackMap[i] = localMuxer.addTrack(fmt)
                        if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                            totalDurationUs = maxOf(totalDurationUs, fmt.getLong(MediaFormat.KEY_DURATION))
                        }
                    }
                }

                if (trackMap.isEmpty()) throw IOException("Video/Audio track malya nathi.")

                val startUs = if (isTrim) (parseTimeToSec(startStr) * 1_000_000).toLong() else 0L
                val endUs = if (isTrim) (parseTimeToSec(endStr) * 1_000_000).toLong() else Long.MAX_VALUE
                val targetDurUs = if (isTrim) (endUs - startUs).coerceAtLeast(1L) else totalDurationUs.coerceAtLeast(1L)

                if (isTrim && startUs > 0) {
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }

                localMuxer.start()
                val buffer = ByteBuffer.allocate(1024 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()
                var baseTimeUs = -1L
                var lastUi = 0L

                while (!isCancelled) {
                    val trackIndex = extractor.sampleTrackIndex
                    if (trackIndex < 0) break

                    val sampleTime = extractor.sampleTime
                    if (isTrim && sampleTime > endUs) break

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
                    if (now - lastUi > 350) {
                        lastUi = now
                        val pct = (((sampleTime - baseTimeUs) * 100) / targetDurUs).toInt().coerceIn(0, 99)
                        updateProgress(pct, "Android Native: $pct%")
                    }
                    extractor.advance()
                }

                localMuxer.stop()
                localMuxer.release()
                muxer = null
                extractor.release()

                if (isCancelled) {
                    outFile.delete()
                    return@launch
                }

                val finalSize = outFile.length()
                val saved = saveToDownloads(outFile, fileName)
                outFile.delete()
                finishSuccess(saved, fileName, finalSize)

            } catch (e: Exception) {
                try { muxer?.release() } catch (_: Exception) {}
                try { extractor.release() } catch (_: Exception) {}
                outFile.delete()
                if (!isCancelled) finishError("Native Error: ${e.message}")
            }
        }
    }

    private fun updateProgress(pct: Int, msg: String) {
        uiState.value = ProcessUiState(true, pct, msg)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_PROGRESS, buildProgressNotif(msg, pct))
    }

    private fun finishSuccess(saved: Boolean, fileName: String, sizeBytes: Long) {
        val msg = if (saved) "Complete! Downloads ma save thai:\n$fileName (${formatSize(sizeBytes)})"
        else "File save karva ma error aavi."
        uiState.value = ProcessUiState(false, 100, msg)

        stopForeground(STOP_FOREGROUND_REMOVE)
        showDoneNotification("TeleTrim Complete!", "$fileName (${formatSize(sizeBytes)})")
        if (saved) {
            SoundPlayer.playSuccessSound(applicationContext)
        }
        stopSelf()
    }

    private fun finishError(errMsg: String) {
        uiState.value = ProcessUiState(false, 0, errMsg)
        stopForeground(STOP_FOREGROUND_REMOVE)
        showDoneNotification("TeleTrim Error", errMsg)
        stopSelf()
    }

    private fun cancelEverything() {
        isCancelled = true
        activeJob?.cancel()
        FFmpegKit.cancel()
        currentTempFile?.let { if (it.exists()) it.delete() }
        uiState.value = ProcessUiState(false, 0, "Process Cancel kari devama aavyu.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        showDoneNotification("TeleTrim Cancelled", "Process cancel thayu.")
        stopSelf()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val progChannel = NotificationChannel(
                PROGRESS_CHANNEL_ID,
                "TeleTrim Background Progress",
                NotificationManager.IMPORTANCE_LOW
            )
            val doneChannel = NotificationChannel(
                DONE_CHANNEL_ID,
                "TeleTrim Complete Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setSound(null, null) // Custom Sound 1 play thashe
            }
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

    private fun saveToDownloads(sourceFile: File, fileName: String): Boolean {
        return try {
            val mime = when {
                fileName.endsWith(".mp4") -> "video/mp4"
                fileName.endsWith(".mkv") -> "video/x-matroska"
                fileName.endsWith(".mp3") -> "audio/mpeg"
                fileName.endsWith(".m4a") -> "audio/mp4"
                fileName.endsWith(".opus") -> "audio/opus"
                else -> "application/octet-stream"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                true
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                sourceFile.copyTo(File(downloadsDir, fileName), overwrite = true)
                true
            }
        } catch (e: Exception) {
            false
        }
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
