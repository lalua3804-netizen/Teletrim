package com.teletrim.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.*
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
import java.nio.ByteBuffer
import java.util.Locale

data class SectionItem(
    val targetSec: Int,
    val labelTime: String,
    val startStr: String,
    val endStr: String,
    var bitmap: Bitmap? = null
)

class SectionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_IS_PHOTO = "extra_is_photo"
        const val EXTRA_METHOD = "extra_method"
        const val EXTRA_DURATION_SEC = "extra_duration_sec"
    }

    private lateinit var layoutTopQueue: LinearLayout
    private lateinit var pbTopSection: ProgressBar
    private lateinit var tvTopQueueSection: TextView

    private lateinit var tvHeader: TextView
    private lateinit var pbSectionSpinner: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var btnStopLoad: Button
    private lateinit var layoutPercentTabs: LinearLayout
    private lateinit var recyclerGrid: RecyclerView

    private val items = ArrayList<SectionItem>()
    private lateinit var adapter: SectionGridAdapter

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var loadJob: Job? = null
    @Volatile
    private var isStopped = false

    private var videoUrl = ""
    private var isPhotoSection = true
    private var selectedMethod = 0
    private var totalVideoSeconds = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_section)

        videoUrl = intent.getStringExtra(EXTRA_URL) ?: ""
        isPhotoSection = intent.getBooleanExtra(EXTRA_IS_PHOTO, true)
        selectedMethod = intent.getIntExtra(EXTRA_METHOD, 0)
        totalVideoSeconds = intent.getIntExtra(EXTRA_DURATION_SEC, -1)

        layoutTopQueue = findViewById(R.id.layoutTopQueueSection)
        pbTopSection = findViewById(R.id.pbTopSection)
        tvTopQueueSection = findViewById(R.id.tvTopQueueSection)

        tvHeader = findViewById(R.id.tvSectionHeader)
        pbSectionSpinner = findViewById(R.id.pbSectionSpinner)
        tvStatus = findViewById(R.id.tvSectionStatus)
        btnStopLoad = findViewById(R.id.btnStopLoad)
        layoutPercentTabs = findViewById(R.id.layoutPercentTabs)
        recyclerGrid = findViewById(R.id.recyclerGrid)

        tvHeader.text = if (isPhotoSection) "🖼️ section (Screenshots)" else "📽️ section (10s Clips)"

        recyclerGrid.layoutManager = GridLayoutManager(this, 2)
        adapter = SectionGridAdapter(items, isPhotoSection) { item ->
            if (isPhotoSection) showPhotoPreviewDialog(item)
            else showVideoPlayerPreviewDialog(item)
        }
        recyclerGrid.adapter = adapter

        btnStopLoad.setOnClickListener {
            isStopped = true
            loadJob?.cancel()
            btnStopLoad.visibility = View.GONE
            pbSectionSpinner.visibility = View.GONE
            tvStatus.text = "Loading roki devama aavyu. (${items.size} items)"
        }

        observeTopQueue()

        // MainActivity ma length check thai gai hoy to farithi check nahi kare!
        if (totalVideoSeconds > 0) {
            buildFivePercentButtons()
            val firstEnd = totalVideoSeconds / 5
            loadFastLowResThumbnails(0, firstEnd, "1️⃣ 0-20%")
        } else {
            fetchDurationOnceAndStart()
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

    private fun clearItemsMemory() {
        items.forEach { it.bitmap?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() } }
        items.clear()
        adapter.notifyDataSetChanged()
    }

    private fun fetchDurationOnceAndStart() {
        pbSectionSpinner.visibility = View.VISIBLE
        tvStatus.text = "Video length check thai rahi chhe..."

        scope.launch(Dispatchers.IO) {
            var durSec = -1
            try {
                val session = FFprobeKit.getMediaInformation(videoUrl)
                val d = session.mediaInformation?.duration?.toDoubleOrNull() ?: 0.0
                if (d > 0.0) durSec = d.toInt()
            } catch (_: Exception) {}

            if (durSec <= 0) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(videoUrl, mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14)"))
                    val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    if (ms > 0L) durSec = (ms / 1000L).toInt()
                } catch (_: Exception) {
                } finally {
                    try { r.release() } catch (_: Exception) {}
                }
            }

            withContext(Dispatchers.Main) {
                pbSectionSpinner.visibility = View.GONE
                if (durSec <= 0) {
                    tvStatus.text = "Video ni length mali nahi. Link check karo."
                    return@withContext
                }
                totalVideoSeconds = durSec
                buildFivePercentButtons()
                val firstEnd = totalVideoSeconds / 5
                loadFastLowResThumbnails(0, firstEnd, "1️⃣ 0-20%")
            }
        }
    }

    private fun buildFivePercentButtons() {
        layoutPercentTabs.removeAllViews()
        val badges = listOf("1️⃣ 0-20%", "2️⃣ 40%", "3️⃣ 60%", "4️⃣ 80%", "5️⃣ 100%")

        for (i in 0 until 5) {
            val startSec = (totalVideoSeconds * i) / 5
            val endSec = (totalVideoSeconds * (i + 1)) / 5
            val btn = Button(this).apply {
                text = "${badges[i]}\n(${formatHms(startSec)} - ${formatHms(endSec)})"
                isAllCaps = false
                textSize = 11f
                setPadding(20, 10, 20, 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(6, 4, 6, 4) }
                setOnClickListener { loadFastLowResThumbnails(startSec, endSec, badges[i]) }
            }
            layoutPercentTabs.addView(btn)
        }
    }
    // FFmpegKit Fast Keyframe Seek -> 128x72 Low-Data Thumbnails (0x80000000 error vagar)
    private fun loadFastLowResThumbnails(rangeStartSec: Int, rangeEndSec: Int, labelBadge: String) {
        isStopped = true
        loadJob?.cancel()
        clearItemsMemory()

        isStopped = false
        btnStopLoad.visibility = View.VISIBLE
        pbSectionSpinner.visibility = View.VISIBLE

        val targets = ArrayList<Int>()
        val startMin = rangeStartSec / 60
        val endMin = rangeEndSec / 60
        for (min in startMin..endMin) {
            if (isPhotoSection) {
                val s = min * 60 + 1
                if (s in rangeStartSec..rangeEndSec && s <= totalVideoSeconds) targets.add(s)
            } else {
                val s = min * 60
                if (s >= rangeStartSec && s < rangeEndSec && s < totalVideoSeconds) targets.add(s)
            }
        }

        targets.forEach { tSec ->
            if (isPhotoSection) {
                val lbl = formatHms(tSec)
                items.add(SectionItem(tSec, lbl, lbl, lbl, null))
            } else {
                val eSec = minOf(tSec + 10, totalVideoSeconds)
                items.add(SectionItem(tSec, formatHms(eSec), formatHms(tSec), formatHms(eSec), null))
            }
        }
        adapter.notifyDataSetChanged()
        tvStatus.text = "$labelBadge: Low-data thumbnails load thay chhe (0 / ${items.size})..."

        val startTimeMs = System.currentTimeMillis()
        loadJob = scope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(4)
            var loadedCount = 0

            coroutineScope {
                items.mapIndexed { index, item ->
                    async {
                        semaphore.withPermit {
                            if (isStopped || !isActive) return@withPermit
                            val thumbSec = if (isPhotoSection) item.targetSec else minOf(item.targetSec + 1, totalVideoSeconds)
                            val bmp = extractSingleFrameJpeg(thumbSec, lowQuality = true)

                            if (!isStopped && bmp != null) {
                                item.bitmap = bmp
                                withContext(Dispatchers.Main) {
                                    loadedCount++
                                    adapter.notifyItemChanged(index)
                                    tvStatus.text = "$labelBadge: $loadedCount / ${items.size} loaded"
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            withContext(Dispatchers.Main) {
                btnStopLoad.visibility = View.GONE
                pbSectionSpinner.visibility = View.GONE
                if (!isStopped) {
                    val secTaken = ((System.currentTimeMillis() - startTimeMs) / 1000.0)
                    tvStatus.text = String.format(Locale.US, "$labelBadge Ready (%.1fs) — Tap karo Preview mate.", secTaken)
                }
            }
        }
    }

    private suspend fun extractSingleFrameJpeg(sec: Int, lowQuality: Boolean): Bitmap? {
        val tempImg = File(cacheDir, "f_${sec}_${System.nanoTime()}.jpg")
        val scaleArg = if (lowQuality) "-vf scale=128:72 -q:v 18" else "-q:v 2"
        val cmd = "-y -ss $sec -i \"$videoUrl\" -frames:v 1 $scaleArg \"${tempImg.absolutePath}\""

        val done = CompletableDeferred<Boolean>()
        FFmpegKit.executeAsync(cmd) { session ->
            done.complete(ReturnCode.isSuccess(session.returnCode))
        }
        val ok = done.await()
        val bmp = if (ok && tempImg.exists() && tempImg.length() > 100L) {
            BitmapFactory.decodeFile(tempImg.absolutePath)
        } else null
        if (tempImg.exists()) tempImg.delete()
        return bmp
    }

    // ==================== 🖼️ PHOTO PREVIEW (ORIGINAL QUALITY ON TAP) ====================
    private fun showPhotoPreviewDialog(item: SectionItem) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 24, 24, 16)
        }
        val iv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 580)
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (item.bitmap != null && !item.bitmap!!.isRecycled) setImageBitmap(item.bitmap)
        }
        val progress = ProgressBar(this)
        val tvInfo = TextView(this).apply {
            text = "Original quality load thay chhe (${item.labelTime})..."
            textSize = 13f; gravity = Gravity.CENTER; setPadding(0, 12, 0, 12)
        }
        val btnDownload = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            setBackgroundColor(0xFF00796B.toInt())
            setPadding(40, 20, 40, 20)
            isEnabled = false; alpha = 0.5f
        }
        container.addView(iv); container.addView(progress); container.addView(tvInfo); container.addView(btnDownload)

        var fullBitmap: Bitmap? = null
        var handedOff = false
        val dialog = AlertDialog.Builder(this).setView(container).setNegativeButton("Close", null).create()

        val job = scope.launch(Dispatchers.IO) {
            val bmp = extractSingleFrameJpeg(item.targetSec, lowQuality = false)
            withContext(Dispatchers.Main) {
                progress.visibility = View.GONE
                if (bmp != null) {
                    fullBitmap = bmp
                    iv.setImageBitmap(bmp)
                    tvInfo.text = "Original Quality Ready (${item.labelTime})"
                    btnDownload.isEnabled = true; btnDownload.alpha = 1f
                } else {
                    tvInfo.text = "Load error. Fari try karo."
                }
            }
        }

        btnDownload.setOnClickListener {
            val bmp = fullBitmap ?: return@setOnClickListener
            handedOff = true
            TeleTrimService.pendingPhotoBitmap = bmp
            val fileName = "Shot_${item.labelTime.replace(":", "-")}_${System.currentTimeMillis()}.jpg"
            ContextCompat.startForegroundService(this, Intent(this, TeleTrimService::class.java).apply {
                action = TeleTrimService.ACTION_SAVE_CACHED_PHOTO
                putExtra(TeleTrimService.EXTRA_FILE_NAME, fileName)
            })
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            job.cancel()
            if (!handedOff) fullBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        dialog.show()
    }
    // ==================== 📽️ VIDEO PREVIEW + IN-APP PLAYER ====================
    private fun showVideoPlayerPreviewDialog(item: SectionItem) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF121212.toInt())
            setPadding(16, 16, 16, 16)
        }
        val playerFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 540)
            setBackgroundColor(0xFF000000.toInt())
        }
        val videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        }
        val progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        playerFrame.addView(videoView); playerFrame.addView(progress)

        val tvInfo = TextView(this).apply {
            text = "10s Clip (${item.startStr} → ${item.endStr}) load thay chhe..."
            setTextColor(0xFFFFFFFF.toInt()); textSize = 13f; gravity = Gravity.CENTER; setPadding(0, 12, 0, 12)
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val btnScreen = Button(this).apply {
            text = "⛶ Full Screen"; isAllCaps = false; setBackgroundColor(0xFF455A64.toInt()); setTextColor(0xFFFFFFFF.toInt())
        }
        val btnDownload = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download); setBackgroundColor(0xFF1976D2.toInt())
            setPadding(36, 18, 36, 18); isEnabled = false; alpha = 0.5f
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = 18 }
        }
        val btnClose = Button(this).apply {
            text = "Close"; isAllCaps = false; setBackgroundColor(0xFFD32F2F.toInt()); setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = 18 }
        }
        btnRow.addView(btnScreen); btnRow.addView(btnDownload); btnRow.addView(btnClose)
        root.addView(playerFrame); root.addView(tvInfo); root.addView(btnRow)

        val dialog = AlertDialog.Builder(this).setView(root).create()
        var isFull = false
        btnScreen.setOnClickListener {
            isFull = !isFull
            if (isFull) {
                btnScreen.text = "🗗 Half Screen"
                dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                playerFrame.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            } else {
                btnScreen.text = "⛶ Full Screen"
                dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                playerFrame.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 540)
            }
        }

        val tempClip = File(cacheDir, "Preview_${System.currentTimeMillis()}.mp4")
        var clipReady = false
        var handedOff = false

        val clipJob = scope.launch(Dispatchers.IO) {
            val ok = trimTenSecToCache(item.targetSec, minOf(item.targetSec + 10, totalVideoSeconds), tempClip)
            withContext(Dispatchers.Main) {
                progress.visibility = View.GONE
                if (ok && tempClip.exists() && tempClip.length() > 1024L) {
                    clipReady = true
                    tvInfo.text = "Playing: ${item.startStr} → ${item.endStr} (Original Quality)"
                    btnDownload.isEnabled = true; btnDownload.alpha = 1f
                    val mc = MediaController(this@SectionActivity).apply { setAnchorView(videoView) }
                    videoView.setMediaController(mc)
                    videoView.setVideoURI(Uri.fromFile(tempClip))
                    videoView.setOnPreparedListener { mp -> mp.isLooping = true; videoView.start() }
                } else {
                    tvInfo.text = "Clip load error. Fari try karo."
                }
            }
        }

        btnDownload.setOnClickListener {
            if (!clipReady) return@setOnClickListener
            handedOff = true
            try { videoView.stopPlayback() } catch (_: Exception) {}
            val outName = "Clip_${item.startStr.replace(":", "-")}_to_${item.endStr.replace(":", "-")}.mp4"
            ContextCompat.startForegroundService(this, Intent(this, TeleTrimService::class.java).apply {
                action = TeleTrimService.ACTION_SAVE_CACHED_VIDEO
                putExtra(TeleTrimService.EXTRA_FILE_PATH, tempClip.absolutePath)
                putExtra(TeleTrimService.EXTRA_FILE_NAME, outName)
            })
            dialog.dismiss()
        }

        btnClose.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            clipJob.cancel()
            try { videoView.stopPlayback() } catch (_: Exception) {}
            if (!handedOff && tempClip.exists()) tempClip.delete()
        }
        dialog.show()
    }

    private suspend fun trimTenSecToCache(startSec: Int, endSec: Int, outFile: File): Boolean {
        val dur = (endSec - startSec).coerceAtLeast(1)
        return if (selectedMethod == 0) {
            val cmd = "-y -ss $startSec -i \"$videoUrl\" -t $dur -c copy -avoid_negative_ts make_zero -movflags +faststart \"${outFile.absolutePath}\""
            val done = CompletableDeferred<Boolean>()
            FFmpegKit.executeAsync(cmd) { done.complete(ReturnCode.isSuccess(it.returnCode)) }
            done.await()
        } else {
            val extractor = MediaExtractor()
            var muxer: MediaMuxer? = null
            var started = false
            try {
                extractor.setDataSource(videoUrl, mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14)"))
                val m = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = m
                val map = HashMap<Int, Int>()
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        extractor.selectTrack(i); map[i] = m.addTrack(fmt)
                    }
                }
                if (map.isEmpty()) return false
                val startUs = startSec * 1_000_000L; val endUs = endSec * 1_000_000L
                if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                m.start(); started = true
                val buf = ByteBuffer.allocate(512 * 1024); val info = MediaCodec.BufferInfo(); var baseUs = -1L
                while (true) {
                    val idx = extractor.sampleTrackIndex; if (idx < 0) break
                    val st = extractor.sampleTime; if (st > endUs) break
                    val sz = extractor.readSampleData(buf, 0); if (sz < 0) break
                    if (baseUs < 0) baseUs = st
                    info.set(0, sz, (st - baseUs).coerceAtLeast(0L), extractor.sampleFlags)
                    map[idx]?.let { m.writeSampleData(it, buf, info) }
                    extractor.advance()
                }
                m.stop(); started = false; m.release(); extractor.release()
                true
            } catch (_: Exception) {
                try { if (started) muxer?.stop() } catch (_: Exception) {}
                try { muxer?.release() } catch (_: Exception) {}
                try { extractor.release() } catch (_: Exception) {}
                false
            }
        }
    }

    private fun formatHms(totalSec: Int): String =
        String.format(Locale.US, "%02d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)

    override fun onDestroy() {
        super.onDestroy()
        isStopped = true
        clearItemsMemory()
        scope.cancel()
    }
}

class SectionGridAdapter(
    private val items: List<SectionItem>,
    private val isPhoto: Boolean,
    private val onClick: (SectionItem) -> Unit
) : RecyclerView.Adapter<SectionGridAdapter.VH>() {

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
        if (isPhoto) {
            holder.tvTitle.text = "🖼️ ${item.labelTime}"
            holder.tvBottom.text = item.labelTime
        } else {
            holder.tvTitle.text = "📽️ ${item.labelTime}"
            holder.tvBottom.text = "${item.startStr} → ${item.endStr}"
        }
        holder.ivThumb.visibility = View.VISIBLE
        if (item.bitmap != null && !item.bitmap!!.isRecycled) {
            holder.ivThumb.setImageBitmap(item.bitmap)
            holder.tvVideoIcon.visibility = View.GONE
        } else {
            holder.ivThumb.setImageDrawable(null)
            holder.tvVideoIcon.visibility = if (isPhoto) View.GONE else View.VISIBLE
        }
        holder.itemView.setOnClickListener { onClick(item) }
    }
}
