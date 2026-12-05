package com.teletrim.app

import android.content.ContentValues
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.FileInputStream

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var etStart: EditText
    private lateinit var etEnd: EditText
    private lateinit var btnTrim: Button
    private lateinit var btnAudio: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView

    private var activeTransformer: Transformer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        etStart = findViewById(R.id.etStart)
        etEnd = findViewById(R.id.etEnd)
        btnTrim = findViewById(R.id.btnTrim)
        btnAudio = findViewById(R.id.btnAudio)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        btnTrim.setOnClickListener { startTrimVideo() }
        btnAudio.setOnClickListener { startAudioConvert() }
    }

    private fun startTrimVideo() {
        val url = etUrl.text.toString().trim()
        val startMs = parseTimeToMs(etStart.text.toString().trim())
        val endMs = parseTimeToMs(etEnd.text.toString().trim())

        if (url.isEmpty()) {
            tvStatus.text = "Pehla video ni link paste karo."
            return
        }
        if (startMs == null || endMs == null || endMs <= startMs) {
            tvStatus.text = "Sacho Start ane End time nakho (jem ke 00:10 ane 00:30)."
            return
        }

        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            )
            .build()

        val editedMediaItem = EditedMediaItem.Builder(mediaItem).build()
        val fileName = "Trim_${System.currentTimeMillis()}.mp4"
        runExport(editedMediaItem, fileName, "video/mp4", "Video trim thai rahyo chhe...")
    }

    private fun startAudioConvert() {
        val url = etUrl.text.toString().trim()
        if (url.isEmpty()) {
            tvStatus.text = "Pehla video ni link paste karo."
            return
        }

        val mediaItem = MediaItem.fromUri(url)
        val editedMediaItem = EditedMediaItem.Builder(mediaItem)
            .setRemoveVideo(true)
            .build()

        val fileName = "Audio_${System.currentTimeMillis()}.m4a"
        runExport(editedMediaItem, fileName, "audio/mp4", "Audio ma convert thai rahyu chhe...")
    }

    private fun runExport(
        editedMediaItem: EditedMediaItem,
        fileName: String,
        mimeType: String,
        loadingMessage: String
    ) {
        setBusy(true, loadingMessage)
        val tempFile = File(cacheDir, fileName)
        if (tempFile.exists()) tempFile.delete()

        val transformer = Transformer.Builder(this)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    val saved = saveToDownloads(tempFile, fileName, mimeType)
                    tempFile.delete()
                    if (saved) {
                        setBusy(false, "Thayi gayu! File Downloads folder ma save thai:\n$fileName")
                    } else {
                        setBusy(false, "File save karva ma error aavi.")
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    tempFile.delete()
                    setBusy(false, "Error: ${exportException.message}\nCheck karo ke link direct stream/download URL chhe.")
                }
            })
            .build()

        activeTransformer = transformer
        transformer.start(editedMediaItem, tempFile.absolutePath)
    }

    private fun saveToDownloads(sourceFile: File, fileName: String, mimeType: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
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
                val destFile = File(downloadsDir, fileName)
                sourceFile.copyTo(destFile, overwrite = true)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun parseTimeToMs(input: String): Long? {
        val parts = input.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            1 -> parts[0] * 1000L
            2 -> (parts[0] * 60 + parts[1]) * 1000L
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000L
            else -> null
        }
    }

    private fun setBusy(busy: Boolean, message: String) {
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        btnTrim.isEnabled = !busy
        btnAudio.isEnabled = !busy
        tvStatus.text = message
    }
}
