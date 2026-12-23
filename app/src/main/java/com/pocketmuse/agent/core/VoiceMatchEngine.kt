package com.pocketmuse.agent.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceMatchResult(
    val hasVoice: Boolean,
    val matched: Boolean,
    val similarity: Float,
    val similarityPct: Int,
    val reason: String
)

data class VoiceEnrollInfo(
    val enrolled: Boolean,
    val sampleCount: Int,
    val consistencyPct: Int,
    val enrolledAtMs: Long
)

/**
 * Pure-Kotlin offline acoustic speaker verification ("Voice Match") for zero-crash
 * operation on HONOR 600 / Android 16 (no native C++ library required).
 *
 * Extracts a 30-dim L2-normalized voiceprint per clip:
 * - 13 MFCC means (c1..c13, excluding energy c0 for loudness invariance)
 * - 13 MFCC standard deviations
 * - Spectral centroid mean
 * - Autocorrelation pitch (F0, 75-350 Hz) mean & std
 *
 * Honest scope: Blocks most other voices, TV, and casual impersonation.
 * Not bank-grade cryptographic authentication — keep Safety Gate ON for sensitive actions.
 */
class VoiceMatchEngine(private val context: Context) {

    private val voiceprintFile = File(context.filesDir, "voiceprint.json")
    private val melFilters: Array<FloatArray> by lazy { buildMelFilterbank() }
    private val hammingWindow: FloatArray by lazy {
        FloatArray(FRAME_SIZE) { n ->
            (0.54 - 0.46 * cos(2.0 * PI * n / (FRAME_SIZE - 1))).toFloat()
        }
    }

    @Volatile
    private var cachedEmbedding: FloatArray? = null

    @Volatile
    private var cachedInfo: VoiceEnrollInfo = VoiceEnrollInfo(false, 0, 0, 0L)

    init {
        loadFromDisk()
    }

    fun isEnrolled(): Boolean = cachedEmbedding != null

    fun getEnrollInfo(): VoiceEnrollInfo = cachedInfo

    fun reset() {
        cachedEmbedding = null
        cachedInfo = VoiceEnrollInfo(false, 0, 0, 0L)
        runCatching { voiceprintFile.delete() }
    }

