package com.pocketmuse.agent.ai

import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.BrainMode
import com.pocketmuse.agent.data.ProviderSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LlmResponse(
    val text: String,
    val sourceName: String,
    val modelUsed: String
)

class FreeLlmRouter(private val prefs: AppPrefs) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * Ultra-fast conversational call (~0.4-1.0s) for general questions and chat.
     * Skips tool schemas, installed app lists, and JSON formatting overhead.
     */
    suspend fun fastChat(
        systemPrompt: String,
        userPrompt: String
    ): Result<LlmResponse> = withContext(Dispatchers.IO) {
        val mode = prefs.brainMode
        if (mode == BrainMode.OFFLINE_ONLY) {
            return@withContext Result.failure(IllegalStateException("Offline-only mode active"))
        }
        val allSlots = prefs.buildFreeProviderChain()
        val slots = when (mode) {
            BrainMode.LOCAL_LLM -> allSlots.filter { it.isLocal }
            BrainMode.ONLINE_ONLY -> allSlots.filterNot { it.isLocal }
            BrainMode.AUTO -> allSlots
            BrainMode.OFFLINE_ONLY -> emptyList()
        }
        if (slots.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("No free API key configured"))
        }
        val errors = mutableListOf<String>()
        for (slot in slots) {
            val res = callOpenAiCompatible(slot, systemPrompt, userPrompt, emptyList(), maxTokens = 96)
            if (res.isSuccess) {
                prefs.lastActiveSource = slot.displayName
                return@withContext res
            } else {
                errors.add("${slot.displayName}: ${res.exceptionOrNull()?.message ?: "failed"}")
            }
        }
        Result.failure(RuntimeException(errors.joinToString(" | ")))
    }

    suspend fun chat(
        systemPrompt: String,
        userPrompt: String,
        history: List<Pair<String, String>> = emptyList()
    ): Result<LlmResponse> = withContext(Dispatchers.IO) {
        val mode = prefs.brainMode
        if (mode == BrainMode.OFFLINE_ONLY) {
            return@withContext Result.failure(IllegalStateException("Offline-only mode active"))
        }

        val allSlots = prefs.buildFreeProviderChain()
        val slots = when (mode) {
            BrainMode.LOCAL_LLM -> allSlots.filter { it.isLocal }
            BrainMode.ONLINE_ONLY -> allSlots.filterNot { it.isLocal }
            BrainMode.AUTO -> allSlots
            BrainMode.OFFLINE_ONLY -> emptyList()
        }

        if (slots.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("Koi free API key ya Local LLM server configure nahi hai.")
            )
        }

        val errors = mutableListOf<String>()
        for (slot in slots) {
            val res = callOpenAiCompatible(slot, systemPrompt, userPrompt, history)
            if (res.isSuccess) {
                prefs.lastActiveSource = slot.displayName
                return@withContext res
            } else {
                errors.add("${slot.displayName}: ${res.exceptionOrNull()?.message ?: "failed"}")
            }
        }

        Result.failure(RuntimeException(errors.joinToString(" | ")))
    }

    suspend fun testSlot(slot: ProviderSlot): Result<String> = withContext(Dispatchers.IO) {
        val res = callOpenAiCompatible(
            slot = slot,
            systemPrompt = "Reply with only: OK",
            userPrompt = "Ping",
            history = emptyList(),
            maxTokens = 20
        )
        res.map { "${slot.displayName} connected (${slot.model}): ${it.text.take(40)}" }
    }

    private fun callOpenAiCompatible(
        slot: ProviderSlot,
        systemPrompt: String,
        userPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 320
    ): Result<LlmResponse> {
        return try {
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, content) in history.takeLast(4)) {
                messages.put(JSONObject().put("role", role).put("content", content))
            }
            messages.put(JSONObject().put("role", "user").put("content", userPrompt))

            val payload = JSONObject()
                .put("model", slot.model)
                .put("messages", messages)
                .put("max_tokens", maxTokens)

            // Google docs: Gemini 3.x performs faster/better with reasoning_effort="low" and default temp
            if (slot.id == "gemini") {
                payload.put("reasoning_effort", "low")
            } else {
                payload.put("temperature", 0.25)
            }

            val reqBuilder = Request.Builder()
                .url(slot.endpointUrl)
                .post(payload.toString().toRequestBody(jsonType))
                .header("Content-Type", "application/json")

            if (slot.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${slot.apiKey}")
            }

            if (slot.id == "openrouter") {
                reqBuilder.header("HTTP-Referer", "https://pocketmuse.local")
                reqBuilder.header("X-Title", "PocketMuse Android Agent")
            }

            client.newCall(reqBuilder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val shortErr = runCatching {
                        JSONObject(body).optJSONObject("error")?.optString("message")
                    }.getOrNull()?.take(120) ?: body.take(120)
                    return Result.failure(RuntimeException("HTTP ${response.code} $shortErr"))
                }

                val root = JSONObject(body)
                val choices = root.optJSONArray("choices")
                val msg = choices?.optJSONObject(0)?.optJSONObject("message")
                val content = msg?.optString("content")?.trim().orEmpty()
                if (content.isEmpty()) {
                    return Result.failure(RuntimeException("Empty model response"))
                }

                Result.success(
                    LlmResponse(
                        text = content,
                        sourceName = slot.displayName,
                        modelUsed = root.optString("model", slot.model)
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
