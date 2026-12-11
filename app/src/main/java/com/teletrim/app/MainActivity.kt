package com.teletrim.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class AudioTrackItem(val index: Int, val label: String, val codec: String) {
    override fun toString(): String = label
}

class MainActivity : AppCompatActivity() {

    private lateinit var tvDataUsageBar: TextView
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
    private lateinit var tvStartBoxTitle: TextView
    private lateinit var tvEndBoxTitle: TextView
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

    // In Video Player Views
    private lateinit var inVideoBackdrop: FrameLayout
    private lateinit var inVideoCard: FrameLayout
    private lateinit var ivPlayerVideoView: VideoView
    private lateinit var ivPlayerThumb: ImageView
    private lateinit var pbPlayerSpinner: ProgressBar
    private lateinit var layoutPlayerOverlay: RelativeLayout
    private lateinit var btnPlayerClose: TextView
    private lateinit var btnSkipBack5: TextView
    private lateinit var btnSkipBack1: TextView
    private lateinit var btnSkipFwd1: TextView
    private lateinit var btnSkipFwd5: TextView
    private lateinit var btnPlayerFullscreen: TextView
    private lateinit var sbPlayerTimeline: SeekBar
    private lateinit var tvPlayerCurTime: TextView
    private lateinit var btnPlayerPlayPause: TextView
    private lateinit var tvPlayerTotalTime: TextView

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var probeJob: Job? = null
    private var lastUrl = ""
    private var cachedDurationSec = -1
    private var cachedIsMkv = false
    private val audioTracks = ArrayList<AudioTrackItem>()

    // RAM Cache for instant 0 KB re-load of thumbnails
    private val thumbCache = LruCache<Int, Bitmap>(30)

    // Player State
    private var playerCursorSec = 0
    private var chunkStartSec = -1
    private var chunkEndSec = -1
    private var chunkCompleted = false
    private var isLoadingPlayer = false
    private var isPlayerFullscreen = false
    private var activeChunkFile: File? = null
    private var playerTaskJob: Job? = null
    private var hideOverlayJob: Job? = null
    private var tickerJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        requestNotificationPermission()

