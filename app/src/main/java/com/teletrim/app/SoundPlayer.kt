package com.teletrim.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

object SoundPlayer {

    fun playSuccessSound(context: Context) {
        try {
            val wavFile = File(context.cacheDir, "teletrim_sound1.wav")
            if (!wavFile.exists()) {
                generateSound1Wav(wavFile)
            }
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp.setDataSource(wavFile.absolutePath)
            mp.setOnCompletionListener { it.release() }
            mp.setOnErrorListener { player, _, _ ->
                player.release()
                true
            }
            mp.prepare()
            mp.start()
        } catch (_: Exception) {
        }
    }

    // Sound 1: Ascending Congratulations Chime (C5 -> E5 -> G5 -> C6)
    private fun generateSound1Wav(outFile: File) {
        val sampleRate = 44100
        val totalDurationSec = 1.15
        val numSamples = (sampleRate * totalDurationSec).toInt()
        val mix = DoubleArray(numSamples)

        val notes = listOf(
            Triple(523.25, 0.00, 0.35),  // C5
            Triple(659.25, 0.13, 0.35),  // E5
            Triple(783.99, 0.26, 0.40),  // G5
            Triple(1046.50, 0.40, 0.70)  // C6
        )

        for ((freq, startSec, durSec) in notes) {
            val startIdx = (startSec * sampleRate).toInt()
            val len = (durSec * sampleRate).toInt()
            for (i in 0 until len) {
                val idx = startIdx + i
                if (idx >= numSamples) break
                val t = i.toDouble() / sampleRate
                val attack = if (t < 0.015) t / 0.015 else 1.0
                val decay = exp(-4.8 * t)
                val env = attack * decay
                val wave = 0.65 * sin(2.0 * PI * freq * t) +
                        0.25 * sin(2.0 * PI * freq * 2.0 * t) +
                        0.10 * sin(2.0 * PI * freq * 3.0 * t)
                mix[idx] += wave * env * 0.55
            }
        }

        val pcmData = ByteArray(numSamples * 2)
        val bb = ByteBuffer.wrap(pcmData).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in mix) {
            val clamped = sample.coerceIn(-1.0, 1.0)
            bb.putShort((clamped * 32767.0).toInt().toShort())
        }

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val dataSize = pcmData.size
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // Mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(dataSize)

        FileOutputStream(outFile).use { fos ->
            fos.write(header.array())
            fos.write(pcmData)
        }
    }
}
