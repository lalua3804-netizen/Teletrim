package com.teletrim.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.*
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale

data class SectionItem(
    val minuteIndex: Int,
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
    }

    private lateinit var tvHeader: TextView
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

        tvHeader = findViewById(R.id.tvSectionHeader)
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
            tvStatus.text = "Loading roki devama aavyu. (${items.size} items)"
        }

        fetchDurationAndBuildTabs()
    }

    private fun fetchDurationAndBuildTabs() {
        scope.launch(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoUrl, HashMap())
                val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val durationMs = durStr?.toLongOrNull() ?: 0L
                totalVideoSeconds = (durationMs / 1000L).toInt()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Error: ${e.message}"
                }
                return@launch
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }

            withContext(Dispatchers.Main) {
                if (totalVideoSeconds <= 0) {
                    tvStatus.text = "Video ni length mali nahi. Link check karo."
                    return@withContext
                }
                tvStatus.text = "Full Video: ${formatHms(totalVideoSeconds)} — Upar mathi 1 section pasand karo."
                buildFivePercentButtons()
            }
        }
    }

    private fun buildFivePercentButtons() {
        layoutPercentTabs.removeAllViews()
        val badges = listOf("1️⃣ 0-20%", "2️⃣ 40%", "3️⃣ 60%", "4️⃣ 80%", "5️⃣ 100%")

        for (i in 0 until 5) {
            val rangeStart = (totalVideoSeconds * i) / 5
            val rangeEnd = (totalVideoSeconds * (i + 1)) / 5
            val btnText = "${badges[i]}\n(${formatHms(rangeStart)} -${formatHms(rangeEnd)})"

            val btn = Button(this).apply {
                text = btnText
                isAllCaps = false
                textSize = 11f
                setPadding(20, 10, 20, 10)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(6, 4, 6, 4)
                layoutParams = lp
                setOnClickListener {
                    loadRangeLowQualityThumbnails(rangeStart, rangeEnd, badges[i])
                }
            }
            layoutPercentTabs.addView(btn)
        }
    }
    // Ultra low-quality thumbnails (160x90) -> scene olkhay ane data khub ocho vapray
    private fun loadRangeLowQualityThumbnails(rangeStartSec: Int, rangeEndSec: Int, labelBadge: String) {
        isStopped = true
        loadJob?.cancel()

        items.clear()
        adapter.notifyDataSetChanged()
        isStopped = false
        btnStopLoad.visibility = View.VISIBLE

        val startMin = rangeStartSec / 60
        val endMin = rangeEndSec / 60
        val expectedCount = (endMin - startMin + 1).coerceAtLeast(1)

        tvStatus.text = "$labelBadge low-data thumbnails load thay chhe (0 / $expectedCount)..."

        loadJob = scope.launch(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoUrl, HashMap())

                for (min in startMin..endMin) {
                    if (isStopped || !isActive) break

                    val targetSec = if (isPhotoSection) {
                        val s = min * 60 + 1
                        if (s < rangeStartSec || s > rangeEndSec || s > totalVideoSeconds) continue
                        s
                    } else {
                        val s = min * 60
                        if (s < rangeStartSec || s >= rangeEndSec || s >= totalVideoSeconds) continue
                        s
                    }

                    val thumbSec = if (isPhotoSection) targetSec else minOf(targetSec + 1, totalVideoSeconds)
                    val lowBmp = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            retriever.getScaledFrameAtTime(
                                thumbSec * 1_000_000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                160,
                                90
                            )
                        } else {
                            retriever.getFrameAtTime(thumbSec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }
                    } catch (_: Exception) {
                        null
                    }

                    val newItem = if (isPhotoSection) {
                        val lbl = formatHms(targetSec)
                        SectionItem(min, targetSec, lbl, lbl, lbl, lowBmp)
                    } else {
                        val endSec = minOf(targetSec + 10, totalVideoSeconds)
                        SectionItem(min, targetSec, formatHms(endSec), formatHms(targetSec), formatHms(endSec), lowBmp)
                    }

                    withContext(Dispatchers.Main) {
                        items.add(newItem)
                        adapter.notifyItemInserted(items.size - 1)
                        tvStatus.text = "$labelBadge: ${items.size} loaded (Tap to Preview)"
                    }
                }

                withContext(Dispatchers.Main) {
                    btnStopLoad.visibility = View.GONE
                    if (!isStopped) {
                        tvStatus.text = "$labelBadge Ready! (${items.size} items) — Tap karo Original Preview mate."
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Error: ${e.message}"
                    btnStopLoad.visibility = View.GONE
                }
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }
    }

    // ==================== 🖼️ PHOTO PREVIEW (ORIGINAL QUALITY ON TAP) ====================
    private fun showPhotoPreviewDialog(item: SectionItem) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 24, 24, 16)
        }

        val iv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 600)
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (item.bitmap != null) setImageBitmap(item.bitmap)
        }

        val progress = ProgressBar(this)
        val tvInfo = TextView(this).apply {
            text = "Original quality screenshot load thai rahyo chhe (${item.labelTime})..."
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 12)
        }

        val btnDownload = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            setBackgroundColor(0xFF00796B.toInt())
            setPadding(40, 20, 40, 20)
            isEnabled = false
            alpha = 0.5f
        }

        container.addView(iv)
        container.addView(progress)
        container.addView(tvInfo)
        container.addView(btnDownload)

        var originalBitmap: Bitmap? = null
        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setNegativeButton("Close", null)
            .create()

        val fetchJob = scope.launch(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            val fullBmp = try {
                retriever.setDataSource(videoUrl, HashMap())
                retriever.getFrameAtTime(
                    item.targetSec * 1_000_000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                )
            } catch (_: Exception) {
                null
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }

            withContext(Dispatchers.Main) {
                progress.visibility = View.GONE
                if (fullBmp != null) {
                    originalBitmap = fullBmp
                    iv.setImageBitmap(fullBmp)
                    tvInfo.text = "Original Quality Ready (${item.labelTime})"
                    btnDownload.isEnabled = true
                    btnDownload.alpha = 1f
                } else {
                    originalBitmap = item.bitmap
                    tvInfo.text = "Thumbnail Ready (${item.labelTime})"
                    btnDownload.isEnabled = item.bitmap != null
                    btnDownload.alpha = 1f
                }
            }
        }

        btnDownload.setOnClickListener {
            originalBitmap?.let { bmp ->
                savePhotoToDownloads(bmp, item.labelTime)
                dialog.dismiss()
            }
        }

        dialog.setOnDismissListener { fetchJob.cancel() }
        dialog.show()
    }
    // ==================== 📽️ VIDEO PREVIEW (10s CLIP + IN-APP PLAYER + FULL/HALF SCREEN) ====================
    private fun showVideoPlayerPreviewDialog(item: SectionItem) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF121212.toInt())
            setPadding(16, 16, 16, 16)
        }

        val playerFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 560)
            setBackgroundColor(0xFF000000.toInt())
        }

        val videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        val progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        playerFrame.addView(videoView)
        playerFrame.addView(progress)

        val tvInfo = TextView(this).apply {
            text = "10s Clip (${item.startStr} → ${item.endStr}) load thai rahi chhe..."
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 12)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val btnScreenToggle = Button(this).apply {
            text = "⛶ Full Screen"
            isAllCaps = false
            setBackgroundColor(0xFF455A64.toInt())
            setTextColor(0xFFFFFFFF.toInt())
        }

        val btnDownload = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            setBackgroundColor(0xFF1976D2.toInt())
            setPadding(36, 18, 36, 18)
            isEnabled = false
            alpha = 0.5f
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = 20
            layoutParams = lp
        }

        val btnClose = Button(this).apply {
            text = "Close"
            isAllCaps = false
            setBackgroundColor(0xFFD32F2F.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = 20
            layoutParams = lp
        }

        btnRow.addView(btnScreenToggle)
        btnRow.addView(btnDownload)
        btnRow.addView(btnClose)

        root.addView(playerFrame)
        root.addView(tvInfo)
        root.addView(btnRow)

        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .create()

        var isFullScreen = false
        btnScreenToggle.setOnClickListener {
            isFullScreen = !isFullScreen
            if (isFullScreen) {
                btnScreenToggle.text = "🗗 Half Screen"
                dialog.window?.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT
                )
                playerFrame.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            } else {
                btnScreenToggle.text = "⛶ Full Screen"
                dialog.window?.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
                )
                playerFrame.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    560
                )
            }
        }

        val tempClipFile = File(cacheDir, "PreviewClip_${System.currentTimeMillis()}.mp4")
        var clipReady = false

        val clipJob = scope.launch(Dispatchers.IO) {
            val ok = trimTenSecondToCache(item.targetSec, minOf(item.targetSec + 10, totalVideoSeconds), tempClipFile)
            withContext(Dispatchers.Main) {
                progress.visibility = View.GONE
                if (ok && tempClipFile.exists() && tempClipFile.length() > 1024L) {
                    clipReady = true
                    tvInfo.text = "Playing: ${item.startStr} → ${item.endStr} (Original Quality)"
                    btnDownload.isEnabled = true
                    btnDownload.alpha = 1f

                    val mc = MediaController(this@SectionActivity)
                    mc.setAnchorView(videoView)
                    videoView.setMediaController(mc)
                    videoView.setVideoURI(Uri.fromFile(tempClipFile))
                    videoView.setOnPreparedListener { mp ->
                        mp.isLooping = true
                        videoView.start()
                    }
                } else {
                    tvInfo.text = "Clip load karva ma error aavi. Biji method try karo."
                }
            }
        }

        btnDownload.setOnClickListener {
            if (!clipReady) return@setOnClickListener
            val outName = "Clip_${item.startStr.replace(":", "-")}_to_${item.endStr.replace(":", "-")}.mp4"
            scope.launch(Dispatchers.IO) {
                val saved = saveVideoFileToDownloads(tempClipFile, outName)
                withContext(Dispatchers.Main) {
                    if (saved) {
                        Toast.makeText(this@SectionActivity, "Downloads ma save thai: $outName", Toast.LENGTH_SHORT).show()
                        SoundPlayer.playSuccessSound(applicationContext)
                    } else {
                        Toast.makeText(this@SectionActivity, "Save karva ma error aavi.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnClose.setOnClickListener { dialog.dismiss() }

        dialog.setOnDismissListener {
            clipJob.cancel()
            try { videoView.stopPlayback() } catch (_: Exception) {}
            if (tempClipFile.exists()) tempClipFile.delete()
        }

        dialog.show()
    }

    private suspend fun trimTenSecondToCache(startSec: Int, endSec: Int, outFile: File): Boolean {
        val durSec = (endSec - startSec).coerceAtLeast(1)
        return if (selectedMethod == 0) {
            val cmd = "-y -ss $startSec -i \"$videoUrl\" -t $durSec -c copy -avoid_negative_ts make_zero -movflags +faststart \"${outFile.absolutePath}\""
            val done = CompletableDeferred<Boolean>()
            FFmpegKit.executeAsync(cmd) { session ->
                done.complete(ReturnCode.isSuccess(session.returnCode))
            }
            done.await()
        } else {
            val extractor = MediaExtractor()
            var muxer: MediaMuxer? = null
            var started = false
            try {
                extractor.setDataSource(videoUrl, emptyMap())
                val localMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = localMuxer
                val trackMap = HashMap<Int, Int>()
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        extractor.selectTrack(i)
                        trackMap[i] = localMuxer.addTrack(fmt)
                    }
                }
                if (trackMap.isEmpty()) return false
                val startUs = startSec * 1_000_000L
                val endUs = endSec * 1_000_000L
                if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                localMuxer.start()
                started = true
                val buf = ByteBuffer.allocate(512 * 1024)
                val info = MediaCodec.BufferInfo()
                var baseUs = -1L
                while (true) {
                    val idx = extractor.sampleTrackIndex
                    if (idx < 0) break
                    val st = extractor.sampleTime
                    if (st > endUs) break
                    val sz = extractor.readSampleData(buf, 0)
                    if (sz < 0) break
                    if (baseUs < 0) baseUs = st
                    info.offset = 0
                    info.size = sz
                    info.presentationTimeUs = (st - baseUs).coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    trackMap[idx]?.let { localMuxer.writeSampleData(it, buf, info) }
                    extractor.advance()
                }
                localMuxer.stop()
                started = false
                localMuxer.release()
                extractor.release()
                true
            } catch (_: Exception) {
                try { if (started) muxer?.stop() } catch (_: Exception) {}
                try { muxer?.release() } catch (_: Exception) {}
                try { extractor.release() } catch (_: Exception) {}
                false
            }
        }
    }

    private fun saveVideoFileToDownloads(sourceFile: File, fileName: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var uri: Uri? = null
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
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
                sourceFile.copyTo(File(dir, fileName), overwrite = true)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun savePhotoToDownloads(bmp: Bitmap, labelTime: String) {
        val fileName = "Shot_${labelTime.replace(":", "-")}_${System.currentTimeMillis()}.jpg"
        scope.launch(Dispatchers.IO) {
            val saved = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        true
                    } else false
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    FileOutputStream(File(dir, fileName)).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    }
                    true
                }
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) {
                val msg = if (saved) "Original Screenshot save thayo: $fileName" else "Save karva ma error aavi."
                Toast.makeText(this@SectionActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun formatHms(totalSec: Int): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    override fun onDestroy() {
        super.onDestroy()
        isStopped = true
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

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_grid_card, parent, false)
        return VH(v)
    }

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
        if (item.bitmap != null) {
            holder.ivThumb.setImageBitmap(item.bitmap)
            holder.tvVideoIcon.visibility = View.GONE
        } else {
            holder.ivThumb.setImageDrawable(null)
            holder.tvVideoIcon.visibility = if (isPhoto) View.GONE else View.VISIBLE
        }
        holder.itemView.setOnClickListener { onClick(item) }
    }
}
