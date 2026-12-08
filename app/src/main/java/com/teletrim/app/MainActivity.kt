package com.teletrim.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFprobeKit
import kotlinx.coroutines.*
import java.util.Locale

data class AudioTrackItem(val index: Int, val label: String, val codec: String) {
    override fun toString(): String = label
}

class MainActivity : AppCompatActivity() {

    private lateinit var layoutTopQueue: LinearLayout
    private lateinit var pbTopMain: ProgressBar
    private lateinit var tvTopQueueMain: TextView

    private lateinit var etUrl: EditText
    private lateinit var btnClearUrl: Button
    private lateinit var layoutLinkLoader: LinearLayout
    private lateinit var pbLinkSpinner: ProgressBar
    private lateinit var tvLinkDurationInfo: TextView

    private lateinit var rgMode: RadioGroup
    private lateinit var rbTrim: RadioButton
    private lateinit var spinnerAudioTrack: Spinner

    private lateinit var layoutTrimTimes: LinearLayout
    private lateinit var cardStartTime: LinearLayout
    private lateinit var cardEndTime: LinearLayout
    private lateinit var npStartH: NumberPicker
    private lateinit var npStartM: NumberPicker
    private lateinit var npStartS: NumberPicker
    private lateinit var npEndH: NumberPicker
    private lateinit var npEndM: NumberPicker
    private lateinit var npEndS: NumberPicker

    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var btnInVideo: Button
    private lateinit var tvStatus: TextView

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var probeJob: Job? = null
    private var lastUrl = ""
    private var cachedDurationSec = -1
    private var cachedIsMkv = false
    private val audioTracks = ArrayList<AudioTrackItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        requestNotificationPermission()

        layoutTopQueue = findViewById(R.id.layoutTopQueueMain)
        pbTopMain = findViewById(R.id.pbTopMain)
        tvTopQueueMain = findViewById(R.id.tvTopQueueMain)

        etUrl = findViewById(R.id.etUrl)
        btnClearUrl = findViewById(R.id.btnClearUrl)
        layoutLinkLoader = findViewById(R.id.layoutLinkLoader)
        pbLinkSpinner = findViewById(R.id.pbLinkSpinner)
        tvLinkDurationInfo = findViewById(R.id.tvLinkDurationInfo)

        rgMode = findViewById(R.id.rgMode)
        rbTrim = findViewById(R.id.rbTrim)
        spinnerAudioTrack = findViewById(R.id.spinnerAudioTrack)

        layoutTrimTimes = findViewById(R.id.layoutTrimTimes)
        cardStartTime = findViewById(R.id.cardStartTime)
        cardEndTime = findViewById(R.id.cardEndTime)
        npStartH = findViewById(R.id.npStartH)
        npStartM = findViewById(R.id.npStartM)
        npStartS = findViewById(R.id.npStartS)
        npEndH = findViewById(R.id.npEndH)
        npEndM = findViewById(R.id.npEndM)
        npEndS = findViewById(R.id.npEndS)

        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        btnInVideo = findViewById(R.id.btnInVideo)
        tvStatus = findViewById(R.id.tvStatus)