        DataMeter.sync(this)
        bindViews()
        applyThemeToTimeBoxes()
        stylePlayerButtons()
        setupDefaultAudioTracks()
        setupWheelPickers(-1)
        attachSpringEffect(cardStartTime, listOf(npStartH, npStartM, npStartS))
        attachSpringEffect(cardEndTime, listOf(npEndH, npEndM, npEndS))
        setupInVideoPlayer()
        observeServiceAndDataState()

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            layoutTrimTimes.visibility = if (checkedId == R.id.rbTrim) View.VISIBLE else View.GONE
        }

        btnClearUrl.setOnClickListener {
            etUrl.setText("")
            savePersistedUrl("")
            layoutLinkLoader.visibility = View.GONE
            cachedDurationSec = -1
            thumbCache.evictAll()
            DataMeter.resetLinkUsage(this)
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
                thumbCache.evictAll()
                DataMeter.resetLinkUsage(this@MainActivity)
                probeJob?.cancel()

                if (!TeleTrimService.uiState.value.isRunning) {
                    TeleTrimService.clearAppCache(this@MainActivity)
                }

                if (newUrl.startsWith("http")) {
                    probeVideoInfo2MbMax(newUrl)
                } else {
                    layoutLinkLoader.visibility = View.GONE
                }
            }
        })

        btnStart.setOnClickListener { startBackgroundProcess() }
        btnCancel.setOnClickListener {
            startService(Intent(this, TeleTrimService::class.java).apply { action = TeleTrimService.ACTION_CANCEL })
        }
        btnInVideo.setOnClickListener { openInVideoPlayer() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inVideoBackdrop.visibility == View.VISIBLE) {
                    if (isPlayerFullscreen) togglePlayerFullscreen(false)
                    else closeInVideoPlayer()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val savedLink = getSharedPreferences("teletrim_prefs", Context.MODE_PRIVATE).getString("saved_url", "") ?: ""
        if (savedLink.isNotEmpty()) etUrl.setText(savedLink)
    }
    private fun bindViews() {
        tvDataUsageBar = findViewById(R.id.tvDataUsageBar)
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
        tvStartBoxTitle = findViewById(R.id.tvStartBoxTitle)
        tvEndBoxTitle = findViewById(R.id.tvEndBoxTitle)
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

        inVideoBackdrop = findViewById(R.id.inVideoBackdrop)
        inVideoCard = findViewById(R.id.inVideoCard)
        ivPlayerVideoView = findViewById(R.id.ivPlayerVideoView)
        ivPlayerThumb = findViewById(R.id.ivPlayerThumb)
        pbPlayerSpinner = findViewById(R.id.pbPlayerSpinner)
        layoutPlayerOverlay = findViewById(R.id.layoutPlayerOverlay)
        btnPlayerClose = findViewById(R.id.btnPlayerClose)
        btnSkipBack5 = findViewById(R.id.btnSkipBack5)
        btnSkipBack1 = findViewById(R.id.btnSkipBack1)
        btnSkipFwd1 = findViewById(R.id.btnSkipFwd1)
        btnSkipFwd5 = findViewById(R.id.btnSkipFwd5)
        btnPlayerFullscreen = findViewById(R.id.btnPlayerFullscreen)
        sbPlayerTimeline = findViewById(R.id.sbPlayerTimeline)
        tvPlayerCurTime = findViewById(R.id.tvPlayerCurTime)
        btnPlayerPlayPause = findViewById(R.id.btnPlayerPlayPause)
        tvPlayerTotalTime = findViewById(R.id.tvPlayerTotalTime)
    }

    private fun applyThemeToTimeBoxes() {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isDark) Color.parseColor("#1E242B") else Color.parseColor("#F3F4F6")
        val strokeColor = if (isDark) Color.parseColor("#374151") else Color.parseColor("#D1D5DB")
        val titleColor = if (isDark) Color.WHITE else Color.parseColor("#111827")

        listOf(cardStartTime, cardEndTime).forEach { card ->
            card.background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = 24f
                setStroke(2, strokeColor)
            }
        }
        tvStartBoxTitle.setTextColor(titleColor)
        tvEndBoxTitle.setTextColor(titleColor)
    }

    private fun stylePlayerButtons() {
        inVideoCard.background = GradientDrawable().apply {
            setColor(Color.parseColor("#12161F"))
            cornerRadius = 28f
            setStroke(2, Color.parseColor("#334155"))
        }
        btnPlayerClose.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        listOf(btnSkipBack5, btnSkipBack1, btnSkipFwd1, btnSkipFwd5).forEach { btn ->
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#66000000"))
                setStroke(3, Color.WHITE)
            }
        }
    }

    private fun savePersistedUrl(url: String) {
        getSharedPreferences("teletrim_prefs", Context.MODE_PRIVATE).edit().putString("saved_url", url).apply()
    }

    private fun setupDefaultAudioTracks() {
        audioTracks.clear()
        audioTracks.add(AudioTrackItem(0, "Audio Track (Default)", "aac"))
        spinnerAudioTrack.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, audioTracks)
    }

    private fun probeVideoInfo2MbMax(url: String) {
        layoutLinkLoader.visibility = View.VISIBLE
        pbLinkSpinner.visibility = View.VISIBLE
        tvLinkDurationInfo.text = "Video length check thai rahi chhe..."

        probeJob = uiScope.launch(Dispatchers.IO) {
            delay(400)
            var durSec = -1
            var isMkv = url.lowercase(Locale.US).contains(".mkv")
            val detectedTracks = ArrayList<AudioTrackItem>()
            var hindiIdx = 0

            DataMeter.sync(this@MainActivity)
            try {
                val cmd = "-v error -probesize 2000000 -analyzeduration 2000000 -show_entries format=duration,format_name:stream=index,codec_type,codec_name:stream_tags=language,title -of json \"$url\""
                val session = FFprobeKit.execute(cmd)
                val out = session.output ?: ""
                if (out.contains("{")) {
                    val json = JSONObject(out.substring(out.indexOf("{")))
                    val fmtObj = json.optJSONObject("format")
                    if (fmtObj != null) {
                        val d = fmtObj.optString("duration", "0").toDoubleOrNull() ?: 0.0
                        if (d > 0.0) durSec = d.toInt()
                        val fmtName = fmtObj.optString("format_name", "").lowercase(Locale.US)
                        if (fmtName.contains("matroska") || fmtName.contains("webm")) isMkv = true
                    }
                    val streams = json.optJSONArray("streams")
                    var audioOrder = 0
                    if (streams != null) {
                        for (i in 0 until streams.length()) {
                            val st = streams.optJSONObject(i) ?: continue
                            if (st.optString("codec_type") == "audio") {
                                val codec = st.optString("codec_name", "aac")
                                val tags = st.optJSONObject("tags")
                                val lang = tags?.optString("language", "")?.trim() ?: ""
                                val title = tags?.optString("title", "")?.trim() ?: ""
                                val label = buildString {
                                    append("Track ${audioOrder + 1}")
                                    if (lang.isNotEmpty()) append(" • ${lang.uppercase(Locale.US)}")
                                    if (title.isNotEmpty()) append(" ($title)")
                                }
                                detectedTracks.add(AudioTrackItem(audioOrder, label, codec))
                                val check = "${lang.lowercase(Locale.US)} ${title.lowercase(Locale.US)}"
                                if (check.contains("hin") || check.contains("hindi")) hindiIdx = audioOrder
                                audioOrder++
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            DataMeter.recordVideoUsage(this@MainActivity)

            withContext(Dispatchers.Main) {
                if (url != lastUrl) return@withContext
                pbLinkSpinner.visibility = View.GONE
                cachedIsMkv = isMkv

                if (detectedTracks.isNotEmpty()) {
                    audioTracks.clear()
                    audioTracks.addAll(detectedTracks)
                    spinnerAudioTrack.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, audioTracks)
                    spinnerAudioTrack.setSelection(hindiIdx)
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

    // ==================== IN VIDEO ULTRA-FAST LOW-DATA PLAYER ====================
    private fun setupInVideoPlayer() {
        inVideoCard.setOnClickListener {
            if (layoutPlayerOverlay.visibility == View.VISIBLE) {
                hideOverlayJob?.cancel()
                layoutPlayerOverlay.visibility = View.GONE
            } else {
                showOverlayWith2SecAutoHide()
            }
        }

        inVideoBackdrop.setOnClickListener { }
        btnPlayerClose.setOnClickListener { closeInVideoPlayer() }

        btnSkipBack5.setOnClickListener { showOverlayWith2SecAutoHide(); jumpPlayerBy(-5) }
        btnSkipBack1.setOnClickListener { showOverlayWith2SecAutoHide(); jumpPlayerBy(-1) }
        btnSkipFwd1.setOnClickListener { showOverlayWith2SecAutoHide(); jumpPlayerBy(1) }
        btnSkipFwd5.setOnClickListener { showOverlayWith2SecAutoHide(); jumpPlayerBy(5) }

        btnPlayerFullscreen.setOnClickListener {
            showOverlayWith2SecAutoHide()
            togglePlayerFullscreen(!isPlayerFullscreen)
        }

        sbPlayerTimeline.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    showOverlayWith2SecAutoHide()
                    playerCursorSec = progress
                    tvPlayerCurTime.text = formatHms(progress)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                hideOverlayJob?.cancel()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                showOverlayWith2SecAutoHide()
                resetPlayerChunk()
                scheduleFastThumbnailAt(playerCursorSec, delayMs = 0L)
            }
        })

        btnPlayerPlayPause.setOnClickListener {
            showOverlayWith2SecAutoHide()
            if (isLoadingPlayer) return@setOnClickListener
            if (ivPlayerVideoView.isPlaying) {
                ivPlayerVideoView.pause()
                btnPlayerPlayPause.text = "▶"
            } else if (chunkStartSec >= 0 && !chunkCompleted) {
                ivPlayerVideoView.start()
                btnPlayerPlayPause.text = "❚❚"
            } else {
                loadAndPlay10SecFastCopy(playerCursorSec)
            }
        }
    }

    private fun showOverlayWith2SecAutoHide() {
        layoutPlayerOverlay.visibility = View.VISIBLE
        hideOverlayJob?.cancel()
        hideOverlayJob = uiScope.launch {
            delay(2000)
            layoutPlayerOverlay.visibility = View.GONE
        }
    }
    private fun openInVideoPlayer() {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "Pehla Telegram Video Link paste karo."
            return
        }
        if (cachedDurationSec <= 0) {
            tvStatus.text = "Video length load thava do, pachi In Video dabavo."
            return
        }

        val startSec = (npStartH.value * 3600 + npStartM.value * 60 + npStartS.value).coerceIn(0, cachedDurationSec)
        playerCursorSec = startSec
        sbPlayerTimeline.max = cachedDurationSec
        sbPlayerTimeline.progress = startSec
        tvPlayerCurTime.text = formatHms(startSec)
        tvPlayerTotalTime.text = formatHms(cachedDurationSec)

        resetPlayerChunk()
        togglePlayerFullscreen(false)
        inVideoBackdrop.visibility = View.VISIBLE
        showOverlayWith2SecAutoHide()

        tickerJob?.cancel()
        tickerJob = uiScope.launch {
            while (isActive) {
                delay(250)
                if (ivPlayerVideoView.isPlaying && chunkStartSec >= 0) {
                    val live = (chunkStartSec + (ivPlayerVideoView.currentPosition / 1000)).coerceIn(0, cachedDurationSec)
                    playerCursorSec = live
                    sbPlayerTimeline.progress = live
                    tvPlayerCurTime.text = formatHms(live)
                }
            }
        }

        scheduleFastThumbnailAt(playerCursorSec, delayMs = 0L)
    }

    private fun closeInVideoPlayer() {
        hideOverlayJob?.cancel()
        tickerJob?.cancel()
        resetPlayerChunk()
        thumbCache.evictAll()
        ivPlayerThumb.setImageDrawable(null)
        togglePlayerFullscreen(false)
        inVideoBackdrop.visibility = View.GONE
    }

    private fun togglePlayerFullscreen(full: Boolean) {
        isPlayerFullscreen = full
        val lp = inVideoCard.layoutParams as FrameLayout.LayoutParams
        if (full) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            btnPlayerFullscreen.text = "🗗"
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.setMargins(0, 0, 0, 0)
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            btnPlayerFullscreen.text = "⛶"
            val m = (14 * resources.displayMetrics.density).toInt()
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = (235 * resources.displayMetrics.density).toInt()
            lp.setMargins(m, 0, m, 0)
        }
        inVideoCard.layoutParams = lp
    }

    private fun resetPlayerChunk() {
        playerTaskJob?.cancel()
        try { ivPlayerVideoView.stopPlayback() } catch (_: Exception) {}
        ivPlayerVideoView.visibility = View.GONE
        ivPlayerThumb.visibility = View.VISIBLE
        activeChunkFile?.let { if (it.exists()) it.delete() }
        activeChunkFile = null
        chunkStartSec = -1
        chunkEndSec = -1
        chunkCompleted = false
        isLoadingPlayer = false
        pbPlayerSpinner.visibility = View.GONE
        btnPlayerPlayPause.text = "▶"
    }

    private fun jumpPlayerBy(deltaSec: Int) {
        if (cachedDurationSec <= 0) return
        val target = (playerCursorSec + deltaSec).coerceIn(0, cachedDurationSec)
        playerCursorSec = target
        sbPlayerTimeline.progress = target
        tvPlayerCurTime.text = formatHms(target)

        if (chunkStartSec >= 0 && target in chunkStartSec until chunkEndSec) {
            ivPlayerVideoView.seekTo((target - chunkStartSec) * 1000)
        } else {
            resetPlayerChunk()
            scheduleFastThumbnailAt(target, delayMs = 280L)
        }
    }

    // Ultra-fast Keyframe Thumbnail (-probesize 32768 + -skip_frame nokey + RAM LruCache)
    private fun scheduleFastThumbnailAt(sec: Int, delayMs: Long) {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) return

        playerTaskJob?.cancel()
        val cached = thumbCache.get(sec)
        if (cached != null) {
            pbPlayerSpinner.visibility = View.GONE
            ivPlayerThumb.setImageBitmap(cached)
            return
        }

        playerTaskJob = uiScope.launch {
            if (delayMs > 0L) delay(delayMs)
            isLoadingPlayer = true
            pbPlayerSpinner.visibility = View.VISIBLE

            val bmp = withContext(Dispatchers.IO) {
                DataMeter.sync(this@MainActivity)
                val tempJpg = File(cacheDir, "th_${sec}_${System.nanoTime()}.jpg")
                val cmd = "-y -probesize 32768 -analyzeduration 100000 -skip_frame nokey -noaccurate_seek -ss $sec -i \"$url\" -frames:v 1 -vf scale=240:-2 -q:v 26 \"${tempJpg.absolutePath}\""
                val done = CompletableDeferred<Boolean>()
                FFmpegKit.executeAsync(cmd) { done.complete(ReturnCode.isSuccess(it.returnCode)) }
                val ok = done.await()
                DataMeter.recordPhotoUsage(this@MainActivity)

                val decoded = if (ok && tempJpg.exists() && tempJpg.length() > 100L) {
                    BitmapFactory.decodeFile(tempJpg.absolutePath)
                } else null
                if (tempJpg.exists()) tempJpg.delete()
                decoded
            }

            isLoadingPlayer = false
            pbPlayerSpinner.visibility = View.GONE
            if (bmp != null) {
                thumbCache.put(sec, bmp)
                ivPlayerThumb.setImageBitmap(bmp)
            }
        }
    }

    // Fast Copy (-c copy) 10s Video Chunk with 32 KB Probe
    private fun loadAndPlay10SecFastCopy(startAtSec: Int) {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty() || startAtSec >= cachedDurationSec) return

        resetPlayerChunk()
        isLoadingPlayer = true
        pbPlayerSpinner.visibility = View.VISIBLE

        val endAtSec = minOf(startAtSec + 10, cachedDurationSec)
        val dur = (endAtSec - startAtSec).coerceAtLeast(1)
        val aIdx = (audioTracks.getOrNull(spinnerAudioTrack.selectedItemPosition)?.index ?: 0).coerceAtLeast(0)
        val tempMp4 = File(cacheDir, "c10_${startAtSec}_${System.currentTimeMillis()}.mp4")
        activeChunkFile = tempMp4

        playerTaskJob = uiScope.launch(Dispatchers.IO) {
            DataMeter.sync(this@MainActivity)
            val cmd = "-y -probesize 32768 -analyzeduration 100000 -noaccurate_seek -ss $startAtSec -i \"$url\" -t $dur -map 0:v:0 -map 0:a:$aIdx? -c copy -avoid_negative_ts make_zero -movflags +faststart \"${tempMp4.absolutePath}\""
            val done = CompletableDeferred<Boolean>()
            FFmpegKit.executeAsync(cmd) { done.complete(ReturnCode.isSuccess(it.returnCode)) }
            val ok = done.await()
            DataMeter.recordVideoUsage(this@MainActivity)

            withContext(Dispatchers.Main) {
                isLoadingPlayer = false
                pbPlayerSpinner.visibility = View.GONE
                if (ok && tempMp4.exists() && tempMp4.length() > 1024L) {
                    chunkStartSec = startAtSec
                    chunkEndSec = endAtSec
                    chunkCompleted = false
                    ivPlayerThumb.visibility = View.GONE
                    ivPlayerVideoView.visibility = View.VISIBLE

                    ivPlayerVideoView.setVideoURI(Uri.fromFile(tempMp4))
                    ivPlayerVideoView.setOnPreparedListener {
                        btnPlayerPlayPause.text = "❚❚"
                        ivPlayerVideoView.start()
                    }
                    ivPlayerVideoView.setOnCompletionListener {
                        playerCursorSec = endAtSec
                        sbPlayerTimeline.progress = endAtSec
                        tvPlayerCurTime.text = formatHms(endAtSec)
                        chunkCompleted = true
                        btnPlayerPlayPause.text = "▶"
                    }
                } else {
                    Toast.makeText(this@MainActivity, "10s clip load error.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun observeServiceAndDataState() {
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

        uiScope.launch {
            DataMeter.statsFlow.collect { d ->
                val todayStr = DataMeter.formatBytes(d.todayBytes)
                val photoStr = DataMeter.formatBytes(d.linkPhotoBytes)
                val videoStr = DataMeter.formatBytes(d.linkVideoBytes)
                tvDataUsageBar.text = "Today: $todayStr  |  Link: 🖼️ $photoStr • 🎬 $videoStr"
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
        closeInVideoPlayer()
        uiScope.cancel()
    }
}
