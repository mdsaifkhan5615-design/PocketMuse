package com.pocketmuse.agent.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Lightweight sci-fi JARVIS sound synthesizer (zero external audio files, 100% offline).
 */
object JarvisSoundFx {

    fun playWakeChime(enabled: Boolean = true) {
        if (!enabled) return
        // Crisp ascending dual-tone Arc-Reactor chime
        playToneSequence(
            listOf(
                ToneSpec(523.25, 85, 0.28),
                ToneSpec(783.99, 100, 0.30),
                ToneSpec(1046.50, 140, 0.24)
            )
        )
    }

    fun playAckChime(enabled: Boolean = true) {
        if (!enabled) return
        playToneSequence(
            listOf(
                ToneSpec(660.0, 60, 0.20),
                ToneSpec(880.0, 80, 0.22)
            )
        )
    }

    fun playAlertChime(enabled: Boolean = true) {
        if (!enabled) return
        playToneSequence(
            listOf(
                ToneSpec(440.0, 90, 0.26),
                ToneSpec(554.37, 90, 0.26),
                ToneSpec(440.0, 110, 0.24)
            )
        )
    }

    fun playRejectChime(enabled: Boolean = true) {
        if (!enabled) return
        playToneSequence(
            listOf(
                ToneSpec(320.0, 110, 0.28),
                ToneSpec(210.0, 180, 0.30)
            )
        )
    }

    private data class ToneSpec(val freqHz: Double, val durationMs: Int, val volume: Double)

    private fun playToneSequence(tones: List<ToneSpec>) {
        thread(isDaemon = true, name = "jarvis-sfx") {
            runCatching {
                val sampleRate = 24000
                val totalSamples = tones.sumOf { (sampleRate * it.durationMs) / 1000 }
                if (totalSamples <= 0) return@runCatching
                val pcm = ShortArray(totalSamples)
                var offset = 0
                for (t in tones) {
                    val count = (sampleRate * t.durationMs) / 1000
                    for (i in 0 until count) {
                        val env = if (i < 120) i / 120.0 else exp(-3.5 * i / count.toDouble())
                        val sample = sin(2.0 * PI * t.freqHz * i / sampleRate) * t.volume * env
                        pcm[offset + i] = (sample * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                    offset += count
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep((tones.sumOf { it.durationMs } + 80).toLong())
                track.stop()
                track.release()
            }
        }
    }
}
