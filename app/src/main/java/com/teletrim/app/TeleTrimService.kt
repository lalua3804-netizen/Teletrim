package com.teletrim.app

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.*
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.Locale

data class ProcessUiState(
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val status: String = "Ready",
    val queueLines: List<String> = emptyList()
)

private data class QueueTask(
    val type: Int, // 0 = Remote Trim/Audio, 1 = Save Cached Video, 2 = Save Cached Photo
    val title: String,
    val url: String = "",
    val isTrim: Boolean = true,
    val method: Int = 0,
    val format: String = "mp4",
    val startStr: String = "00:00:00",
    val endStr: String = "00:00:30",
    val localPath: String = "",
    val bitmap: Bitmap? = null
)

class TeleTrimService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val taskQueue = ArrayDeque<QueueTask>()
    private var workerJob: Job? = null
    private var currentTempFile: File? = null
    private var activeTaskTitle = ""

    @Volatile
    private var isCancelled = false

    companion object {
        const val ACTION_START = "com.teletrim.app.START"
        const val ACTION_SAVE_CACHED_VIDEO = "com.teletrim.app.SAVE_VIDEO"
        const val ACTION_SAVE_CACHED_PHOTO = "com.teletrim.app.SAVE_PHOTO"
        const val ACTION_CANCEL = "com.teletrim.app.CANCEL"

        const val EXTRA_URL = "extra_url"
        const val EXTRA_IS_TRIM = "extra_is_trim"
        const val EXTRA_METHOD = "extra_method"
        const val EXTRA_FORMAT = "extra_format"
        const val EXTRA_START = "extra_start"
        const val EXTRA_END = "extra_end"
        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_FILE_NAME = "extra_file_name"

        private const val PROG_CH = "teletrim_bg_progress"
        private const val DONE_CH = "teletrim_bg_done"
        private const val NOTIF_PROG = 101
        private const val NOTIF_DONE = 102

        val uiState = MutableStateFlow(ProcessUiState())

        @Volatile
        var pendingPhotoBitmap: Bitmap? = null

        fun clearAppCache(context: Context) {
            try {
                pendingPhotoBitmap?.let { if (!it.isRecycled) it.recycle() }
                pendingPhotoBitmap = null
                context.cacheDir.listFiles()?.forEach { file ->
                    if (file.name != "teletrim_sound1.wav") {
                        file.deleteRecursively()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val isTrim = intent.getBooleanExtra(EXTRA_IS_TRIM, true)
                val format = intent.getStringExtra(EXTRA_FORMAT) ?: "mp4"
                val startStr = intent.getStringExtra(EXTRA_START) ?: "00:00:00"
                val endStr = intent.getStringExtra(EXTRA_END) ?: "00:00:30"
                val title = if (isTrim) "Trim ($startStr→$endStr).$format" else "Full Audio.$format"

                enqueueTask(
                    QueueTask(
                        type = 0,
                        title = title,
                        url = url,
                        isTrim = isTrim,
                        method = intent.getIntExtra(EXTRA_METHOD, 0),
                        format = format,
                        startStr = startStr,
                        endStr = endStr
                    )
                )
            }

            ACTION_SAVE_CACHED_VIDEO -> {
                val path = intent.getStringExtra(EXTRA_FILE_PATH) ?: return START_NOT_STICKY
                val name = intent.getStringExtra(EXTRA_FILE_NAME) ?: "Clip_${System.currentTimeMillis()}.mp4"
                enqueueTask(QueueTask(type = 1, title = name, localPath = path))
            }

            ACTION_SAVE_CACHED_PHOTO -> {
                val name = intent.getStringExtra(EXTRA_FILE_NAME) ?: "Shot_${System.currentTimeMillis()}.jpg"
                val bmp = pendingPhotoBitmap
                pendingPhotoBitmap = null
                if (bmp != null) {
                    enqueueTask(QueueTask(type = 2, title = name, bitmap = bmp))
                }
            }

            ACTION_CANCEL -> cancelEverything()
        }
        return START_NOT_STICKY
    }
    private fun enqueueTask(task: QueueTask) {
        synchronized(taskQueue) { taskQueue.addLast(task) }
        if (workerJob?.isActive != true) {
            isCancelled = false
            activeTaskTitle = task.title
            val lines = buildQueueLines(0)
            startForegroundCompat(buildProgressNotif(lines, 0))
            uiState.value = ProcessUiState(true, 0, "Download sharu thai...", lines)
            startQueueWorker()
        } else {
            updateProgress(uiState.value.progress, "Line ma add thayu: ${task.title}")
        }
    }

    private fun buildQueueLines(currentPct: Int): List<String> {
        val lines = ArrayList<String>()
        if (activeTaskTitle.isNotEmpty()) {
            lines.add("1. ▶ $activeTaskTitle ($currentPct%)")
        }
        synchronized(taskQueue) {
            taskQueue.forEachIndexed { idx, t ->
                lines.add("${idx + 2}. ⏳ ${t.title} (Line ma)")
            }
        }
        return lines
    }

    private fun startQueueWorker() {
        workerJob = serviceScope.launch {
            var completed = 0
            var lastSummary = ""

            while (!isCancelled) {
                val next = synchronized(taskQueue) {
                    if (taskQueue.isNotEmpty()) taskQueue.removeFirst() else null
                } ?: break

                activeTaskTitle = next.title
                updateProgress(0, "Chalu chhe: ${next.title}")

                val ok = when (next.type) {
                    0 -> if (next.method == 0) runFFmpegKitSync(next) else runNativeSync(next)
                    1 -> saveCachedVideoSync(next)
                    2 -> saveCachedPhotoSync(next)
                    else -> false
                }

                if (ok) {
                    completed++
                    lastSummary = next.title
                }
            }

            activeTaskTitle = ""
            if (!isCancelled) {
                if (completed > 0) {
                    val msg = if (completed == 1) "$lastSummary save thai!" else "Total $completed files save thai!"
                    uiState.value = ProcessUiState(false, 100, "Complete! $msg", emptyList())
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    showDoneNotification("TeleTrim Complete!", msg)
                    SoundPlayer.playSuccessSound(applicationContext)
                } else {
                    uiState.value = ProcessUiState(false, 0, "Download fail thayu.", emptyList())
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    showDoneNotification("TeleTrim Error", "Download fail thayu.")
                }
                stopSelf()
            }
        }
    }

    private fun saveCachedVideoSync(task: QueueTask): Boolean {
        val src = File(task.localPath)
        if (!src.exists() || src.length() < 1024L) return false
        updateProgress(50, "Saving ${task.title} (0 Data)...")
        val saved = saveFileToDownloads(src, task.title, "video/mp4")
        src.delete()
        if (saved) updateProgress(100, "Saved: ${task.title}")
        return saved
    }

    private fun saveCachedPhotoSync(task: QueueTask): Boolean {
        val bmp = task.bitmap ?: return false
        updateProgress(50, "Saving ${task.title} (0 Data)...")
        val saved = saveBitmapToDownloads(bmp, task.title)
        if (!bmp.isRecycled) bmp.recycle()
        if (saved) updateProgress(100, "Saved: ${task.title}")
        return saved
    }
    private suspend fun runFFmpegKitSync(task: QueueTask): Boolean {
        val fileName = "${if (task.isTrim) "Trim" else "Audio"}_${System.currentTimeMillis()}.${task.format}"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        val startSec = parseTimeToSec(task.startStr)
        val endSec = parseTimeToSec(task.endStr)
        val durSec = (endSec - startSec).coerceAtLeast(1.0)

        val cmd = if (task.isTrim) {
            val fast = if (task.format == "mp4") "-movflags +faststart" else ""
            "-y -ss $startSec -i \"${task.url}\" -t $durSec -c copy -avoid_negative_ts make_zero $fast \"${outFile.absolutePath}\""
        } else {
            when (task.format) {
                "m4a" -> "-y -i \"${task.url}\" -vn -c:a copy \"${outFile.absolutePath}\""
                "opus" -> "-y -i \"${task.url}\" -vn -c:a libopus -b:a 64k \"${outFile.absolutePath}\""
                else -> "-y -i \"${task.url}\" -vn -c:a libmp3lame -b:a 128k \"${outFile.absolutePath}\""
            }
        }

        val done = CompletableDeferred<Boolean>()
        FFmpegKit.executeAsync(cmd, { session ->
            done.complete(ReturnCode.isSuccess(session.returnCode))
        }, {}, { stats ->
            if (!isCancelled && task.isTrim) {
                val pct = (((stats.time / 1000.0) / durSec) * 100).toInt().coerceIn(0, 99)
                updateProgress(pct, "FFmpegKit: $pct%")
            }
        })

        val ok = done.await()
        if (isCancelled || !ok || !outFile.exists() || outFile.length() < 1024L) {
            outFile.delete()
            return false
        }
        val saved = saveFileToDownloads(outFile, fileName, mimeFor(fileName))
        outFile.delete()
        return saved
    }

    private fun runNativeSync(task: QueueTask): Boolean {
        val fileName = "${if (task.isTrim) "NativeTrim" else "NativeAudio"}_${System.currentTimeMillis()}.${task.format}"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        return try {
            extractor.setDataSource(task.url, emptyMap())
            val localMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = localMuxer
            val trackMap = HashMap<Int, Int>()
            var totalUs = 0L

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                val isAudio = mime.startsWith("audio/")
                val isVideo = mime.startsWith("video/")
                if ((task.isTrim && (isVideo || isAudio)) || (!task.isTrim && isAudio)) {
                    extractor.selectTrack(i)
                    trackMap[i] = localMuxer.addTrack(fmt)
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        totalUs = maxOf(totalUs, fmt.getLong(MediaFormat.KEY_DURATION))
                    }
                }
            }
            if (trackMap.isEmpty()) throw IOException("No tracks")

            val startUs = if (task.isTrim) (parseTimeToSec(task.startStr) * 1_000_000).toLong() else 0L
            val endUs = if (task.isTrim) (parseTimeToSec(task.endStr) * 1_000_000).toLong() else Long.MAX_VALUE
            val durUs = if (task.isTrim) (endUs - startUs).coerceAtLeast(1L) else totalUs.coerceAtLeast(1L)

            if (task.isTrim && startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            localMuxer.start()
            started = true

            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            var baseUs = -1L
            var lastUi = 0L

            while (!isCancelled) {
                val idx = extractor.sampleTrackIndex
                if (idx < 0) break
                val st = extractor.sampleTime
                if (task.isTrim && st > endUs) break
                val sz = extractor.readSampleData(buf, 0)
                if (sz < 0) break
                if (baseUs < 0) baseUs = st
                info.offset = 0
                info.size = sz
                info.presentationTimeUs = (st - baseUs).coerceAtLeast(0L)
                info.flags = extractor.sampleFlags
                trackMap[idx]?.let { localMuxer.writeSampleData(it, buf, info) }

                val now = System.currentTimeMillis()
                if (now - lastUi > 400) {
                    lastUi = now
                    val pct = (((st - baseUs) * 100) / durUs).toInt().coerceIn(0, 99)
                    updateProgress(pct, "Android Native: $pct%")
                }
                extractor.advance()
            }

            if (started) { localMuxer.stop(); started = false }
            localMuxer.release()
            extractor.release()

            if (isCancelled || !outFile.exists() || outFile.length() < 1024L) {
                outFile.delete()
                return false
            }
            val saved = saveFileToDownloads(outFile, fileName, mimeFor(fileName))
            outFile.delete()
            saved
        } catch (_: Exception) {
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            outFile.delete()
            false
        }
    }
    private fun saveFileToDownloads(src: File, name: String, mime: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var uri: Uri? = null
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                true
            } catch (_: Exception) {
                uri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
                false
            }
        } else {
            return try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                src.copyTo(File(dir, name), overwrite = true)
                true
            } catch (_: Exception) { false }
        }
    }

    private fun saveBitmapToDownloads(bmp: Bitmap, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var uri: Uri? = null
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                true
            } catch (_: Exception) {
                uri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
                false
            }
        } else {
            return try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                FileOutputStream(File(dir, name)).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 95, out) }
                true
            } catch (_: Exception) { false }
        }
    }

    private fun mimeFor(name: String) = when {
        name.endsWith(".mp4") -> "video/mp4"
        name.endsWith(".mkv") -> "video/x-matroska"
        name.endsWith(".mp3") -> "audio/mpeg"
        name.endsWith(".m4a") -> "audio/mp4"
        name.endsWith(".opus") -> "audio/opus"
        else -> "application/octet-stream"
    }

    private fun cancelEverything() {
        isCancelled = true
        synchronized(taskQueue) { taskQueue.clear() }
        activeTaskTitle = ""
        workerJob?.cancel()
        FFmpegKit.cancel()
        currentTempFile?.let { if (it.exists()) it.delete() }
        uiState.value = ProcessUiState(false, 0, "Cancel kari devama aavyu.", emptyList())
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateProgress(pct: Int, statusMsg: String) {
        val lines = buildQueueLines(pct)
        uiState.value = ProcessUiState(true, pct, statusMsg, lines)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_PROG, buildProgressNotif(lines, pct))
    }

    private fun startForegroundCompat(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_PROG, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_PROG, notif)
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(PROG_CH, "TeleTrim Queue", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(DONE_CH, "TeleTrim Done", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
            })
        }
    }

    private fun buildProgressNotif(lines: List<String>, progress: Int): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val style = NotificationCompat.InboxStyle()
        lines.forEach { style.addLine(it) }
        return NotificationCompat.Builder(this, PROG_CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(lines.firstOrNull() ?: "TeleTrim Queue")
            .setContentText(if (lines.size > 1) "Line ma ${lines.size - 1} baki" else "Processing...")
            .setStyle(style)
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, progress == 0)
            .build()
    }

    private fun showDoneNotification(title: String, text: String) {
        val pi = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notif = NotificationCompat.Builder(this, DONE_CH)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setSilent(true)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_DONE, notif)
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

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
