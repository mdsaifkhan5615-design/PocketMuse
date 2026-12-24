package com.pocketmuse.agent.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.pocketmuse.agent.data.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * True offline, zero-beep wake-word engine powered by Sherpa-ONNX 2.0.4
 * Zipformer KWS (3.3M int8) + optional Silero VAD v5.
 *
 * v2.0.1 Hardening:
 * - Copies assets to filesDir/sherpa_kws/ and uses standard file paths (safer on Android 16 OEM ROMs)
 * - Uses synchronous SharedPreferences crash-guard flag so any native SIGABRT/exit(-1)
 *   auto-disables Sherpa-ONNX on next launch instead of boot-loop crashing the app!
 * - Always runs model loading off the Main Thread.
 */
class SherpaWakeEngine(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onWakeDetected: (keyword: String, wakePcm: ShortArray) -> Unit,
    private val onBargeIn: () -> Unit
) {
    private val pcmLock = Any()
    private val pcmRing = ShortArray(SAMPLE_RATE * 11 / 5) // 2.2s @ 16kHz
    private var pcmRingPos = 0
    private var pcmRingFilled = 0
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

    private val _statusText = MutableStateFlow("Off (Safe mode)")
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

        // If previous run died natively inside Sherpa-ONNX, auto-disable to stop crash loop!
        if (prefs.sherpaInitInProgress) {
            prefs.sherpaInitInProgress = false
            prefs.useSherpaKws = false
            prefs.sherpaDisabledReason = "Sherpa-ONNX natively closed on previous launch — switched to Safe Mic mode."
            _statusText.value = prefs.sherpaDisabledReason
            Log.w(TAG, prefs.sherpaDisabledReason)
            return false
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _statusText.value = "Mic permission missing"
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

        running = true
        _statusText.value = "Loading offline KWS..."
        workerThread = Thread({
            if (!ensureModelsLoaded()) {
                running = false
                return@Thread
            }
            val record = createAudioRecord(bufSize)
            if (record == null) {
                _statusText.value = "Mic busy"
                running = false
                return@Thread
            }
            audioRecord = record
            _statusText.value = "Sherpa-ONNX KWS armed (zero beep)"
            runLoop(record)
        }, "sherpa-kws-loop").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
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

    private fun copyAssetIfNeeded(assetPath: String, outFile: File, forceOverwrite: Boolean = false): File {
        if (!forceOverwrite && outFile.exists() && outFile.length() > 100L) return outFile
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        if (outFile.exists()) outFile.delete()
        tmp.renameTo(outFile)
        return outFile
    }

    private fun ensureModelsLoaded(): Boolean {
        if (spotter != null) return true
        // Synchronous disk commit BEFORE entering JNI native code
        prefs.sherpaInitInProgress = true
        return try {
            val baseDir = File(context.filesDir, "sherpa_kws").apply { mkdirs() }
            val enc = copyAssetIfNeeded("kws/encoder.int8.onnx", File(baseDir, "encoder.int8.onnx"))
            val dec = copyAssetIfNeeded("kws/decoder.onnx", File(baseDir, "decoder.onnx"))
            val join = copyAssetIfNeeded("kws/joiner.int8.onnx", File(baseDir, "joiner.int8.onnx"))
            val toks = copyAssetIfNeeded("kws/tokens.txt", File(baseDir, "tokens.txt"))
            // Always overwrite keywords.txt so upgraded APKs pick up tuned sensitivity & variants
            val kw = copyAssetIfNeeded("kws/keywords.txt", File(baseDir, "keywords.txt"), forceOverwrite = true)

            val kwsCfg = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = enc.absolutePath,
                        decoder = dec.absolutePath,
                        joiner = join.absolutePath
                    ),
                    tokens = toks.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                ),
                maxActivePaths = 4,
                keywordsFile = kw.absolutePath,
                keywordsScore = 1.4f,
                keywordsThreshold = 0.30f,
                numTrailingBlanks = 2
            )
            // assetManager = null -> uses standard filesystem paths!
            spotter = KeywordSpotter(null, kwsCfg)

            // Load Silero VAD v5 cleanly (optional enhancement for barge-in)
            runCatching {
                val vadFile = copyAssetIfNeeded("vad/silero_vad_v5.onnx", File(baseDir, "silero_vad_v5.onnx"))
                val vadCfg = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = vadFile.absolutePath,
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
                vad = Vad(null, vadCfg)
            }

            prefs.sherpaInitInProgress = false
            prefs.sherpaDisabledReason = ""
            true
        } catch (t: Throwable) {
            prefs.sherpaInitInProgress = false
            prefs.useSherpaKws = false
            prefs.sherpaDisabledReason = "KWS load failed: ${t.message}"
            _statusText.value = prefs.sherpaDisabledReason
            Log.e(TAG, "Sherpa-ONNX failed to initialize", t)
            false
        }
    }

    private fun runLoop(record: AudioRecord) {
        val kws = spotter ?: return
        val stream = runCatching { kws.createStream() }.getOrNull() ?: return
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
                pushPcmRing(shortBuf, read)
                val rms = sqrt(sumSq / read).toFloat()
                _audioLevel.value = (rms * 5.2f).coerceIn(0f, 1f)

                val samples = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read)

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
                        val snap = snapshotRecentPcm()
                        if (speechPlaying) {
                            speechPlaying = false
                            onBargeIn()
                        }
                        onWakeDetected(hit, snap)
                    }
                    continue
                }

                if (speechPlaying && rms > 0.14f) {
                    val vadHit = vad?.let { v ->
                        runCatching {
                            v.acceptWaveform(samples)
                            val detected = v.isSpeechDetected()
                            if (!v.empty()) v.clear()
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
        } catch (t: Throwable) {
            Log.e(TAG, "Sherpa loop stopped", t)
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

    private fun pushPcmRing(samples: ShortArray, count: Int) {
        synchronized(pcmLock) {
            for (i in 0 until count) {
                pcmRing[pcmRingPos] = samples[i]
                pcmRingPos = (pcmRingPos + 1) % pcmRing.size
                if (pcmRingFilled < pcmRing.size) pcmRingFilled++
            }
        }
    }

    private fun snapshotRecentPcm(): ShortArray {
        synchronized(pcmLock) {
            val out = ShortArray(pcmRingFilled)
            val start = if (pcmRingFilled < pcmRing.size) 0 else pcmRingPos
            for (i in 0 until pcmRingFilled) {
                out[i] = pcmRing[(start + i) % pcmRing.size]
            }
            return out
        }
    }

    fun release() {
        stop()
        runCatching { spotter?.release() }
        spotter = null
        runCatching { vad?.release() }
        vad = null
    }

    companion object {
        private const val TAG = "SherpaWakeEngine"
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = 512
    }
}