        setupDefaultAudioTracks()
        setupWheelPickers(maxTotalSec = -1)
        attachSpringEffect(cardStartTime, listOf(npStartH, npStartM, npStartS))
        attachSpringEffect(cardEndTime, listOf(npEndH, npEndM, npEndS))

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            layoutTrimTimes.visibility = if (checkedId == R.id.rbTrim) View.VISIBLE else View.GONE
        }

        // × button press karta aakhi link delete + save clear
        btnClearUrl.setOnClickListener {
            etUrl.setText("")
            savePersistedUrl("")
            layoutLinkLoader.visibility = View.GONE
            cachedDurationSec = -1
            setupDefaultAudioTracks()
            setupWheelPickers(-1)
            if (!TeleTrimService.uiState.value.isRunning) {
                TeleTrimService.clearAppCache(this)
            }
        }

        etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val newUrl = s?.toString()?.trim() ?: ""
                savePersistedUrl(newUrl)
                if (newUrl == lastUrl) return
                lastUrl = newUrl
                cachedDurationSec = -1
                probeJob?.cancel()

                if (!TeleTrimService.uiState.value.isRunning) {
                    TeleTrimService.clearAppCache(this@MainActivity)
                }

                if (newUrl.startsWith("http")) {
                    probeVideoInfo(newUrl)
                } else {
                    layoutLinkLoader.visibility = View.GONE
                }
            }
        })

        btnStart.setOnClickListener { startBackgroundProcess() }
        btnCancel.setOnClickListener {
            startService(Intent(this, TeleTrimService::class.java).apply { action = TeleTrimService.ACTION_CANCEL })
        }
        btnInVideo.setOnClickListener { openInVideoScreen() }

        observeServiceState()

        // App close karya pachi pan saved link pachi lavvi
        val savedLink = getSharedPreferences("teletrim_prefs", Context.MODE_PRIVATE).getString("saved_url", "") ?: ""
        if (savedLink.isNotEmpty()) {
            etUrl.setText(savedLink)
        }
    }

    private fun savePersistedUrl(url: String) {
        getSharedPreferences("teletrim_prefs", Context.MODE_PRIVATE)
            .edit().putString("saved_url", url).apply()
    }

    private fun setupDefaultAudioTracks() {
        audioTracks.clear()
        audioTracks.add(AudioTrackItem(0, "Audio Track (Default)", "aac"))
        spinnerAudioTrack.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, audioTracks)
    }

    private fun probeVideoInfo(url: String) {
        layoutLinkLoader.visibility = View.VISIBLE
        pbLinkSpinner.visibility = View.VISIBLE
        tvLinkDurationInfo.text = "Video length & Audio tracks check thay chhe..."

        probeJob = uiScope.launch(Dispatchers.IO) {
            delay(450)
            var durSec = -1
            var isMkv = url.lowercase(Locale.US).contains(".mkv")
            val detectedTracks = ArrayList<AudioTrackItem>()
            var hindiIdxInList = 0

            try {
                val session = FFprobeKit.getMediaInformation(url)
                val info = session.mediaInformation
                if (info != null) {
                    val d = info.duration?.toDoubleOrNull() ?: 0.0
                    if (d > 0.0) durSec = d.toInt()
                    val fmt = info.format?.lowercase(Locale.US) ?: ""
                    if (fmt.contains("matroska") || fmt.contains("webm")) isMkv = true

                    var audioOrder = 0
                    info.streams?.forEach { st ->
                        if (st.type == "audio") {
                            val tags = st.allProperties?.optJSONObject("tags")
                            val lang = tags?.optString("language", "")?.trim() ?: ""
                            val title = tags?.optString("title", "")?.trim() ?: ""
                            val codec = st.codec ?: "aac"
                            val desc = buildString {
                                append("Track ${audioOrder + 1}")
                                if (lang.isNotEmpty()) append(" • ${lang.uppercase(Locale.US)}")
                                if (title.isNotEmpty()) append(" ($title)")
                            }
                            detectedTracks.add(AudioTrackItem(audioOrder, desc, codec))
                            val check = "${lang.lowercase(Locale.US)} ${title.lowercase(Locale.US)}"
                            if (check.contains("hin") || check.contains("hindi")) {
                                hindiIdxInList = audioOrder
                            }
                            audioOrder++
                        }
                    }
                }
            } catch (_: Exception) {}

            withContext(Dispatchers.Main) {
                if (url != lastUrl) return@withContext
                pbLinkSpinner.visibility = View.GONE
                cachedIsMkv = isMkv

                if (detectedTracks.isNotEmpty()) {
                    audioTracks.clear()
                    audioTracks.addAll(detectedTracks)
                    spinnerAudioTrack.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, audioTracks)
                    spinnerAudioTrack.setSelection(hindiIdxInList)
                }

                if (durSec > 0) {
                    cachedDurationSec = durSec
                    setupWheelPickers(durSec)
                    val extLabel = if (isMkv) "MKV" else "MP4"
                    tvLinkDurationInfo.text = "Length: ${formatHms(durSec)} • Format: $extLabel"
                } else {
                    tvLinkDurationInfo.text = "Length mali nahi (Link check karo)"
                }
            }
        }
    }

    private fun setupWheelPickers(maxTotalSec: Int) {
        val maxH = if (maxTotalSec > 0) (maxTotalSec / 3600) else 23
        val maxM = if (maxTotalSec > 0 && maxH == 0) (maxTotalSec / 60).coerceIn(0, 59) else 59
        val maxS = if (maxTotalSec > 0 && maxH == 0 && maxM == 0) maxTotalSec.coerceIn(0, 59) else 59

        listOf(npStartH, npEndH).forEach {
            it.minValue = 0; it.maxValue = maxH; it.wrapSelectorWheel = maxH > 0
            it.value = it.value.coerceIn(0, maxH)
        }
        listOf(npStartM, npEndM).forEach {
            it.minValue = 0; it.maxValue = maxM; it.wrapSelectorWheel = maxM > 0
            it.value = it.value.coerceIn(0, maxM)
        }
        listOf(npStartS, npEndS).forEach {
            it.minValue = 0; it.maxValue = maxS; it.wrapSelectorWheel = maxS > 0
            it.value = it.value.coerceIn(0, maxS)
        }
        if (maxTotalSec > 0) {
            val defaultEnd = minOf(60, maxTotalSec)
            npEndH.value = defaultEnd / 3600
            npEndM.value = (defaultEnd % 3600) / 60
            npEndS.value = defaultEnd % 60
        }
    }

    private fun attachSpringEffect(card: View, pickers: List<NumberPicker>) {
        val bounce = {
            card.animate().scaleX(1.04f).scaleY(1.04f).setDuration(120)
                .withEndAction {
                    card.animate().scaleX(1f).scaleY(1f).setDuration(260)
                        .setInterpolator(OvershootInterpolator(2.0f)).start()
                }.start()
        }
        pickers.forEach { np ->
            np.setOnValueChangedListener { _, _, _ ->
                clampWheelToMax(np === npStartH || np === npStartM || np === npStartS)
            }
            np.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) bounce()
                false
            }
        }
    }

    private fun clampWheelToMax(isStart: Boolean) {
        if (cachedDurationSec <= 0) return
        val hNp = if (isStart) npStartH else npEndH
        val mNp = if (isStart) npStartM else npEndM
        val sNp = if (isStart) npStartS else npEndS
        val chosen = hNp.value * 3600 + mNp.value * 60 + sNp.value
        if (chosen > cachedDurationSec) {
            hNp.value = cachedDurationSec / 3600
            mNp.value = (cachedDurationSec % 3600) / 60
            sNp.value = cachedDurationSec % 60
        }
    }

    private fun observeServiceState() {
        uiScope.launch {
            TeleTrimService.uiState.collect { state ->
                btnStart.isEnabled = !state.isRunning
                btnCancel.visibility = if (state.isRunning) View.VISIBLE else View.GONE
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

    private fun startBackgroundProcess() {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        val isTrim = rbTrim.isChecked
        val startSec = npStartH.value * 3600 + npStartM.value * 60 + npStartS.value
        val endSec = npEndH.value * 3600 + npEndM.value * 60 + npEndS.value

        if (isTrim && endSec <= startSec) {
            tvStatus.text = "End time, Start time karta vadhare hovo joiye."
            return
        }

        val selectedAudio = audioTracks.getOrNull(spinnerAudioTrack.selectedItemPosition)
        ContextCompat.startForegroundService(this, Intent(this, TeleTrimService::class.java).apply {
            action = TeleTrimService.ACTION_START
            putExtra(TeleTrimService.EXTRA_URL, url)
            putExtra(TeleTrimService.EXTRA_IS_TRIM, isTrim)
            putExtra(TeleTrimService.EXTRA_IS_MKV, cachedIsMkv)
            putExtra(TeleTrimService.EXTRA_AUDIO_IDX, selectedAudio?.index ?: 0)
            putExtra(TeleTrimService.EXTRA_AUDIO_CODEC, selectedAudio?.codec ?: "aac")
            putExtra(TeleTrimService.EXTRA_START, formatHms(startSec))
            putExtra(TeleTrimService.EXTRA_END, formatHms(endSec))
        })
    }

    private fun openInVideoScreen() {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        val selectedAudio = audioTracks.getOrNull(spinnerAudioTrack.selectedItemPosition)
        startActivity(Intent(this, SectionActivity::class.java).apply {
            putExtra(SectionActivity.EXTRA_URL, url)
            putExtra(SectionActivity.EXTRA_DURATION_SEC, cachedDurationSec)
            putExtra(SectionActivity.EXTRA_AUDIO_IDX, selectedAudio?.index ?: 0)
        })
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 200)
            }
        }
    }

    private fun formatHms(totalSec: Int): String =
        String.format(Locale.US, "%02d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }
}
