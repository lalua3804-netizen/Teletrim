package com.teletrim.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class SectionItem(
    val minuteIndex: Int,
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
            showPreviewDialog(item)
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
                tvStatus.text = "Full Video: ${formatHms(totalVideoSeconds)} — Upar mathi koi 1 section (20%–100%) pasand karo."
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
            val btnText = "${badges[i]}\n(${formatHms(rangeStart)} - ${formatHms(rangeEnd)})"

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
                    loadRangeItems(rangeStart, rangeEnd, badges[i])
                }
            }
            layoutPercentTabs.addView(btn)
        }
    }

    private fun loadRangeItems(rangeStartSec: Int, rangeEndSec: Int, labelBadge: String) {
        isStopped = true
        loadJob?.cancel()

        items.clear()
        adapter.notifyDataSetChanged()
        isStopped = false
        btnStopLoad.visibility = View.VISIBLE

        val startMin = rangeStartSec / 60
        val endMin = rangeEndSec / 60
        val expectedCount = (endMin - startMin + 1).coerceAtLeast(1)

        tvStatus.text = "$labelBadge load thai rahyu chhe (0 / $expectedCount)..."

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
                    val bmp = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            retriever.getScaledFrameAtTime(
                                thumbSec * 1_000_000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                240,
                                135
                            )
                        } else {
                            retriever.getFrameAtTime(thumbSec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }
                    } catch (_: Exception) {
                        null
                    }

                    val newItem = if (isPhotoSection) {
                        val lbl = formatHms(targetSec)
                        SectionItem(min, lbl, lbl, lbl, bmp)
                    } else {
                        val endSec = minOf(targetSec + 10, totalVideoSeconds)
                        SectionItem(min, formatHms(endSec), formatHms(targetSec), formatHms(endSec), bmp)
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
                        tvStatus.text = "$labelBadge Complete! (${items.size} items) — Tap karo Preview mate."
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

    private fun showPreviewDialog(item: SectionItem) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(32, 32, 32, 24)
        }

        val iv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                540
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (item.bitmap != null) setImageBitmap(item.bitmap)
        }

        val tvInfo = TextView(this).apply {
            text = if (isPhotoSection) {
                "Screenshot Time: ${item.labelTime}"
            } else {
                "10s Video Clip: ${item.startStr} → ${item.endStr}"
            }
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
        }

        val btnDownload = ImageButton(this).apply {
            setImageResource(android.R.drawable.stat_sys_download)
            setBackgroundColor(0xFF1976D2.toInt())
            setPadding(40, 22, 40, 22)
            contentDescription = "Download"
        }

        container.addView(iv)
        container.addView(tvInfo)
        container.addView(btnDownload)

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setNegativeButton("Close", null)
            .create()

        btnDownload.setOnClickListener {
            dialog.dismiss()
            if (isPhotoSection) {
                savePhotoToDownloads(item)
            } else {
                downloadTenSecondClip(item)
            }
        }

        dialog.show()
    }

    private fun downloadTenSecondClip(item: SectionItem) {
        Toast.makeText(this, "${item.startStr} thi ${item.endStr} clip download sharu thai!", Toast.LENGTH_SHORT).show()
        val intent = Intent(this, TeleTrimService::class.java).apply {
            action = TeleTrimService.ACTION_START
            putExtra(TeleTrimService.EXTRA_URL, videoUrl)
            putExtra(TeleTrimService.EXTRA_IS_TRIM, true)
            putExtra(TeleTrimService.EXTRA_METHOD, selectedMethod)
            putExtra(TeleTrimService.EXTRA_FORMAT, "mp4")
            putExtra(TeleTrimService.EXTRA_START, item.startStr)
            putExtra(TeleTrimService.EXTRA_END, item.endStr)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun savePhotoToDownloads(item: SectionItem) {
        val bmp = item.bitmap ?: return
        val fileName = "Shot_${item.labelTime.replace(":", "-")}_${System.currentTimeMillis()}.jpg"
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
                            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        true
                    } else false
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    FileOutputStream(File(dir, fileName)).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    true
                }
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) {
                val msg = if (saved) "Screenshot Downloads ma save thayo: $fileName" else "Save karva ma error aavi."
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
