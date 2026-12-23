package com.pocketmuse.agent.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sqrt

/**
 * True offline, zero-beep, low-CPU wake-word engine powered by Sherpa-ONNX 2.0.4
 * Zipformer KWS (3.3M int8) + Silero VAD v5.
 * Listens for "Jarvis" / "Hey Jarvis" / "Okay Jarvis" / "Hello Jarvis" locally in <100ms.
 */
class SherpaWakeEngine(
    private val context: Context,
    private val onWakeDetected: (keyword: String) -> Unit,
    private val onBargeIn: () -> Unit
) {
    @Volatile
    private var spotter: KeywordSpotter? = null

    @Volatile
    private var vad: Vad? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var speechPlaying = false

    @Volatile
    private var pausedForExternalMic = false

    private var lastWakeAtMs = 0L
    private var lastBargeInAtMs = 0L
    private var bargeInFrames = 0

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel = _audioLevel.asStateFlow()

    private val _statusText = MutableStateFlow("Initializing...")
    val statusText = _statusText.asStateFlow()

    fun isRunning(): Boolean = running

    fun isAvailable(): Boolean = runCatching {
        context.assets.open("kws/encoder.int8.onnx").close()
        true
    }.getOrDefault(false)

    fun setSpeechPlaying(playing: Boolean) {
        speechPlaying = playing
        bargeInFrames = 0
    }

    fun setPausedForExternalMic(paused: Boolean) {
        pausedForExternalMic = paused
        if (paused) _audioLevel.value = 0f
    }

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _statusText.value = "Mic permission missing"
            return false
        }

        if (!ensureModelsLoaded()) {
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            _statusText.value = "AudioRecord unavailable"
            return false
        }
        val bufSize = (minBuf * 2).coerceAtLeast(SAMPLE_RATE)

        val record = createAudioRecord(bufSize) ?: run {
            _statusText.value = "Mic busy"
            return false
        }

        audioRecord = record
        running = true
        workerThread = Thread({ runLoop(record) }, "sherpa-kws-loop").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
        _statusText.value = "Sherpa-ONNX KWS armed (zero beep)"
        return true
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufSize: Int): AudioRecord? {
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun ensureModelsLoaded(): Boolean {
        if (spotter != null) return true
        return try {
            val kwsCfg = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "kws/encoder.int8.onnx",
                        decoder = "kws/decoder.onnx",
                        joiner = "kws/joiner.int8.onnx"
                    ),
                    tokens = "kws/tokens.txt",
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                ),
                maxActivePaths = 4,
                keywordsFile = "kws/keywords.txt",
                keywordsScore = 1.5f,
                keywordsThreshold = 0.25f,
                numTrailingBlanks = 2
            )
            spotter = KeywordSpotter(context.assets, kwsCfg)

            runCatching {
                val vadCfg = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = "vad/silero_vad_v5.onnx",
                        threshold = 0.55f,
                        minSilenceDuration = 0.45f,
                        minSpeechDuration = 0.20f,
                        windowSize = 512,
                        maxSpeechDuration = 12f
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false
                )
                vad = Vad(context.assets, vadCfg)
            }
            true
        } catch (t: Throwable) {
            _statusText.value = "KWS load failed: ${t.message}"
            false
        }
    }

    private fun runLoop(record: AudioRecord) {
        val kws = spotter ?: return
        val stream = kws.createStream()
        val shortBuf = ShortArray(CHUNK_SAMPLES)
        val floatBuf = FloatArray(CHUNK_SAMPLES)

        try {
            record.startRecording()
            while (running) {
                if (pausedForExternalMic) {
                    Thread.sleep(40L)
                    continue
                }
                val read = record.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) {
                    Thread.sleep(15L)
                    continue
                }

                var sumSq = 0.0
                for (i in 0 until read) {
                    val f = shortBuf[i] / 32768.0f
                    floatBuf[i] = f
                    sumSq += (f * f)
                }
                val rms = sqrt(sumSq / read).toFloat()
                _audioLevel.value = (rms * 5.2f).coerceIn(0f, 1f)

                val samples = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)

                // Always feed KWS so "Jarvis" works even mid-speech for instant barge-in!
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (kws.isReady(stream)) {
                    kws.decode(stream)
                }
                val hit = kws.getResult(stream).keyword.trim()
                if (hit.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    kws.reset(stream)
                    if (now - lastWakeAtMs > 1200L) {
                        lastWakeAtMs = now
                        if (speechPlaying) {
                            speechPlaying = false
                            onBargeIn()
                        }
                        onWakeDetected(hit)
                    }
                    continue
                }

                // Secondary barge-in check while speaking (loud direct voice interrupts Jarvis)
                if (speechPlaying && rms > 0.14f) {
                    val vadHit = vad?.let { v ->
                        runCatching {
                            v.acceptWaveform(samples)
                            val detected = v.isSpeechDetected()
                            if (v.empty().not()) v.clear()
                            detected
                        }.getOrDefault(false)
                    } ?: true
                    if (vadHit) {
                        bargeInFrames++
                        val now = System.currentTimeMillis()
                        if (bargeInFrames >= 5 && now - lastBargeInAtMs > 1500L) {
                            lastBargeInAtMs = now
                            bargeInFrames = 0
                            speechPlaying = false
                            onBargeIn()
                        }
                    } else {
                        bargeInFrames = 0
                    }
                } else {
                    bargeInFrames = 0
                }
            }
        } catch (_: Throwable) {
            // Stop gracefully
        } finally {
            runCatching { stream.release() }
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            }
            runCatching { record.release() }
            if (audioRecord === record) audioRecord = null
            _audioLevel.value = 0f
            running = false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        pausedForExternalMic = false
        speechPlaying = false
        val t = workerThread
        workerThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(500L) }
        }
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        _audioLevel.value = 0f
    }

    fun release() {
        stop()
        runCatching { spotter?.release() }
        spotter = null
        runCatching { vad?.release() }
        vad = null
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = 512 // 32ms per frame — ideal for Silero VAD v5
    }
}
