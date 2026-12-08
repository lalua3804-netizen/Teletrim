package com.teletrim.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFprobeKit
import kotlinx.coroutines.*
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var layoutTopQueue: LinearLayout
    private lateinit var pbTopMain: ProgressBar
    private lateinit var tvTopQueueMain: TextView

    private lateinit var etUrl: EditText
    private lateinit var layoutLinkLoader: LinearLayout
    private lateinit var pbLinkSpinner: ProgressBar
    private lateinit var tvLinkDurationInfo: TextView

    private lateinit var rgMode: RadioGroup
    private lateinit var rbTrim: RadioButton
    private lateinit var layoutTrimTimes: LinearLayout
    private lateinit var etStart: EditText
    private lateinit var etEnd: EditText
    private lateinit var spinnerMethod: Spinner
    private lateinit var spinnerFormat: Spinner
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var btnPhotoSection: Button
    private lateinit var btnVideoSection: Button
    private lateinit var tvStatus: TextView

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var durationFetchJob: Job? = null
    private var lastUrl = ""
    private var cachedDurationSec = -1

    private val methods = listOf(
        "FFmpegKit (-c copy Zero Lag)",
        "Android Native (MediaExtractor + Muxer)"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        requestNotificationPermission()

        layoutTopQueue = findViewById(R.id.layoutTopQueueMain)
        pbTopMain = findViewById(R.id.pbTopMain)
        tvTopQueueMain = findViewById(R.id.tvTopQueueMain)

        etUrl = findViewById(R.id.etUrl)
        layoutLinkLoader = findViewById(R.id.layoutLinkLoader)
        pbLinkSpinner = findViewById(R.id.pbLinkSpinner)
        tvLinkDurationInfo = findViewById(R.id.tvLinkDurationInfo)

        rgMode = findViewById(R.id.rgMode)
        rbTrim = findViewById(R.id.rbTrim)
        layoutTrimTimes = findViewById(R.id.layoutTrimTimes)
        etStart = findViewById(R.id.etStart)
        etEnd = findViewById(R.id.etEnd)
        spinnerMethod = findViewById(R.id.spinnerMethod)
        spinnerFormat = findViewById(R.id.spinnerFormat)
        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        btnPhotoSection = findViewById(R.id.btnPhotoSection)
        btnVideoSection = findViewById(R.id.btnVideoSection)
        tvStatus = findViewById(R.id.tvStatus)

        spinnerMethod.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, methods)
        spinnerMethod.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                updateFormatSpinner()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            val isTrim = checkedId == R.id.rbTrim
            layoutTrimTimes.visibility = if (isTrim) View.VISIBLE else View.GONE
            updateFormatSpinner()
        }

        // Link paste karta j juno cache delete + gol buffering chakkar chalu + auto length check
        etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val newUrl = s?.toString()?.trim() ?: ""
                if (newUrl == lastUrl) return
                lastUrl = newUrl
                cachedDurationSec = -1
                durationFetchJob?.cancel()

                if (!TeleTrimService.uiState.value.isRunning) {
                    TeleTrimService.clearAppCache(this@MainActivity)
                }

                if (newUrl.startsWith("http")) {
                    startAutoDurationCheck(newUrl)
                } else {
                    layoutLinkLoader.visibility = View.GONE
                }
            }
        })

        updateFormatSpinner()

        etStart.setOnClickListener { openDynamicTimePicker("Set Start Time", etStart) }
        etEnd.setOnClickListener { openDynamicTimePicker("Set End Time", etEnd) }

        btnStart.setOnClickListener { startBackgroundProcess() }
        btnCancel.setOnClickListener { cancelBackgroundProcess() }
        btnPhotoSection.setOnClickListener { openSection(isPhotoSection = true) }
        btnVideoSection.setOnClickListener { openSection(isPhotoSection = false) }

        observeServiceState()
    }

    private fun startAutoDurationCheck(url: String) {
        layoutLinkLoader.visibility = View.VISIBLE
        pbLinkSpinner.visibility = View.VISIBLE
        tvLinkDurationInfo.text = "Video length check thai rahi chhe..."

        durationFetchJob = uiScope.launch(Dispatchers.IO) {
            delay(450)
            val durSec = fetchVideoDurationSec(url)
            withContext(Dispatchers.Main) {
                if (url != lastUrl) return@withContext
                pbLinkSpinner.visibility = View.GONE
                if (durSec > 0) {
                    cachedDurationSec = durSec
                    tvLinkDurationInfo.text = "Video Length: ${formatHms(durSec)}"
                } else {
                    tvLinkDurationInfo.text = "Length auto-mali nahi (Link check karo)"
                }
            }
        }
    }

    private fun fetchVideoDurationSec(url: String): Int {
        // 1. FFprobeKit (Telegram /stream/ links par 100% chale chhe)
        try {
            val session = FFprobeKit.getMediaInformation(url)
            val durDouble = session.mediaInformation?.duration?.toDoubleOrNull() ?: 0.0
            if (durDouble > 0.0) return durDouble.toInt()
        } catch (_: Exception) {}

        // 2. Fallback: MediaMetadataRetriever with User-Agent
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14)"))
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs > 0L) (durMs / 1000L).toInt() else -1
        } catch (_: Exception) {
            -1
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun observeServiceState() {
        uiScope.launch {
            TeleTrimService.uiState.collect { state ->
                btnStart.isEnabled = !state.isRunning
                btnCancel.isEnabled = state.isRunning
                tvStatus.text = state.status

                if (state.isRunning && state.queueLines.isNotEmpty()) {
                    layoutTopQueue.visibility = View.VISIBLE
                    pbTopMain.progress = state.progress
                    tvTopQueueMain.text = state.queueLines.joinToString("\n")
                } else {
                    layoutTopQueue.visibility = View.GONE
                }
            }
        }
    }

    private fun openDynamicTimePicker(title: String, targetEdit: EditText) {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            showSpringWheelTimePicker(title, targetEdit, -1)
            return
        }
        if (cachedDurationSec > 0) {
            showSpringWheelTimePicker(title, targetEdit, cachedDurationSec)
            return
        }

        // Jo haju length check chalti hoy to teni rah juo
        layoutLinkLoader.visibility = View.VISIBLE
        pbLinkSpinner.visibility = View.VISIBLE
        tvLinkDurationInfo.text = "Video length check thai rahi chhe..."

        uiScope.launch {
            durationFetchJob?.join()
            if (cachedDurationSec <= 0) {
                val dur = withContext(Dispatchers.IO) { fetchVideoDurationSec(url) }
                pbLinkSpinner.visibility = View.GONE
                if (dur > 0) {
                    cachedDurationSec = dur
                    tvLinkDurationInfo.text = "Video Length: ${formatHms(dur)}"
                } else {
                    tvLinkDurationInfo.text = "Length mali nahi"
                }
            }
            showSpringWheelTimePicker(title, targetEdit, cachedDurationSec)
        }
    }

    private fun showSpringWheelTimePicker(title: String, targetEdit: EditText, maxTotalSec: Int) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_time_picker, null)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tvPickerTitle)
        val npHour = dialogView.findViewById<NumberPicker>(R.id.npHour)
        val npMin = dialogView.findViewById<NumberPicker>(R.id.npMinute)
        val npSec = dialogView.findViewById<NumberPicker>(R.id.npSecond)
        val btnCancelDlg = dialogView.findViewById<Button>(R.id.btnPickerCancel)
        val btnConfirmDlg = dialogView.findViewById<Button>(R.id.btnPickerConfirm)

        val maxH = if (maxTotalSec > 0) (maxTotalSec / 3600) else 23
        val maxM = if (maxTotalSec > 0 && maxH == 0) (maxTotalSec / 60).coerceIn(0, 59) else 59
        val maxS = if (maxTotalSec > 0 && maxH == 0 && maxM == 0) maxTotalSec.coerceIn(0, 59) else 59

        tvTitle.text = if (maxTotalSec > 0) "$title (Max ${formatHms(maxTotalSec)})" else title

        npHour.minValue = 0; npHour.maxValue = maxH; npHour.wrapSelectorWheel = maxH > 0
        npMin.minValue = 0; npMin.maxValue = maxM; npMin.wrapSelectorWheel = maxM > 0
        npSec.minValue = 0; npSec.maxValue = maxS; npSec.wrapSelectorWheel = maxS > 0

        val parts = targetEdit.text.toString().trim().split(":").mapNotNull { it.toIntOrNull() }
        if (parts.size == 3) {
            npHour.value = parts[0].coerceIn(0, maxH)
            npMin.value = parts[1].coerceIn(0, maxM)
            npSec.value = parts[2].coerceIn(0, maxS)
        } else if (parts.size == 2) {
            npHour.value = 0
            npMin.value = parts[0].coerceIn(0, maxM)
            npSec.value = parts[1].coerceIn(0, maxS)
        }

        val dialog = AlertDialog.Builder(this).setView(dialogView).create()
        dialog.setOnShowListener {
            dialogView.scaleX = 0.78f; dialogView.scaleY = 0.78f; dialogView.alpha = 0f
            dialogView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(350)
                .setInterpolator(OvershootInterpolator(1.5f)).start()
        }

        btnCancelDlg.setOnClickListener { dialog.dismiss() }
        btnConfirmDlg.setOnClickListener {
            var chosen = npHour.value * 3600 + npMin.value * 60 + npSec.value
            if (maxTotalSec > 0 && chosen > maxTotalSec) chosen = maxTotalSec
            targetEdit.setText(formatHms(chosen))
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun openSection(isPhotoSection: Boolean) {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        startActivity(Intent(this, SectionActivity::class.java).apply {
            putExtra(SectionActivity.EXTRA_URL, url)
            putExtra(SectionActivity.EXTRA_IS_PHOTO, isPhotoSection)
            putExtra(SectionActivity.EXTRA_METHOD, spinnerMethod.selectedItemPosition)
            putExtra(SectionActivity.EXTRA_DURATION_SEC, cachedDurationSec)
        })
    }

    private fun updateFormatSpinner() {
        val isTrim = rbTrim.isChecked
        val methodIdx = spinnerMethod.selectedItemPosition
        val formats = when {
            methodIdx == 1 && isTrim -> listOf("mp4")
            methodIdx == 1 && !isTrim -> listOf("m4a")
            isTrim -> listOf("mp4", "mkv")
            else -> listOf("m4a", "mp3", "opus")
        }
        spinnerFormat.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, formats)
    }

    private fun startBackgroundProcess() {
        val url = etUrl.text.toString().trim()
        val isTrim = rbTrim.isChecked
        val startStr = etStart.text.toString().trim().ifEmpty { "00:00:00" }
        val endStr = etEnd.text.toString().trim().ifEmpty { "00:01:00" }

        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        if (isTrim && parseTimeToSec(endStr) <= parseTimeToSec(startStr)) {
            tvStatus.text = "End time, Start time karta vadhare hovo joiye."
            return
        }

        ContextCompat.startForegroundService(this, Intent(this, TeleTrimService::class.java).apply {
            action = TeleTrimService.ACTION_START
            putExtra(TeleTrimService.EXTRA_URL, url)
            putExtra(TeleTrimService.EXTRA_IS_TRIM, isTrim)
            putExtra(TeleTrimService.EXTRA_METHOD, spinnerMethod.selectedItemPosition)
            putExtra(TeleTrimService.EXTRA_FORMAT, spinnerFormat.selectedItem.toString())
            putExtra(TeleTrimService.EXTRA_START, startStr)
            putExtra(TeleTrimService.EXTRA_END, endStr)
        })
    }

    private fun cancelBackgroundProcess() {
        startService(Intent(this, TeleTrimService::class.java).apply { action = TeleTrimService.ACTION_CANCEL })
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 200)
            }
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

    private fun formatHms(totalSec: Int): String =
        String.format(Locale.US, "%02d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }
}
