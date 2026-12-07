package com.teletrim.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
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

    private lateinit var tvStatus: TextView
    private lateinit var btnStopLoad: Button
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_section)

        videoUrl = intent.getStringExtra(EXTRA_URL) ?: ""
        isPhotoSection = intent.getBooleanExtra(EXTRA_IS_PHOTO, true)
        selectedMethod = intent.getIntExtra(EXTRA_METHOD, 0)

        title = if (isPhotoSection) "🖼️ section (Screenshots)" else "📽️ section (10s Clips)"

        tvStatus = findViewById(R.id.tvSectionStatus)
        btnStopLoad = findViewById(R.id.btnStopLoad)
        recyclerGrid = findViewById(R.id.recyclerGrid)

        recyclerGrid.layoutManager = GridLayoutManager(this, 2)
        adapter = SectionGridAdapter(items, isPhotoSection) { item ->
            if (isPhotoSection) {
                savePhotoToDownloads(item)
            } else {
                downloadTenSecondClip(item)
            }
        }
        recyclerGrid.adapter = adapter

        btnStopLoad.setOnClickListener {
            isStopped = true
            loadJob?.cancel()
            btnStopLoad.visibility = View.GONE
            tvStatus.text = "Loading roki devama aavyu. (${items.size} items)"
        }

        startLoadingSection()
    }

    private fun startLoadingSection() {
        isStopped = false
        if (isPhotoSection) btnStopLoad.visibility = View.VISIBLE

        loadJob = scope.launch(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoUrl, HashMap())
                val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val durationMs = durStr?.toLongOrNull() ?: 0L
                val totalSeconds = (durationMs / 1000L).toInt()

                if (totalSeconds <= 0) {
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Video ni length mali nahi. Link check karo."
                        btnStopLoad.visibility = View.GONE
                    }
                    return@launch
                }

                val totalMinutes = (totalSeconds / 60) + 1

                if (!isPhotoSection) {
                    // 📽️ section: 0 data — fakt naam/time na cards banavo
                    val clipList = ArrayList<SectionItem>()
                    for (min in 0 until totalMinutes) {
                        val startSec = min * 60
                        if (startSec >= totalSeconds) break
                        val endSec = minOf(startSec + 10, totalSeconds)
                        val label = formatHms(endSec)
                        clipList.add(
                            SectionItem(
                                minuteIndex = min,
                                labelTime = label,
                                startStr = formatHms(startSec),
                                endStr = formatHms(endSec)
                            )
                        )
                    }
                    withContext(Dispatchers.Main) {
                        items.clear()
                        items.addAll(clipList)
                        adapter.notifyDataSetChanged()
                        tvStatus.text = "Total ${items.size} clips ready. Je clip par tap karsho te download thashe."
                    }
                } else {
                    // 🖼️ section: dar 1 minute na 01 second par (00:00:01, 00:01:01...) low-data keyframe screenshot
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Screenshots load thai rahya chhe (0 / $totalMinutes)..."
                    }

                    for (min in 0 until totalMinutes) {
                        if (isStopped || !isActive) break
                        val targetSec = min * 60 + 1
                        if (targetSec > totalSeconds) break

                        val timeUs = targetSec * 1_000_000L
                        val bmp = try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                                retriever.getScaledFrameAtTime(
                                    timeUs,
                                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                    320,
                                    180
                                )
                            } else {
                                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            }
                        } catch (_: Exception) {
                            null
                        }

                        val label = formatHms(targetSec)
                        val newItem = SectionItem(
                            minuteIndex = min,
                            labelTime = label,
                            startStr = label,
                            endStr = label,
                            bitmap = bmp
                        )

                        withContext(Dispatchers.Main) {
                            items.add(newItem)
                            adapter.notifyItemInserted(items.size - 1)
                            tvStatus.text = "Loaded: ${items.size} / $totalMinutes (Tap photo to save)"
                        }
                    }

                    withContext(Dispatchers.Main) {
                        btnStopLoad.visibility = View.GONE
                        if (!isStopped) {
                            tvStatus.text = "Complete! Total ${items.size} screenshots ready."
                        }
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
        val bmp = item.bitmap
        if (bmp == null) {
            Toast.makeText(this, "Photo load nathi thayo.", Toast.LENGTH_SHORT).show()
            return
        }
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
                            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        true
                    } else false
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    FileOutputStream(File(dir, fileName)).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    }
                    true
                }
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) {
                val msg = if (saved) "Photo Downloads ma save thayo: $fileName" else "Photo save karva ma error aavi."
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
            holder.ivThumb.visibility = View.VISIBLE
            holder.tvVideoIcon.visibility = View.GONE
            if (item.bitmap != null) {
                holder.ivThumb.setImageBitmap(item.bitmap)
            } else {
                holder.ivThumb.setImageDrawable(null)
            }
        } else {
            holder.tvTitle.text = "📽️ ${item.labelTime}"
            holder.tvBottom.text = "${item.startStr} → ${item.endStr}"
            holder.ivThumb.visibility = View.GONE
            holder.tvVideoIcon.visibility = View.VISIBLE
        }
        holder.itemView.setOnClickListener { onClick(item) }
    }
}
