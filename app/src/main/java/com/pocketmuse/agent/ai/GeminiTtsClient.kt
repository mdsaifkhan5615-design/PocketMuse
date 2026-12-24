package com.pocketmuse.agent.ai

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Base64
import com.pocketmuse.agent.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Studio-quality FREE neural TTS via Google Gemini 3.8 Flash-Lite TTS (free tier, no credit card).
 * Uses the user's existing free Google AI Studio key, caches short clips locally for instant offline replay,
 * and falls back smoothly to Android TTS if no key or offline.
 */
class GeminiTtsClient(
    private val context: Context,
    private val prefs: AppPrefs
) {
    private val cacheDir = File(context.cacheDir, "gemini_tts_cache").apply { mkdirs() }
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    fun canUseCloudTts(): Boolean =
        prefs.useGeminiTts && prefs.geminiApiKey.isNotBlank()

    suspend fun speak(
        text: String,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onDone()
            return
        }
        val voice = prefs.geminiTtsVoice.ifBlank { "Puck" }
        val cacheFile = File(cacheDir, "${sha256("$voice|$clean")}.wav")

        val audioFile = if (cacheFile.exists() && cacheFile.length() > 1000L) {
            cacheFile
        } else {
            val fetched = fetchWav(clean, voice, cacheFile)
            if (fetched.isFailure) {
                onError(fetched.exceptionOrNull()?.message ?: "TTS fetch failed")
                return
            }
            cacheFile
        }

        withContext(Dispatchers.Main) {
            try {
                stop()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(audioFile.absolutePath)
                    setOnPreparedListener {
                        onStart()
                        start()
                    }
                    setOnCompletionListener {
                        releaseQuietly()
                        onDone()
                    }
                    setOnErrorListener { _, what, extra ->
                        releaseQuietly()
                        onError("MediaPlayer error $what/$extra")
                        true
                    }
                    prepareAsync()
                }
                mediaPlayer = mp
            } catch (t: Throwable) {
                releaseQuietly()
                onError(t.message ?: "TTS playback failed")
            }
        }
    }

    fun stop() {
        releaseQuietly()
    }

    private fun releaseQuietly() {
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.release() }
        }
    }

    private suspend fun fetchWav(text: String, voiceName: String, outFile: File): Result<File> =
        withContext(Dispatchers.IO) {
            try {
                val apiKey = prefs.geminiApiKey.trim()
                if (apiKey.isEmpty()) return@withContext Result.failure(IllegalStateException("No Gemini key"))

                val url = "https://generativelanguage.googleapis.com/v1beta/models/${prefs.geminiTtsModel}:generateContent"
                val part = JSONObject()
                    .put("text", text)
                    .put(
                        "speechMetadata",
                        JSONObject().put("style", "friendly, warm, upbeat, fast natural conversational assistant")
                    )
                val payload = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(part))))
                    .put(
                        "generationConfig",
                        JSONObject()
                            .put("responseModalities", JSONArray().put("AUDIO"))
                            .put(
                                "speechConfig",
                                JSONObject().put(
                                    "voiceConfig",
                                    JSONObject().put(
                                        "prebuiltVoiceConfig",
                                        JSONObject().put("voiceName", voiceName)
                                    )
                                )
                            )
                    )

                val req = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", apiKey)
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody(jsonType))
                    .build()

                client.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(RuntimeException("HTTP ${resp.code}"))
                    }
                    val root = JSONObject(bodyStr)
                    val inlineData = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optJSONObject("inlineData")
                        ?: return@withContext Result.failure(RuntimeException("No audio in response"))

                    val b64 = inlineData.optString("data")
                    val mime = inlineData.optString("mimeType").lowercase()
                    if (b64.isBlank()) return@withContext Result.failure(RuntimeException("Empty audio data"))

                    val rawBytes = Base64.decode(b64, Base64.DEFAULT)
                    val wavBytes = if (rawBytes.size >= 4 &&
                        rawBytes[0] == 'R'.code.toByte() &&
                        rawBytes[1] == 'I'.code.toByte() &&
                        rawBytes[2] == 'F'.code.toByte() &&
                        rawBytes[3] == 'F'.code.toByte()
                    ) {
                        rawBytes
                    } else if (mime.contains("l16") || mime.contains("pcm") || mime.contains("raw")) {
                        wrapPcm16ToWav(rawBytes, sampleRate = 24000, channels = 1)
                    } else {
                        rawBytes
                    }

                    // Keep cache bounded to avoid filling phone storage
                    trimCacheIfNeeded()
                    FileOutputStream(outFile).use { it.write(wavBytes) }
                    Result.success(outFile)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun wrapPcm16ToWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val byteRate = sampleRate * channels * 2
        val totalDataLen = pcm.size + 36
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeIntLE(header, 4, totalDataLen)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeIntLE(header, 16, 16)
        writeShortLE(header, 20, 1)
        writeShortLE(header, 22, channels.toShort())
        writeIntLE(header, 24, sampleRate)
        writeIntLE(header, 28, byteRate)
        writeShortLE(header, 32, (channels * 2).toShort())
        writeShortLE(header, 34, 16)
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        writeIntLE(header, 40, pcm.size)
        return header + pcm
    }

    private fun writeIntLE(buf: ByteArray, offset: Int, v: Int) {
        buf[offset] = (v and 0xff).toByte()
        buf[offset + 1] = ((v shr 8) and 0xff).toByte()
        buf[offset + 2] = ((v shr 16) and 0xff).toByte()
        buf[offset + 3] = ((v shr 24) and 0xff).toByte()
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, v: Short) {
        val i = v.toInt()
        buf[offset] = (i and 0xff).toByte()
        buf[offset + 1] = ((i shr 8) and 0xff).toByte()
    }

    private fun trimCacheIfNeeded() {
        val files = cacheDir.listFiles()?.sortedBy { it.lastModified() } ?: return
        if (files.size > 40) {
            files.take(files.size - 30).forEach { it.delete() }
        }
    }

    private fun sha256(s: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(24)
    }

    companion object {
        val VOICE_OPTIONS = listOf(
            "Puck" to "Puck (Friendly & Fast Male • Default)",
            "Charon" to "Charon (Calm Deep Male)",
            "Orus" to "Orus (Firm Crisp Male)",
            "Iapetus" to "Iapetus (Clear Male)",
            "Algieba" to "Algieba (Smooth Male)",
            "Kore" to "Kore (Crisp Friendly Female)",
            "Sulafat" to "Sulafat (Warm Female)"
        )
    }
}
