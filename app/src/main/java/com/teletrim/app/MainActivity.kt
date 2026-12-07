package com.teletrim.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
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
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val methods = listOf(
        "FFmpegKit (-c copy Zero Lag)",
        "Android Native (MediaExtractor + Muxer)"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        requestNotificationPermission()

        etUrl = findViewById(R.id.etUrl)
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
        progressBar = findViewById(R.id.progressBar)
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

        updateFormatSpinner()

        btnStart.setOnClickListener { startBackgroundProcess() }
        btnCancel.setOnClickListener { cancelBackgroundProcess() }
        btnPhotoSection.setOnClickListener { openSection(isPhotoSection = true) }
        btnVideoSection.setOnClickListener { openSection(isPhotoSection = false) }

        observeServiceState()
    }

    private fun openSection(isPhotoSection: Boolean) {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        val intent = Intent(this, SectionActivity::class.java).apply {
            putExtra(SectionActivity.EXTRA_URL, url)
            putExtra(SectionActivity.EXTRA_IS_PHOTO, isPhotoSection)
            putExtra(SectionActivity.EXTRA_METHOD, spinnerMethod.selectedItemPosition)
        }
        startActivity(intent)
    }

    private fun observeServiceState() {
        uiScope.launch {
            TeleTrimService.uiState.collect { state ->
                btnStart.isEnabled = !state.isRunning
                btnCancel.isEnabled = state.isRunning
                progressBar.progress = state.progress
                tvStatus.text = state.status
            }
        }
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
        val methodIdx = spinnerMethod.selectedItemPosition
        val format = spinnerFormat.selectedItem.toString()
        val startStr = etStart.text.toString().trim().ifEmpty { "00:00" }
        val endStr = etEnd.text.toString().trim().ifEmpty { "00:30" }

        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        if (isTrim && parseTimeToSec(endStr) <= parseTimeToSec(startStr)) {
            tvStatus.text = "End time, Start time karta vadhare hovo joiye."
            return
        }

        val intent = Intent(this, TeleTrimService::class.java).apply {
            action = TeleTrimService.ACTION_START
            putExtra(TeleTrimService.EXTRA_URL, url)
            putExtra(TeleTrimService.EXTRA_IS_TRIM, isTrim)
            putExtra(TeleTrimService.EXTRA_METHOD, methodIdx)
            putExtra(TeleTrimService.EXTRA_FORMAT, format)
            putExtra(TeleTrimService.EXTRA_START, startStr)
            putExtra(TeleTrimService.EXTRA_END, endStr)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun cancelBackgroundProcess() {
        val intent = Intent(this, TeleTrimService::class.java).apply {
            action = TeleTrimService.ACTION_CANCEL
        }
        startService(intent)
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
        uiScope.cancel()
    }
}
