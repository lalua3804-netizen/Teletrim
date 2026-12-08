package com.teletrim.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.Locale

data class InVideoItem(
    val sec: Int,
    val labelTime: String,
    var bitmap: Bitmap? = null
)

class SectionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_DURATION_SEC = "extra_duration_sec"
        const val EXTRA_AUDIO_IDX = "extra_audio_idx"
    }

    private lateinit var layoutTopQueue: LinearLayout
    private lateinit var pbTopSection: ProgressBar
    private lateinit var tvTopQueueSection: TextView

    private lateinit var btnBack: ImageButton
    private lateinit var btnTabPhoto: Button
    private lateinit var btnTabVideo: Button
    private lateinit var pbSpinner: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var recyclerGrid: RecyclerView

    private val items = ArrayList<InVideoItem>()
    private lateinit var adapter: InVideoGridAdapter

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var loadJob: Job? = null

    private var videoUrl = ""
    private var totalVideoSeconds = 0
    private var selectedAudioIdx = 0
    private var isPhotoTab = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_section)

        videoUrl = intent.getStringExtra(EXTRA_URL) ?: ""
        totalVideoSeconds = intent.getIntExtra(EXTRA_DURATION_SEC, -1)
        selectedAudioIdx = intent.getIntExtra(EXTRA_AUDIO_IDX, 0)

        layoutTopQueue = findViewById(R.id.layoutTopQueueSection)
        pbTopSection = findViewById(R.id.pbTopSection)
        tvTopQueueSection = findViewById(R.id.tvTopQueueSection)

        btnBack = findViewById(R.id.btnBackInVideo)
        btnTabPhoto = findViewById(R.id.btnTabPhoto)
        btnTabVideo = findViewById(R.id.btnTabVideo)
        pbSpinner = findViewById(R.id.pbSectionSpinner)
        tvStatus = findViewById(R.id.tvSectionStatus)
        recyclerGrid = findViewById(R.id.recyclerGrid)

        btnBack.setOnClickListener { finish() }

        recyclerGrid.layoutManager = GridLayoutManager(this, 2)
        adapter = InVideoGridAdapter(items, { isPhotoTab }) { item ->
            if (isPhotoTab) showPhotoPreviewDialog(item)
            else showChunkVideoPlayerDialog(item)
        }
        recyclerGrid.adapter = adapter

        btnTabPhoto.setOnClickListener { switchTab(photoMode = true) }
        btnTabVideo.setOnClickListener { switchTab(photoMode = false) }

        observeTopQueue()

        if (totalVideoSeconds > 0) {
            switchTab(photoMode = true)
        } else {
            fetchDurationOnce()
        }
    }

    private fun observeTopQueue() {
        scope.launch {
            TeleTrimService.uiState.collect { state ->
                if (state.isRunning && state.queueLines.isNotEmpty()) {
                    layoutTopQueue.visibility = View.VISIBLE
                    pbTopSection.progress = state.progress
                    tvTopQueueSection.text = state.queueLines.joinToString("\n")
                } else {
                    layoutTopQueue.visibility = View.GONE
                }
            }
        }
    }

    private fun fetchDurationOnce() {
        pbSpinner.visibility = View.VISIBLE
        tvStatus.text = "Video length check thai rahi chhe..."
        scope.launch(Dispatchers.IO) {
            var dur = -1
            try {
                val d = FFprobeKit.getMediaInformation(videoUrl).mediaInformation?.duration?.toDoubleOrNull() ?: 0.0
                if (d > 0.0) dur = d.toInt()
            } catch (_: Exception) {}
            withContext(Dispatchers.Main) {
                pbSpinner.visibility = View.GONE
                if (dur <= 0) {
                    tvStatus.text = "Video length mali nahi. Link check karo."
                } else {
                    totalVideoSeconds = dur
                    switchTab(photoMode = true)
                }
            }
        }
    }

    private fun clearItemsMemory() {
        items.forEach { it.bitmap?.let { b -> if (!b.isRecycled) b.recycle() } }
        items.clear()
        adapter.notifyDataSetChanged()
    }
    private fun switchTab(photoMode: Boolean) {
        isPhotoTab = photoMode
        loadJob?.cancel()
        clearItemsMemory()

        btnTabPhoto.setBackgroundColor(if (photoMode) 0xFF2176BD.toInt() else 0xFF374151.toInt())
        btnTabVideo.setBackgroundColor(if (!photoMode) 0xFF2176BD.toInt() else 0xFF374151.toInt())

        // Dar 5 minute (300 sec) par items: 00:00:00, 00:05:00, 00:10:00...
        var sec = 0
        while (sec <= totalVideoSeconds) {
            items.add(InVideoItem(sec, formatHms(sec), null))
            sec += 300
        }
        adapter.notifyDataSetChanged()

        if (!photoMode) {
            // 📽️ Box: 0 data usage — koi thumbnail ke video load nahi thay
            pbSpinner.visibility = View.GONE
            tvStatus.text = "0 Data Mode: Koi pan time box par tap karo Play karva mate."
            return
        }

        // 🖼️ Box: Fast low-quality thumbnails (Max 10 MB data cap)
        pbSpinner.visibility = View.VISIBLE
        tvStatus.text = "Low-data thumbnails load thay chhe (0 / ${items.size})..."

        loadJob = scope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(4)
            var loaded = 0
            var bytesUsed = 0L
            val maxBytes = 10L * 1024L * 1024L // Max 10 MB cap

            coroutineScope {
                items.mapIndexed { index, item ->
                    async {
                        semaphore.withPermit {
                            if (!isActive || bytesUsed >= maxBytes) return@withPermit
                            val pair = extractJpeg(item.sec, lowQuality = true)
                            if (pair != null) {
                                bytesUsed += pair.second
                                item.bitmap = pair.first
                                withContext(Dispatchers.Main) {
                                    loaded++
                                    adapter.notifyItemChanged(index)
                                    tvStatus.text = "Loaded: $loaded / ${items.size} (Tap to Preview)"
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            withContext(Dispatchers.Main) {
                pbSpinner.visibility = View.GONE
                tvStatus.text = "Ready ($loaded screenshots) — Tap karo Original Preview mate."
            }
        }
    }

    private suspend fun extractJpeg(sec: Int, lowQuality: Boolean): Pair<Bitmap, Long>? {
        val tempFile = File(cacheDir, "iv_${sec}_${System.nanoTime()}.jpg")
        val qualityArg = if (lowQuality) "-vf scale=128:72 -q:v 22" else "-q:v 2"
        val cmd = "-y -ss $sec -i \"$videoUrl\" -frames:v 1 $qualityArg \"${tempFile.absolutePath}\""

        val done = CompletableDeferred<Boolean>()
        FFmpegKit.executeAsync(cmd) { done.complete(ReturnCode.isSuccess(it.returnCode)) }
        val ok = done.await()

        val result = if (ok && tempFile.exists() && tempFile.length() > 100L) {
            val sz = tempFile.length()
            val bmp = BitmapFactory.decodeFile(tempFile.absolutePath)
            if (bmp != null) Pair(bmp, sz) else null
        } else null

        if (tempFile.exists()) tempFile.delete()
        return result
    }

    // ==================== 🖼️ ORIGINAL PHOTO PREVIEW + DOWNLOAD (0 EXTRA DATA) ====================
    private fun showPhotoPreviewDialog(item: InVideoItem) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 24, 24, 16)
        }
        val iv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 580)
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (item.bitmap != null && !item.bitmap!!.isRecycled) setImageBitmap(item.bitmap)
        }
        val prog = ProgressBar(this)
        val tv = TextView(this).apply {
            text = "Original quality screenshot load thay chhe (${item.labelTime})..."
            textSize = 13f; gravity = Gravity.CENTER; setPadding(0, 12, 0, 12)
        }
        val btnDl = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            setBackgroundColor(0xFF2176BD.toInt())
            setPadding(42, 20, 42, 20)
            isEnabled = false; alpha = 0.5f
        }
        box.addView(iv); box.addView(prog); box.addView(tv); box.addView(btnDl)

        var fullBmp: Bitmap? = null
        var handedOff = false
        val dlg = AlertDialog.Builder(this).setView(box).setNegativeButton("Close", null).create()

        val job = scope.launch(Dispatchers.IO) {
            val pair = extractJpeg(item.sec, lowQuality = false)
            withContext(Dispatchers.Main) {
                prog.visibility = View.GONE
                if (pair != null) {
                    fullBmp = pair.first
                    iv.setImageBitmap(pair.first)
                    tv.text = "Original Quality (${item.labelTime})"
                    btnDl.isEnabled = true; btnDl.alpha = 1f
                } else tv.text = "Load error. Fari try karo."
            }
        }

        btnDl.setOnClickListener {
            val bmp = fullBmp ?: return@setOnClickListener
            handedOff = true
            TeleTrimService.pendingPhotoBitmap = bmp
            val name = "Shot_${item.labelTime.replace(":", "-")}_${System.currentTimeMillis()}.jpg"
            ContextCompat.startForegroundService(this, Intent(this, TeleTrimService::class.java).apply {
                action = TeleTrimService.ACTION_SAVE_CACHED_PHOTO
                putExtra(TeleTrimService.EXTRA_FILE_NAME, name)
            })
            dlg.dismiss()
        }

        dlg.setOnDismissListener {
            job.cancel()
            if (!handedOff) fullBmp?.let { if (!it.isRecycled) it.recycle() }
        }
        dlg.show()
    }
    // ==================== 📽️ 10-SEC CHUNK VIDEO PLAYER ====================
    private fun showChunkVideoPlayerDialog(item: InVideoItem) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E1116.toInt())
            setPadding(16, 12, 16, 12)
        }

        // Top bar inside player: Title + Download + Close
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvTitle = TextView(this).apply {
            text = "10s Chunk Preview (Hindi/Selected Audio)"
            setTextColor(0xFFFFFFFF.toInt()); textSize = 13sp
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDlClip = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            setBackgroundColor(0xFF2176BD.toInt())
            setPadding(24, 14, 24, 14)
            isEnabled = false; alpha = 0.45f
        }
        val btnClose = Button(this).apply {
            text = "✕"; setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF374151.toInt())
            layoutParams = LinearLayout.LayoutParams(96, 84).apply { marginStart = 12 }
        }
        topBar.addView(tvTitle); topBar.addView(btnDlClip); topBar.addView(btnClose)

        // Video Frame with Center Play/Pause Button & Spinner
        val videoFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 520).apply { topMargin = 8 }
            setBackgroundColor(0xFF000000.toInt())
        }
        val videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        }
        val centerPlayBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_media_play)
            setBackgroundColor(0xAA222222.toInt())
            setPadding(44, 44, 44, 44)
            layoutParams = FrameLayout.LayoutParams(160, 160, Gravity.CENTER)
        }
        val centerSpinner = ProgressBar(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(120, 120, Gravity.CENTER)
        }
        videoFrame.addView(videoView); videoFrame.addView(centerPlayBtn); videoFrame.addView(centerSpinner)

        // Horizontal SeekBar (Full Video Length — dragging does NOT load video!)
        val seekBar = SeekBar(this).apply {
            max = totalVideoSeconds.coerceAtLeast(1)
            progress = item.sec.coerceIn(0, max)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 10 }
        }

        // Bottom Controls Row: Current Time | ↺3 | Half/Full Screen | ↻3 | Full Video Length
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4, 6, 4, 4)
        }
        val tvCurTime = TextView(this).apply {
            text = formatHms(item.sec)
            setTextColor(0xFFFFFFFF.toInt()); textSize = 13sp; typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val spacer1 = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        val btnBack3 = Button(this).apply {
            text = "↺3"; isAllCaps = false; setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0xFF1F2937.toInt())
            layoutParams = LinearLayout.LayoutParams(110, 88)
        }
        val btnScreenMode = Button(this).apply {
            text = "⛶"; setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0xFF1F2937.toInt())
            layoutParams = LinearLayout.LayoutParams(110, 88).apply { marginStart = 12; marginEnd = 12 }
        }
        val btnFwd3 = Button(this).apply {
            text = "↻3"; isAllCaps = false; setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0xFF1F2937.toInt())
            layoutParams = LinearLayout.LayoutParams(110, 88)
        }
        val spacer2 = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        val tvTotalTime = TextView(this).apply {
            text = formatHms(totalVideoSeconds)
            setTextColor(0xFFCCCCCC.toInt()); textSize = 13sp
        }
        bottomRow.addView(tvCurTime); bottomRow.addView(spacer1)
        bottomRow.addView(btnBack3); bottomRow.addView(btnScreenMode); bottomRow.addView(btnFwd3)
        bottomRow.addView(spacer2); bottomRow.addView(tvTotalTime)

        root.addView(topBar); root.addView(videoFrame); root.addView(seekBar); root.addView(bottomRow)

        val dlg = AlertDialog.Builder(this).setView(root).create()

        var cursorSec = item.sec
        var chunkStartSec = -1
        var chunkEndSec = -1
        var chunkCompleted = false
        var isLoadingChunk = false
        var isFullScreen = false
        var activeChunkFile: File? = null
        var handedOff = false
        var loadChunkJob: Job? = null

        val resetChunkState = {
            loadChunkJob?.cancel()
            try { videoView.stopPlayback() } catch (_: Exception) {}
            activeChunkFile?.let { if (it.exists()) it.delete() }
            activeChunkFile = null
            chunkStartSec = -1
            chunkEndSec = -1
            chunkCompleted = false
            isLoadingChunk = false
            centerSpinner.visibility = View.GONE
            centerPlayBtn.setImageResource(android.R.drawable.ic_media_play)
            btnDlClip.isEnabled = false; btnDlClip.alpha = 0.45f
        }

        // Ticker to update dot position while 10s chunk is playing
        val tickerJob = scope.launch {
            while (isActive) {
                delay(250)
                if (videoView.isPlaying && chunkStartSec >= 0) {
                    val liveSec = (chunkStartSec + (videoView.currentPosition / 1000)).coerceIn(0, totalVideoSeconds)
                    cursorSec = liveSec
                    seekBar.progress = liveSec
                    tvCurTime.text = formatHms(liveSec)
                }
            }
        }

        fun loadAndPlayTenSecondsFrom(startAtSec: Int) {
            if (isLoadingChunk || startAtSec >= totalVideoSeconds) return
            resetChunkState()
            isLoadingChunk = true
            centerSpinner.visibility = View.VISIBLE

            val endAtSec = minOf(startAtSec + 10, totalVideoSeconds)
            val dur = (endAtSec - startAtSec).coerceAtLeast(1)
            val tempFile = File(cacheDir, "Chunk_${startAtSec}_${System.currentTimeMillis()}.mp4")
            activeChunkFile = tempFile

            loadChunkJob = scope.launch(Dispatchers.IO) {
                val aIdx = selectedAudioIdx.coerceAtLeast(0)
                val cmd = "-y -ss $startAtSec -i \"$videoUrl\" -t $dur -map 0:v:0 -map 0:a:$aIdx? -c copy -avoid_negative_ts make_zero -movflags +faststart \"${tempFile.absolutePath}\""
                val done = CompletableDeferred<Boolean>()
                FFmpegKit.executeAsync(cmd) { done.complete(ReturnCode.isSuccess(it.returnCode)) }
                val ok = done.await()

                withContext(Dispatchers.Main) {
                    isLoadingChunk = false
                    centerSpinner.visibility = View.GONE
                    if (ok && tempFile.exists() && tempFile.length() > 1024L) {
                        chunkStartSec = startAtSec
                        chunkEndSec = endAtSec
                        chunkCompleted = false
                        btnDlClip.isEnabled = true; btnDlClip.alpha = 1f

                        videoView.setVideoURI(Uri.fromFile(tempFile))
                        videoView.setOnPreparedListener {
                            centerPlayBtn.setImageResource(android.R.drawable.ic_media_pause)
                            videoView.start()
                        }
                        videoView.setOnCompletionListener {
                            // 10 second puru thata video auto-pause + cursor aagal vadhe
                            cursorSec = endAtSec
                            seekBar.progress = cursorSec
                            tvCurTime.text = formatHms(cursorSec)
                            chunkCompleted = true
                            centerPlayBtn.setImageResource(android.R.drawable.ic_media_play)
                        }
                    } else {
                        Toast.makeText(this@SectionActivity, "10s clip load error.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        centerPlayBtn.setOnClickListener {
            if (isLoadingChunk) return@setOnClickListener
            if (videoView.isPlaying) {
                videoView.pause()
                centerPlayBtn.setImageResource(android.R.drawable.ic_media_play)
            } else if (chunkStartSec >= 0 && !chunkCompleted) {
                videoView.start()
                centerPlayBtn.setImageResource(android.R.drawable.ic_media_pause)
            } else {
                // First tap OR 10s complete thaya pachi fari Play tap -> aagal no 10s load karvo
                loadAndPlayTenSecondsFrom(cursorSec)
            }
        }

        // SeekBar dot khasedta time badlay pan video load NA thay!
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    cursorSec = progress
                    tvCurTime.text = formatHms(progress)
                    resetChunkState()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnBack3.setOnClickListener {
            val target = (cursorSec - 3).coerceIn(0, totalVideoSeconds)
            cursorSec = target
            seekBar.progress = target
            tvCurTime.text = formatHms(target)
            if (chunkStartSec >= 0 && target in chunkStartSec..chunkEndSec) {
                videoView.seekTo((target - chunkStartSec) * 1000)
            } else resetChunkState()
        }

        btnFwd3.setOnClickListener {
            val target = (cursorSec + 3).coerceIn(0, totalVideoSeconds)
            cursorSec = target
            seekBar.progress = target
            tvCurTime.text = formatHms(target)
            if (chunkStartSec >= 0 && target in chunkStartSec..chunkEndSec) {
                videoView.seekTo((target - chunkStartSec) * 1000)
            } else resetChunkState()
        }

        btnScreenMode.setOnClickListener {
            isFullScreen = !isFullScreen
            if (isFullScreen) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                btnScreenMode.text = "🗗"
                dlg.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                videoFrame.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            } else {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                btnScreenMode.text = "⛶"
                dlg.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                videoFrame.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 520)
            }
        }

        btnDlClip.setOnClickListener {
            val f = activeChunkFile ?: return@setOnClickListener
            if (!f.exists()) return@setOnClickListener
            handedOff = true
            try { videoView.stopPlayback() } catch (_: Exception) {}
            val name = "Clip_${formatHms(chunkStartSec).replace(":", "-")}_to_${formatHms(chunkEndSec).replace(":", "-")}.mp4"
            ContextCompat.startForegroundService(this, Intent(this, TeleTrimService::class.java).apply {
                action = TeleTrimService.ACTION_SAVE_CACHED_VIDEO
                putExtra(TeleTrimService.EXTRA_FILE_PATH, f.absolutePath)
                putExtra(TeleTrimService.EXTRA_FILE_NAME, name)
            })
            dlg.dismiss()
        }

        btnClose.setOnClickListener { dlg.dismiss() }
        dlg.setOnDismissListener {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            tickerJob.cancel()
            loadChunkJob?.cancel()
            try { videoView.stopPlayback() } catch (_: Exception) {}
            if (!handedOff) activeChunkFile?.let { if (it.exists()) it.delete() }
        }
        dlg.show()
    }

    private fun formatHms(totalSec: Int): String =
        String.format(Locale.US, "%02d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)

    override fun onDestroy() {
        super.onDestroy()
        clearItemsMemory()
        scope.cancel()
    }
}

class InVideoGridAdapter(
    private val items: List<InVideoItem>,
    private val isPhotoMode: () -> Boolean,
    private val onClick: (InVideoItem) -> Unit
) : RecyclerView.Adapter<InVideoGridAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val tvTitle: TextView = v.findViewById(R.id.tvCardTitle)
        val ivThumb: ImageView = v.findViewById(R.id.ivThumb)
        val tvVideoIcon: TextView = v.findViewById(R.id.tvVideoIcon)
        val tvBottom: TextView = v.findViewById(R.id.tvCardTimeBottom)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_grid_card, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val photo = isPhotoMode()
        holder.tvTitle.text = if (photo) "${item.labelTime}   🖼️" else "${item.labelTime}   📽️"
        holder.tvBottom.text = item.labelTime

        if (photo && item.bitmap != null && !item.bitmap!!.isRecycled) {
            holder.ivThumb.visibility = View.VISIBLE
            holder.ivThumb.setImageBitmap(item.bitmap)
            holder.tvVideoIcon.visibility = View.GONE
        } else {
            holder.ivThumb.setImageDrawable(null)
            holder.tvVideoIcon.visibility = View.VISIBLE
            holder.tvVideoIcon.text = if (photo) "🖼️" else "📽️"
        }
        holder.itemView.setOnClickListener { onClick(item) }
    }
}
