package com.teletrim.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var rgMode: RadioGroup
    private lateinit var rbTrim: RadioButton
    private lateinit var layoutTrimTimes: LinearLayout
    private lateinit var etStart: EditText
    private lateinit var etEnd: EditText
    private lateinit var spinnerMethod: Spinner
    private lateinit var layoutServerBox: LinearLayout
    private lateinit var etServerUrl: EditText
    private lateinit var btnCheckInfo: Button
    private lateinit var tvEstimate: TextView
    private lateinit var spinnerFormat: Spinner
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var activeJob: Job? = null
    private var currentServerJobId: String? = null
    private var currentPartFile: File? = null
    private var isCancelledByUser = false

    private var videoDurationSec = 0.0
    private var videoSizeBytes = 0L

    private val methods = listOf(
        "Hugging Face Server (Resumable)",
        "FFmpegKit (-c copy Zero Lag)",
        "Android Native (MediaExtractor + Muxer)"
    )

    companion object {
        private const val CHANNEL_ID = "teletrim_progress_channel"
        private const val NOTIF_ID = 101
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        createNotificationChannel()
        requestNotificationPermission()

        etUrl = findViewById(R.id.etUrl)
        rgMode = findViewById(R.id.rgMode)
        rbTrim = findViewById(R.id.rbTrim)
        layoutTrimTimes = findViewById(R.id.layoutTrimTimes)
        etStart = findViewById(R.id.etStart)
        etEnd = findViewById(R.id.etEnd)
        spinnerMethod = findViewById(R.id.spinnerMethod)
        layoutServerBox = findViewById(R.id.layoutServerBox)
        etServerUrl = findViewById(R.id.etServerUrl)
        btnCheckInfo = findViewById(R.id.btnCheckInfo)
        tvEstimate = findViewById(R.id.tvEstimate)
        spinnerFormat = findViewById(R.id.spinnerFormat)
        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        val prefs = getSharedPreferences("TeleTrimPrefs", Context.MODE_PRIVATE)
        etServerUrl.setText(prefs.getString("server_url", ""))

        spinnerMethod.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, methods)
        spinnerMethod.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                layoutServerBox.visibility = if (pos == 0) View.VISIBLE else View.GONE
                updateFormatSpinner()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            val isTrim = checkedId == R.id.rbTrim
            layoutTrimTimes.visibility = if (isTrim) View.VISIBLE else View.GONE
            updateFormatSpinner()
        }

        updateFormatSpinner()

        btnCheckInfo.setOnClickListener { checkVideoInfo() }
        btnStart.setOnClickListener { startProcess() }
        btnCancel.setOnClickListener { cancelProcess() }
    }

    private fun updateFormatSpinner() {
        val isTrim = rbTrim.isChecked
        val methodIdx = spinnerMethod.selectedItemPosition
        val formats = when {
            methodIdx == 2 && isTrim -> listOf("mp4")
            methodIdx == 2 && !isTrim -> listOf("m4a")
            isTrim -> listOf("mp4", "mkv")
            else -> listOf("m4a", "mp3", "opus")
        }
        spinnerFormat.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, formats)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 200)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TeleTrim Progress",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun showNotification(title: String, text: String, progress: Int = -1, ongoing: Boolean = false) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)

        if (progress in 0..100) {
            builder.setProgress(100, progress, false)
        } else if (!ongoing) {
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
            builder.setProgress(0, 0, false)
        }
        nm.notify(NOTIF_ID, builder.build())
    }
    private fun getCleanServerUrl(): String {
        val url = etServerUrl.text.toString().trim().trimEnd('/')
        if (url.isNotEmpty()) {
            getSharedPreferences("TeleTrimPrefs", Context.MODE_PRIVATE)
                .edit().putString("server_url", url).apply()
        }
        return url
    }

    private fun checkVideoInfo() {
        val server = getCleanServerUrl()
        val videoUrl = etUrl.text.toString().trim()
        if (server.isEmpty() || videoUrl.isEmpty()) {
            tvEstimate.text = "Pehla Server URL ane Video Link nakho."
            return
        }
        tvEstimate.text = "Check thai rahyu chhe..."
        scope.launch(Dispatchers.IO) {
            try {
                val body = JSONObject().put("url", videoUrl).toString()
                    .toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url("$server/info").post(body).build()
                client.newCall(req).execute().use { resp ->
                    val obj = JSONObject(resp.body?.string() ?: "{}")
                    videoDurationSec = obj.optDouble("duration_sec", 0.0)
                    videoSizeBytes = obj.optLong("size_bytes", 0L)
                }
                withContext(Dispatchers.Main) {
                    val trimDur = (parseTimeToSec(etEnd.text.toString()) - parseTimeToSec(etStart.text.toString())).coerceAtLeast(1.0)
                    val estTrim = if (videoDurationSec > 0 && videoSizeBytes > 0) ((trimDur / videoDurationSec) * videoSizeBytes).toLong() else 0L
                    val estAudio = (videoDurationSec * 16_000).toLong()
                    tvEstimate.text = "Original: ${formatSize(videoSizeBytes)} | Trim: ~${formatSize(estTrim)} | Audio: ~${formatSize(estAudio)}"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { tvEstimate.text = "Server response nathi aavyo: ${e.message}" }
            }
        }
    }

    private fun startProcess() {
        val videoUrl = etUrl.text.toString().trim()
        val isTrim = rbTrim.isChecked
        val methodIdx = spinnerMethod.selectedItemPosition
        val format = spinnerFormat.selectedItem.toString()
        val startStr = etStart.text.toString().trim().ifEmpty { "00:00" }
        val endStr = etEnd.text.toString().trim().ifEmpty { "00:30" }

        if (videoUrl.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        if (isTrim && parseTimeToSec(endStr) <= parseTimeToSec(startStr)) {
            tvStatus.text = "End time, Start time karta vadhare hovo joiye."
            return
        }

        isCancelledByUser = false
        setRunningUI(true)
        progressBar.progress = 0

        when (methodIdx) {
            0 -> runHuggingFaceMethod(videoUrl, isTrim, format, startStr, endStr)
            1 -> runFFmpegKitMethod(videoUrl, isTrim, format, startStr, endStr)
            2 -> runNativeExtractorMethod(videoUrl, isTrim, format, startStr, endStr)
        }
    }
    // ==================== METHOD 1: HUGGING FACE SERVER ====================
    private fun runHuggingFaceMethod(url: String, isTrim: Boolean, format: String, startStr: String, endStr: String) {
        val server = getCleanServerUrl()
        if (server.isEmpty()) {
            tvStatus.text = "Hugging Face Server URL nakho athva biji method pasand karo."
            setRunningUI(false)
            return
        }
        tvStatus.text = "Server ne request mokali rahya chhiye..."
        showNotification("TeleTrim (Server)", "Server par process sharu thai...", 0, true)

        activeJob = scope.launch(Dispatchers.IO) {
            try {
                val payload = JSONObject().apply {
                    put("url", url)
                    put("mode", if (isTrim) "trim" else "audio")
                    put("format", format)
                    put("start_time", startStr)
                    put("end_time", endStr)
                }
                val startReq = Request.Builder().url("$server/start")
                    .post(payload.toString().toRequestBody("application/json".toMediaType())).build()

                val jobId = client.newCall(startReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Server Error: ${resp.code}")
                    JSONObject(resp.body?.string() ?: "{}").getString("job_id")
                }
                currentServerJobId = jobId

                var readyName = ""
                var readySize = 0L
                var dlPath = ""

                while (!isCancelledByUser) {
                    try {
                        val stObj = client.newCall(Request.Builder().url("$server/status/$jobId").get().build()).execute().use {
                            JSONObject(it.body?.string() ?: "{}")
                        }
                        val status = stObj.optString("status")
                        val prog = stObj.optInt("progress", 0)
                        withContext(Dispatchers.Main) {
                            progressBar.progress = prog
                            tvStatus.text = "Server Processing: $prog%"
                            showNotification("TeleTrim (Server)", "Processing: $prog%", prog, true)
                        }
                        if (status == "ready") {
                            readyName = stObj.optString("file_name", "output.$format")
                            readySize = stObj.optLong("file_size", 0L)
                            dlPath = stObj.optString("download_path", "/download/$jobId")
                            break
                        } else if (status == "error") {
                            throw IOException(stObj.optString("error"))
                        }
                    } catch (_: IOException) {
                        if (isCancelledByUser) return@launch
                        withContext(Dispatchers.Main) {
                            tvStatus.text = "Data bandh chhe... Server par kaam chalu chhe."
                        }
                    }
                    delay(2500)
                }
                if (!isCancelledByUser) {
                    downloadWithResumePriority("$server$dlPath", readyName, readySize)
                }
            } catch (e: Exception) {
                if (!isCancelledByUser) finishWithError("Server Error: ${e.message}")
            }
        }
    }

    private suspend fun downloadWithResumePriority(downloadUrl: String, fileName: String, expectedSize: Long) {
        val partFile = File(cacheDir, "$fileName.part")
        currentPartFile = partFile
        if (partFile.exists()) partFile.delete()

        var isCompleted = false
        var totalBytes = expectedSize

        while (!isCancelledByUser && !isCompleted) {
            val downloadedSoFar = if (partFile.exists()) partFile.length() else 0L
            if (totalBytes > 0 && downloadedSoFar >= totalBytes) {
                isCompleted = true
                break
            }
            try {
                val reqBuilder = Request.Builder().url(downloadUrl)
                reqBuilder.addHeader("Range", "bytes=$downloadedSoFar-")
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    if (code == 416) { isCompleted = true; return@use }
                    if (code != 200 && code != 206) throw IOException("HTTP $code")
                    val body = resp.body ?: throw IOException("Empty body")
                    val contentLen = body.contentLength()
                    val appendMode = (code == 206 && downloadedSoFar > 0)
                    if (code == 206 && totalBytes <= 0 && contentLen > 0) totalBytes = downloadedSoFar + contentLen
                    else if (code == 200 && contentLen > 0) totalBytes = contentLen

                    var currentBytes = if (appendMode) downloadedSoFar else 0L
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            val buf = ByteArray(64 * 1024)
                            var r: Int
                            var lastUi = 0L
                            while (input.read(buf).also { r = it } != -1) {
                                if (isCancelledByUser) return
                                output.write(buf, 0, r)
                                currentBytes += r
                                val now = System.currentTimeMillis()
                                if (now - lastUi > 350) {
                                    lastUi = now
                                    val pct = if (totalBytes > 0) ((currentBytes * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
                                    withContext(Dispatchers.Main) {
                                        progressBar.progress = pct
                                        val msg = "Downloading: $pct% (${formatSize(currentBytes)} / ${formatSize(totalBytes)})"
                                        tvStatus.text = msg
                                        showNotification("TeleTrim Download", msg, pct, true)
                                    }
                                }
                            }
                        }
                    }
                    if (totalBytes <= 0 || partFile.length() >= totalBytes) isCompleted = true
                }
            } catch (_: IOException) {
                if (isCancelledByUser) return
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Download Pause (Data Bandh)... Data ON karta resume thashe."
                    showNotification("TeleTrim Paused", "Mobile data ON thaya pachi resume thashe", -1, true)
                }
                delay(3000)
            }
        }
        if (isCompleted && !isCancelledByUser) {
            val saved = saveToDownloads(partFile, fileName)
            partFile.delete()
            finishWithSuccess(saved, fileName, totalBytes)
        }
    }
    // ==================== METHOD 2: FFMPEGKIT (-c copy ZERO LAG) ====================
    private fun runFFmpegKitMethod(url: String, isTrim: Boolean, format: String, startStr: String, endStr: String) {
        val fileName = "${if (isTrim) "Trim" else "Audio"}_${System.currentTimeMillis()}.$format"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentPartFile = outFile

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
                else -> "-y -i \"$url\" -vn -c:a aac -b:a 128k \"${outFile.absolutePath}\""
            }
        }

        tvStatus.text = "FFmpegKit (-c copy) chalu chhe..."
        showNotification("TeleTrim (FFmpegKit)", "Processing chalu chhe...", 0, true)

        FFmpegKit.executeAsync(cmd, { session ->
            val rc = session.returnCode
            scope.launch(Dispatchers.IO) {
                if (isCancelledByUser) {
                    outFile.delete()
                    return@launch
                }
                if (ReturnCode.isSuccess(rc) && outFile.exists()) {
                    val size = outFile.length()
                    val saved = saveToDownloads(outFile, fileName)
                    outFile.delete()
                    finishWithSuccess(saved, fileName, size)
                } else {
                    outFile.delete()
                    finishWithError("FFmpegKit Error. Biji method try karo.")
                }
            }
        }, {}, { stats ->
            if (!isCancelledByUser && isTrim) {
                val curSec = stats.time / 1000.0
                val pct = ((curSec / durSec) * 100).toInt().coerceIn(0, 99)
                scope.launch(Dispatchers.Main) {
                    progressBar.progress = pct
                    tvStatus.text = "FFmpegKit Trim: $pct%"
                    showNotification("TeleTrim (FFmpegKit)", "Trimming: $pct%", pct, true)
                }
            }
        })
    }

    // ==================== METHOD 3: ANDROID NATIVE (MediaExtractor + MediaMuxer) ====================
    private fun runNativeExtractorMethod(url: String, isTrim: Boolean, format: String, startStr: String, endStr: String) {
        val fileName = "${if (isTrim) "NativeTrim" else "NativeAudio"}_${System.currentTimeMillis()}.$format"
        val outFile = File(cacheDir, fileName)
        if (outFile.exists()) outFile.delete()
        currentPartFile = outFile

        tvStatus.text = "Android Native Engine chalu chhe..."
        showNotification("TeleTrim (Native)", "Processing chalu chhe...", 0, true)

        activeJob = scope.launch(Dispatchers.IO) {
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

                while (!isCancelledByUser) {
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
                        withContext(Dispatchers.Main) {
                            progressBar.progress = pct
                            tvStatus.text = "Android Native: $pct%"
                            showNotification("TeleTrim (Native)", "Processing: $pct%", pct, true)
                        }
                    }
                    extractor.advance()
                }

                localMuxer.stop()
                localMuxer.release()
                muxer = null
                extractor.release()

                if (isCancelledByUser) {
                    outFile.delete()
                    return@launch
                }

                val finalSize = outFile.length()
                val saved = saveToDownloads(outFile, fileName)
                outFile.delete()
                finishWithSuccess(saved, fileName, finalSize)

            } catch (e: Exception) {
                try { muxer?.release() } catch (_: Exception) {}
                try { extractor.release() } catch (_: Exception) {}
                outFile.delete()
                if (!isCancelledByUser) finishWithError("Native Error: ${e.message}")
            }
        }
    }
    private suspend fun finishWithSuccess(saved: Boolean, fileName: String, sizeBytes: Long) {
        withContext(Dispatchers.Main) {
            progressBar.progress = 100
            val msg = if (saved) "Complete! Downloads ma save thai:\n$fileName (${formatSize(sizeBytes)})"
            else "File save karva ma error aavi."
            tvStatus.text = msg
            showNotification("TeleTrim Complete", fileName, -1, false)
            setRunningUI(false)
        }
    }

    private suspend fun finishWithError(errorMsg: String) {
        withContext(Dispatchers.Main) {
            tvStatus.text = errorMsg
            showNotification("TeleTrim Error", errorMsg, -1, false)
            setRunningUI(false)
        }
    }

    private fun cancelProcess() {
        isCancelledByUser = true
        activeJob?.cancel()
        FFmpegKit.cancel()

        val jobId = currentServerJobId
        val server = getCleanServerUrl()
        if (!jobId.isNullOrEmpty() && server.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url("$server/cancel/$jobId")
                        .post("".toRequestBody("text/plain".toMediaType())).build()
                    client.newCall(req).execute().close()
                } catch (_: Exception) {}
            }
        }

        currentPartFile?.let { if (it.exists()) it.delete() }
        currentServerJobId = null
        progressBar.progress = 0
        tvStatus.text = "Process Cancel kari devama aavyu."
        showNotification("TeleTrim Cancelled", "Download cancel thayu.", -1, false)
        setRunningUI(false)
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

    private fun setRunningUI(running: Boolean) {
        btnStart.isEnabled = !running
        btnCheckInfo.isEnabled = !running
        btnCancel.isEnabled = running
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
        scope.cancel()
    }
}