    /**
     * Records a mono 16kHz PCM16 clip using standard MIC (with VOICE_RECOGNITION fallback).
     */
    @SuppressLint("MissingPermission")
    suspend fun recordClip(
        durationMs: Long,
        onLevel: (Float) -> Unit = {}
    ): Result<ShortArray> = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@withContext Result.failure(SecurityException("Mic permission missing"))
        }

        val targetSamples = ((SAMPLE_RATE * durationMs) / 1000L).toInt().coerceAtLeast(SAMPLE_RATE / 2)
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            return@withContext Result.failure(IllegalStateException("AudioRecord unavailable"))
        }

        val sources = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        )
        var rec: AudioRecord? = null
        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    (minBuf * 2).coerceAtLeast(SAMPLE_RATE)
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                rec = candidate
                break
            }
            runCatching { candidate?.release() }
        }
        val activeRec = rec ?: return@withContext Result.failure(IllegalStateException("Mic busy or failed to open"))

        val out = ShortArray(targetSamples)
        val chunk = ShortArray(1600) // 100ms
        var filled = 0
        try {
            activeRec.startRecording()
            while (filled < targetSamples) {
                val want = min(chunk.size, targetSamples - filled)
                val n = activeRec.read(chunk, 0, want)
                if (n > 0) {
                    System.arraycopy(chunk, 0, out, filled, n)
                    filled += n
                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val s = chunk[i] / 32768.0
                        sumSq += s * s
                    }
                    val level = (sqrt(sumSq / n) * 5.0).toFloat().coerceIn(0f, 1f)
                    onLevel(level)
                } else if (n < 0) {
                    break
                }
            }
        } catch (t: Throwable) {
            return@withContext Result.failure(t)
        } finally {
            runCatching { activeRec.stop() }
            runCatching { activeRec.release() }
            onLevel(0f)
        }

        if (filled < SAMPLE_RATE / 3) {
            return@withContext Result.failure(IllegalStateException("Recording too short"))
        }
        Result.success(if (filled == out.size) out else out.copyOf(filled))
    }

    /**
     * Enrolls the owner's voiceprint from 2-5 short PCM16 clips.
     */
    fun enrollFromSamples(clips: List<ShortArray>): Result<VoiceEnrollInfo> {
        val embeddings = mutableListOf<FloatArray>()
        for (clip in clips) {
            val emb = extractEmbedding(clip)
            if (emb != null) embeddings.add(emb)
        }
        if (embeddings.size < 2) {
            return Result.failure(IllegalArgumentException("Kam az kam 2 clear voice clips chahiye — thoda tez aur saaf bolen."))
        }

        val dim = embeddings.first().size
        val meanVec = FloatArray(dim)
        for (e in embeddings) {
            for (i in 0 until dim) meanVec[i] += e[i]
        }
        l2Normalize(meanVec)

        // Pairwise consistency score so user knows enrollment quality
        var pairSum = 0f
        var pairCount = 0
        for (i in embeddings.indices) {
            for (j in i + 1 until embeddings.size) {
                pairSum += cosineSimilarity(embeddings[i], embeddings[j])
                pairCount++
            }
        }
        val consistencyPct = if (pairCount > 0) {
            ((pairSum / pairCount).coerceIn(0f, 1f) * 100f).toInt()
        } else 100

        val now = System.currentTimeMillis()
        val info = VoiceEnrollInfo(
            enrolled = true,
            sampleCount = embeddings.size,
            consistencyPct = consistencyPct,
            enrolledAtMs = now
        )
        saveToDisk(meanVec, info)
        cachedEmbedding = meanVec
        cachedInfo = info
        return Result.success(info)
    }

    /**
     * Compares a PCM16 clip against the enrolled owner voiceprint.
     */
    fun verify(pcm: ShortArray, threshold: Float = DEFAULT_THRESHOLD): VoiceMatchResult {
        val ref = cachedEmbedding ?: return VoiceMatchResult(
            hasVoice = true,
            matched = true,
            similarity = 1f,
            similarityPct = 100,
            reason = "Not enrolled"
        )
        val probe = extractEmbedding(pcm) ?: return VoiceMatchResult(
            hasVoice = false,
            matched = false,
            similarity = 0f,
            similarityPct = 0,
            reason = "Saaf awaz nahi mili"
        )
        val sim = cosineSimilarity(ref, probe).coerceIn(0f, 1f)
        val pct = (sim * 100f).toInt()
        val matched = sim >= threshold
        return VoiceMatchResult(
            hasVoice = true,
            matched = matched,
            similarity = sim,
            similarityPct = pct,
            reason = if (matched) "Matched ($pct%)" else "Mismatch ($pct% < ${(threshold * 100).toInt()}%)"
        )
    }

    fun hasEnoughSpeech(pcm: ShortArray): Boolean = extractEmbedding(pcm) != null

    /**
     * Extracts a 30-dim L2-normalized acoustic speaker embedding from 16kHz PCM16 audio.
     */
    fun extractEmbedding(pcm: ShortArray): FloatArray? {
        if (pcm.size < FRAME_SIZE * 4) return null

        // Convert to normalized float with mild pre-emphasis
        val signal = FloatArray(pcm.size)
        var prev = 0f
        for (i in pcm.indices) {
            val s = pcm[i] / 32768f
            signal[i] = s - PRE_EMPHASIS * prev
            prev = s
        }

        // First pass: frame RMS energies for adaptive VAD threshold
        val totalFrames = (pcm.size - FRAME_SIZE) / HOP_SIZE + 1
        if (totalFrames < 6) return null
        val energies = FloatArray(totalFrames)
        var maxRms = 0f
        for (f in 0 until totalFrames) {
            val start = f * HOP_SIZE
            var sumSq = 0f
            for (i in 0 until FRAME_SIZE) {
                val v = pcm[start + i] / 32768f
                sumSq += v * v
            }
            val rms = sqrt(sumSq / FRAME_SIZE)
            energies[f] = rms
            if (rms > maxRms) maxRms = rms
        }
        if (maxRms < 0.015f) return null // almost pure silence

        val sorted = energies.copyOf().apply { sort() }
        val noiseFloor = sorted[totalFrames / 4]
        val energyThresh = max(0.015f, max(noiseFloor * 2.1f, maxRms * 0.22f))

        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        val mag = FloatArray(FFT_SIZE / 2 + 1)
        val power = FloatArray(FFT_SIZE / 2 + 1)
        val logMel = FloatArray(NUM_MEL_BANDS)

        val featList = ArrayList<FloatArray>(totalFrames)
        val pitchList = ArrayList<Float>(totalFrames)

        for (f in 0 until totalFrames) {
            if (energies[f] < energyThresh) continue
            val start = f * HOP_SIZE

            // Window & zero-pad for 512-point FFT
            for (i in 0 until FRAME_SIZE) {
                re[i] = signal[start + i] * hammingWindow[i]
                im[i] = 0f
            }
            for (i in FRAME_SIZE until FFT_SIZE) {
                re[i] = 0f
                im[i] = 0f
            }

            fft(re, im)

            var magSum = 0f
            var weightedFreqSum = 0f
            val binHz = SAMPLE_RATE.toFloat() / FFT_SIZE
            for (k in 0..FFT_SIZE / 2) {
                val p = re[k] * re[k] + im[k] * im[k]
                power[k] = p
                val m = sqrt(p)
                mag[k] = m
                magSum += m
                weightedFreqSum += m * (k * binHz)
            }
            val centroidNorm = if (magSum > 1e-6f) {
                ((weightedFreqSum / magSum) / 4000f).coerceIn(0f, 1.5f)
            } else 0f

            // Mel filterbank energies
            for (b in 0 until NUM_MEL_BANDS) {
                val filt = melFilters[b]
                var e = 0f
                for (k in filt.indices) {
                    val w = filt[k]
                    if (w > 0f) e += w * power[k]
                }
                logMel[b] = ln(max(e, 1e-8f))
            }

            // DCT-II for MFCC c1..c13 (skip c0 volume energy) + centroid
            val frameFeat = FloatArray(NUM_MFCC + 1)
            for (m in 1..NUM_MFCC) {
                var sum = 0.0
                for (b in 0 until NUM_MEL_BANDS) {
                    sum += logMel[b] * cos(PI * m * (b + 0.5) / NUM_MEL_BANDS)
                }
                frameFeat[m - 1] = sum.toFloat()
            }
            frameFeat[NUM_MFCC] = centroidNorm
            featList.add(frameFeat)

            // Lightweight autocorrelation pitch (75-350 Hz) on raw un-emphasized frame
            val pitchHz = estimatePitchHz(pcm, start)
            if (pitchHz in 75f..350f) {
                pitchList.add((pitchHz - 75f) / (350f - 75f))
            }
        }

        if (featList.size < MIN_VOICED_FRAMES) return null

        val featDim = NUM_MFCC + 1
        val mean = FloatArray(featDim)
        for (v in featList) {
            for (i in 0 until featDim) mean[i] += v[i]
        }
        val n = featList.size.toFloat()
        for (i in 0 until featDim) mean[i] /= n

        val std = FloatArray(featDim)
        for (v in featList) {
            for (i in 0 until featDim) {
                val d = v[i] - mean[i]
                std[i] += d * d
            }
        }
        for (i in 0 until featDim) std[i] = sqrt(std[i] / n)

        val pitchMean = if (pitchList.size >= 4) pitchList.average().toFloat() else 0.45f
        val pitchStd = if (pitchList.size >= 4) {
            var s = 0f
            for (p in pitchList) {
                val d = p - pitchMean
                s += d * d
            }
            sqrt(s / pitchList.size)
        } else 0.15f

        // 30-dim weighted speaker vector: 13 MFCC mean + 13 MFCC std + centroid mean/std + pitch mean/std
        val emb = FloatArray(EMBED_DIM)
        var idx = 0
        for (i in 0 until NUM_MFCC) emb[idx++] = mean[i] * 0.25f
        for (i in 0 until NUM_MFCC) emb[idx++] = std[i] * 0.10f
        emb[idx++] = mean[NUM_MFCC] * 1.1f
        emb[idx++] = std[NUM_MFCC] * 0.4f
        emb[idx++] = pitchMean * 2.2f
        emb[idx] = pitchStd * 0.6f

        l2Normalize(emb)
        return emb
    }

    private fun estimatePitchHz(pcm: ShortArray, start: Int): Float {
        val minLag = SAMPLE_RATE / 350 // ~45 samples
        val maxLag = SAMPLE_RATE / 75  // ~213 samples
        if (start + FRAME_SIZE > pcm.size || maxLag >= FRAME_SIZE - 40) return 0f

        var zeroLag = 0f
        for (i in 0 until FRAME_SIZE - maxLag) {
            val v = pcm[start + i] / 32768f
            zeroLag += v * v
        }
        if (zeroLag < 1e-4f) return 0f

        var bestCorr = 0f
        var bestLag = 0
        for (lag in minLag..maxLag) {
            var corr = 0f
            for (i in 0 until FRAME_SIZE - maxLag) {
                corr += (pcm[start + i] / 32768f) * (pcm[start + i + lag] / 32768f)
            }
            val norm = corr / zeroLag
            if (norm > bestCorr) {
                bestCorr = norm
                bestLag = lag
            }
        }
        return if (bestCorr > 0.38f && bestLag > 0) SAMPLE_RATE.toFloat() / bestLag else 0f
    }

    private fun buildMelFilterbank(): Array<FloatArray> {
        val minMel = hzToMel(80.0)
        val maxMel = hzToMel(7600.0)
        val melPoints = DoubleArray(NUM_MEL_BANDS + 2) { i ->
            minMel + (maxMel - minMel) * i / (NUM_MEL_BANDS + 1)
        }
        val bins = IntArray(NUM_MEL_BANDS + 2) { i ->
            val hz = melToHz(melPoints[i])
            ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, FFT_SIZE / 2)
        }

        val specLen = FFT_SIZE / 2 + 1
        return Array(NUM_MEL_BANDS) { m ->
            val filt = FloatArray(specLen)
            val left = bins[m]
            val center = bins[m + 1]
            val right = bins[m + 2]
            if (center > left) {
                for (k in left until center) {
                    filt[k] = (k - left).toFloat() / (center - left)
                }
            }
            if (right > center) {
                for (k in center..right) {
                    filt[k] = (right - k).toFloat() / (right - center)
                }
            }
            filt
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)

    private fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)

    /**
     * In-place radix-2 Cooley-Tukey FFT (array length must be power of 2).
     */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang).toFloat()
            val wlenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nwRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nwRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun l2Normalize(vec: FloatArray) {
        var normSq = 0f
        for (v in vec) normSq += v * v
        val norm = sqrt(normSq)
        if (norm > 1e-6f) {
            for (i in vec.indices) vec[i] /= norm
        }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        val len = min(a.size, b.size)
        for (i in 0 until len) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-6f) dot / denom else 0f
    }

    private fun saveToDisk(vec: FloatArray, info: VoiceEnrollInfo) {
        runCatching {
            val arr = JSONArray()
            vec.forEach { arr.put(it.toDouble()) }
            val obj = JSONObject()
                .put("embedding", arr)
                .put("sampleCount", info.sampleCount)
                .put("consistencyPct", info.consistencyPct)
                .put("enrolledAtMs", info.enrolledAtMs)
            voiceprintFile.writeText(obj.toString())
        }
    }

    private fun loadFromDisk() {
        runCatching {
            if (!voiceprintFile.exists()) return
            val obj = JSONObject(voiceprintFile.readText())
            val arr = obj.optJSONArray("embedding") ?: return
            if (arr.length() != EMBED_DIM) return
            val vec = FloatArray(EMBED_DIM) { i -> arr.optDouble(i, 0.0).toFloat() }
            l2Normalize(vec)
            cachedEmbedding = vec
            cachedInfo = VoiceEnrollInfo(
                enrolled = true,
                sampleCount = obj.optInt("sampleCount", 3),
                consistencyPct = obj.optInt("consistencyPct", 0),
                enrolledAtMs = obj.optLong("enrolledAtMs", 0L)
            )
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SIZE = 400 // 25ms
        private const val HOP_SIZE = 160   // 10ms
        private const val FFT_SIZE = 512
        private const val NUM_MEL_BANDS = 26
        private const val NUM_MFCC = 13
        private const val EMBED_DIM = NUM_MFCC * 2 + 4 // 30
        private const val MIN_VOICED_FRAMES = 10
        private const val PRE_EMPHASIS = 0.97f

        const val DEFAULT_THRESHOLD = 0.80f // Balanced
        const val STRICT_THRESHOLD = 0.87f  // Strict
    }
}
