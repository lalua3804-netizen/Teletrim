package com.teletrim.app

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.*
import java.util.ArrayDeque
import java.util.Locale

data class ProcessUiState(
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val status: String = "Ready",
    val queueLines: List<String> = emptyList()
)

private data class QueueTask(
    val type: Int, // 0 = FFmpegKit Trim/Audio, 1 = Save Cached Video, 2 = Save Cached Photo
    val title: String,
    val url: String = "",
    val isTrim: Boolean = true,
    val isMkv: Boolean = false,
    val audioIdx: Int = 0,
    val audioCodec: String = "aac",
    val startStr: String = "00:00:00",
    val endStr: String = "00:01:00",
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
        const val EXTRA_IS_MKV = "extra_is_mkv"
        const val EXTRA_AUDIO_IDX = "extra_audio_idx"
        const val EXTRA_AUDIO_CODEC = "extra_audio_codec"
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
                val isMkv = intent.getBooleanExtra(EXTRA_IS_MKV, false)
                val audioIdx = intent.getIntExtra(EXTRA_AUDIO_IDX, 0)
                val audioCodec = intent.getStringExtra(EXTRA_AUDIO_CODEC) ?: "aac"
                val startStr = intent.getStringExtra(EXTRA_START) ?: "00:00:00"
                val endStr = intent.getStringExtra(EXTRA_END) ?: "00:01:00"
                val ext = if (isTrim) (if (isMkv) "mkv" else "mp4") else audioExt(audioCodec)
                val title = if (isTrim) "Trim ($startStr→$endStr).$ext" else "Full Audio.$ext"

                enqueueTask(
                    QueueTask(
                        type = 0,
                        title = title,
                        url = url,
                        isTrim = isTrim,
                        isMkv = isMkv,
                        audioIdx = audioIdx,
                        audioCodec = audioCodec,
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
                if (bmp != null) enqueueTask(QueueTask(type = 2, title = name, bitmap = bmp))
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
        if (activeTaskTitle.isNotEmpty()) lines.add("1. ▶ $activeTaskTitle ($currentPct%)")
        synchronized(taskQueue) {
            taskQueue.forEachIndexed { idx, t -> lines.add("${idx + 2}. ⏳ ${t.title} (Line ma)") }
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
                    0 -> runFFmpegKitZeroLag(next)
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
                    uiState.value = ProcessUiState(false, 0, "Download fail thayu. Link check karo.", emptyList())
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    showDoneNotification("TeleTrim Error", "Download fail thayu.")
                }
                stopSelf()
            }
        }
    }

    private suspend fun runFFmpegKitZeroLag(task: QueueTask): Boolean {
        val ext = if (task.isTrim) (if (task.isMkv) "mkv" else "mp4") else audioExt(task.audioCodec)
        val fileName = "${if (task.isTrim) "Trim" else "Audio"}_${System.currentTimeMillis()}.$ext"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentTempFile = outFile

        val startSec = parseTimeToSec(task.startStr)
        val endSec = parseTimeToSec(task.endStr)
        val durSec = (endSec - startSec).coerceAtLeast(1.0)
        val aIdx = task.audioIdx.coerceAtLeast(0)

        val cmd = if (task.isTrim) {
            val fast = if (ext == "mp4") "-movflags +faststart" else ""
            "-y -ss $startSec -i \"${task.url}\" -t $durSec -map 0:v:0 -map 0:a:$aIdx? -c copy -avoid_negative_ts make_zero $fast \"${outFile.absolutePath}\""
        } else {
            val copyOk = task.audioCodec.lowercase(Locale.US) in listOf("aac", "mp3", "opus")
            val codecArg = if (copyOk) "-c:a copy" else "-c:a aac -b:a 128k"
            "-y -i \"${task.url}\" -vn -map 0:a:$aIdx $codecArg \"${outFile.absolutePath}\""
        }

        val done = CompletableDeferred<Boolean>()
        FFmpegKit.executeAsync(cmd, { session ->
            done.complete(ReturnCode.isSuccess(session.returnCode))
        }, {}, { stats ->
            if (!isCancelled && task.isTrim) {
                val pct = (((stats.time / 1000.0) / durSec) * 100).toInt().coerceIn(0, 99)
                updateProgress(pct, "Zero Lag: $pct%")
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

    private fun saveCachedVideoSync(task: QueueTask): Boolean {
        val src = File(task.localPath)
        if (!src.exists() || src.length() < 1024L) return false
        updateProgress(50, "Saving ${task.title} (0 Data)...")
        val saved = saveFileToDownloads(src, task.title, mimeFor(task.title))
        src.delete()
        return saved
    }

    private fun saveCachedPhotoSync(task: QueueTask): Boolean {
        val bmp = task.bitmap ?: return false
        updateProgress(50, "Saving ${task.title} (0 Data)...")
        val saved = saveBitmapToDownloads(bmp, task.title)
        if (!bmp.isRecycled) bmp.recycle()
        return saved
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
                contentResolver.openOutputStream(uri)?.use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 95, out) }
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

    private fun audioExt(codec: String) = when (codec.lowercase(Locale.US)) {
        "mp3" -> "mp3"
        "opus" -> "opus"
        else -> "m4a"
    }

    private fun mimeFor(name: String) = when {
        name.endsWith(".mkv") -> "video/x-matroska"
        name.endsWith(".mp4") -> "video/mp4"
        name.endsWith(".mp3") -> "audio/mpeg"
        name.endsWith(".opus") -> "audio/opus"
        name.endsWith(".m4a") -> "audio/mp4"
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
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_PROG, buildProgressNotif(lines, pct))
    }

    private fun startForegroundCompat(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_PROG, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(NOTIF_PROG, notif)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(PROG_CH, "TeleTrim Queue", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(DONE_CH, "TeleTrim Done", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        }
    }

    private fun buildProgressNotif(lines: List<String>, progress: Int): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val style = NotificationCompat.InboxStyle().also { s -> lines.forEach { s.addLine(it) } }
        return NotificationCompat.Builder(this, PROG_CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(lines.firstOrNull() ?: "TeleTrim Queue")
            .setContentText(if (lines.size > 1) "Line ma ${lines.size - 1} baki" else "Processing...")
            .setStyle(style).setContentIntent(pi).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, progress, progress == 0).build()
    }

    private fun showDoneNotification(title: String, text: String) {
        val pi = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notif = NotificationCompat.Builder(this, DONE_CH)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(text).setContentIntent(pi).setAutoCancel(true).setSilent(true).build()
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
