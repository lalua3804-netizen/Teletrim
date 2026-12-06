package com.teletrim.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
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
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etServerUrl: EditText
    private lateinit var etUrl: EditText
    private lateinit var btnCheckInfo: Button
    private lateinit var tvEstimate: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var rbTrim: RadioButton
    private lateinit var spinnerFormat: Spinner
    private lateinit var layoutTrimTimes: LinearLayout
    private lateinit var etStart: EditText
    private lateinit var etEnd: EditText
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
    private var isCancelledByUser = false
    private var currentPartFile: File? = null

    private var videoDurationSec = 0.0
    private var videoSizeBytes = 0L

    private val videoFormats = listOf("mp4", "mkv")
    private val audioFormats = listOf("mp3", "m4a", "opus")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etServerUrl = findViewById(R.id.etServerUrl)
        etUrl = findViewById(R.id.etUrl)
        btnCheckInfo = findViewById(R.id.btnCheckInfo)
        tvEstimate = findViewById(R.id.tvEstimate)
        rgMode = findViewById(R.id.rgMode)
        rbTrim = findViewById(R.id.rbTrim)
        spinnerFormat = findViewById(R.id.spinnerFormat)
        layoutTrimTimes = findViewById(R.id.layoutTrimTimes)
        etStart = findViewById(R.id.etStart)
        etEnd = findViewById(R.id.etEnd)
        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        val prefs = getSharedPreferences("TeleTrimPrefs", Context.MODE_PRIVATE)
        etServerUrl.setText(prefs.getString("server_url", ""))

        updateFormatSpinner(isTrim = true)

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            val isTrim = checkedId == R.id.rbTrim
            layoutTrimTimes.visibility = if (isTrim) View.VISIBLE else View.GONE
            updateFormatSpinner(isTrim)
            updateEstimateText()
        }

        btnCheckInfo.setOnClickListener { checkVideoInfo() }
        btnStart.setOnClickListener { startProcess() }
        btnCancel.setOnClickListener { cancelProcess() }
    }

    private fun updateFormatSpinner(isTrim: Boolean) {
        val list = if (isTrim) videoFormats else audioFormats
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list)
        spinnerFormat.adapter = adapter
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
            tvEstimate.text = "Pehla Server URL ane Video Link banne nakho."
            return
        }

        tvEstimate.text = "Video ni mahiti check thai rahi chhe..."
        scope.launch(Dispatchers.IO) {
            try {
                val json = JSONObject().put("url", videoUrl).toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url("$server/info").post(body).build()
                client.newCall(req).execute().use { resp ->
                    val resStr = resp.body?.string() ?: "{}"
                    val obj = JSONObject(resStr)
                    videoDurationSec = obj.optDouble("duration_sec", 0.0)
                    videoSizeBytes = obj.optLong("size_bytes", 0L)
                }
                withContext(Dispatchers.Main) { updateEstimateText() }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvEstimate.text = "Info check error: ${e.message}"
                }
            }
        }
    }

    private fun updateEstimateText() {
        if (videoDurationSec <= 0 && videoSizeBytes <= 0) return

        val durStr = formatDuration(videoDurationSec)
        val origSizeStr = formatSize(videoSizeBytes)

        val trimStart = parseTimeToSec(etStart.text.toString())
        val trimEnd = parseTimeToSec(etEnd.text.toString())
        val trimDur = if (trimEnd > trimStart) trimEnd - trimStart else 30.0

        val estTrimBytes = if (videoDurationSec > 0 && videoSizeBytes > 0) {
            ((trimDur / videoDurationSec) * videoSizeBytes).toLong()
        } else 0L

        val estAudioMp3Bytes = (videoDurationSec * 16_000).toLong() // ~128kbps
        val estAudioOpusBytes = (videoDurationSec * 8_000).toLong() // ~64kbps

        tvEstimate.text = buildString {
            append("Original Video: $origSizeStr | Length: $durStr\n")
            if (estTrimBytes > 0) {
                append("Andajit Trim Data (${formatDuration(trimDur)}): ~${formatSize(estTrimBytes)}\n")
            }
            append("Andajit Audio Data: MP3/M4A ~${formatSize(estAudioMp3Bytes)} | OPUS ~${formatSize(estAudioOpusBytes)}")
        }
    }

    private fun startProcess() {
        val server = getCleanServerUrl()
        val videoUrl = etUrl.text.toString().trim()
        val isTrim = rbTrim.isChecked
        val format = spinnerFormat.selectedItem.toString()
        val startStr = etStart.text.toString().trim().ifEmpty { "00:00" }
        val endStr = etEnd.text.toString().trim().ifEmpty { "00:30" }

        if (server.isEmpty() || videoUrl.isEmpty()) {
            tvStatus.text = "Server URL ane Video Link jaruri chhe."
            return
        }
        if (isTrim && parseTimeToSec(endStr) <= parseTimeToSec(startStr)) {
            tvStatus.text = "End time, Start time karta vadhare hovo joiye."
            return
        }

        isCancelledByUser = false
        setRunningUI(true)
        progressBar.progress = 0
        tvStatus.text = "Server ne request mokali rahya chhiye..."

        activeJob = scope.launch(Dispatchers.IO) {
            try {
                val payload = JSONObject().apply {
                    put("url", videoUrl)
                    put("mode", if (isTrim) "trim" else "audio")
                    put("format", format)
                    put("start_time", startStr)
                    put("end_time", endStr)
                }
                val body = payload.toString().toRequestBody("application/json".toMediaType())
                val startReq = Request.Builder().url("$server/start").post(body).build()

                val jobId = client.newCall(startReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Server error: ${resp.code}")
                    JSONObject(resp.body?.string() ?: "{}").getString("job_id")
                }
                currentServerJobId = jobId

                // Step 1: Server Processing Poll (Data bandh hoy to pan wait kare)
                var readyFileName = ""
                var readyFileSize = 0L
                var downloadPath = ""

                while (!isCancelledByUser) {
                    try {
                        val statusReq = Request.Builder().url("$server/status/$jobId").get().build()
                        val stObj = client.newCall(statusReq).execute().use { resp ->
                            JSONObject(resp.body?.string() ?: "{}")
                        }
                        val status = stObj.optString("status")
                        val prog = stObj.optInt("progress", 0)

                        withContext(Dispatchers.Main) {
                            progressBar.progress = prog
                            tvStatus.text = "Server par processing chalu chhe: $prog%\n(Mobile data bandh karo to pan server par ready thai jashe)"
                        }

                        when (status) {
                            "ready" -> {
                                readyFileName = stObj.optString("file_name", "output.$format")
                                readyFileSize = stObj.optLong("file_size", 0L)
                                downloadPath = stObj.optString("download_path", "/download/$jobId")
                                break
                            }
                            "error" -> throw IOException("Server Error: ${stObj.optString("error")}")
                            "cancelled" -> return@launch
                        }
                    } catch (netErr: IOException) {
                        if (isCancelledByUser) return@launch
                        withContext(Dispatchers.Main) {
                            tvStatus.text = "Mobile data bandh chhe... Server par kaam chalu chhe.\nData ON karta j fari connect thashe."
                        }
                    }
                    delay(2500)
                }

                if (isCancelledByUser) return@launch

                // Step 2: Resumable Download (First Priority: Resumable, Fallback: Non-Resumable)
                downloadWithResumePriority("$server$downloadPath", readyFileName, readyFileSize)

            } catch (e: Exception) {
                if (!isCancelledByUser) {
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Error: ${e.message}"
                        setRunningUI(false)
                    }
                }
            }
        }
    }

    private suspend fun downloadWithResumePriority(
        downloadUrl: String,
        fileName: String,
        expectedSize: Long
    ) {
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
                // First priority: Resumable Range header moklo
                val reqBuilder = Request.Builder().url(downloadUrl)
                if (downloadedSoFar > 0) {
                    reqBuilder.addHeader("Range", "bytes=$downloadedSoFar-")
                } else {
                    reqBuilder.addHeader("Range", "bytes=0-")
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    val acceptRanges = resp.header("Accept-Ranges") ?: ""
                    val isResumable = (code == 206) || acceptRanges.equals("bytes", ignoreCase = true)

                    if (code == 416) {
                        isCompleted = true
                        return@use
                    }
                    if (code != 200 && code != 206) {
                        throw IOException("Download HTTP Error: $code")
                    }

                    val body = resp.body ?: throw IOException("Empty body")
                    val contentLen = body.contentLength()

                    val appendMode: Boolean
                    if (code == 206) {
                        appendMode = downloadedSoFar > 0
                        if (totalBytes <= 0 && contentLen > 0) {
                            totalBytes = downloadedSoFar + contentLen
                        }
                    } else {
                        // Fallback: Non-Resumable link (200 OK) -> 0 thi download karo
                        appendMode = false
                        if (contentLen > 0) totalBytes = contentLen
                    }

                    val modeLabel = if (isResumable) "Resumable" else "Non-Resumable"
                    var currentBytes = if (appendMode) downloadedSoFar else 0L

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read: Int
                            var lastUiUpdate = 0L

                            while (input.read(buffer).also { read = it } != -1) {
                                if (isCancelledByUser) return
                                output.write(buffer, 0, read)
                                currentBytes += read

                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdate > 300) {
                                    lastUiUpdate = now
                                    val pct = if (totalBytes > 0) {
                                        ((currentBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                                    } else 0
                                    withContext(Dispatchers.Main) {
                                        progressBar.progress = pct
                                        tvStatus.text = "Downloading ($modeLabel): $pct%\n${formatSize(currentBytes)} / ${formatSize(totalBytes)}"
                                    }
                                }
                            }
                        }
                    }

                    if (totalBytes <= 0 || partFile.length() >= totalBytes) {
                        isCompleted = true
                    }
                }
            } catch (e: IOException) {
                if (isCancelledByUser) return
                val savedNow = if (partFile.exists()) partFile.length() else 0L
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Download Pause (Data Bandh)\n${formatSize(savedNow)} / ${formatSize(totalBytes)} save chhe.\nData ON thaya pachi tya thi j resume thashe..."
                }
                delay(3000)
            }
        }

        if (isCompleted && !isCancelledByUser) {
            val saved = saveToDownloads(partFile, fileName)
            partFile.delete()
            withContext(Dispatchers.Main) {
                progressBar.progress = 100
                tvStatus.text = if (saved) {
                    "Complete! File Downloads folder ma save thai:\n$fileName (${formatSize(totalBytes)})"
                } else {
                    "File save karva ma error aavi."
                }
                setRunningUI(false)
            }
        }
    }

    private fun cancelProcess() {
        isCancelledByUser = true
        activeJob?.cancel()
        val jobId = currentServerJobId
        val server = getCleanServerUrl()

        if (!jobId.isNullOrEmpty() && server.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                try {
                    val emptyBody = "".toRequestBody("text/plain".toMediaType())
                    val req = Request.Builder().url("$server/cancel/$jobId").post(emptyBody).build()
                    client.newCall(req).execute().close()
                } catch (_: Exception) {}
            }
        }

        currentPartFile?.let { if (it.exists()) it.delete() }
        currentServerJobId = null
        progressBar.progress = 0
        tvStatus.text = "Process Cancel kari devama aavyu."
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
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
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
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }

    private fun formatDuration(sec: Double): String {
        val total = sec.toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
