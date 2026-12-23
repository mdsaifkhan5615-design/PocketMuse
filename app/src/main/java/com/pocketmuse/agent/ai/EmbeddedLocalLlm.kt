package com.pocketmuse.agent.ai

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.pocketmuse.agent.data.AppPrefs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LocalModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val downloadUrl: String,
    val sizeLabel: String
)

enum class LocalAiStatus {
    NOT_DOWNLOADED,
    DOWNLOADING,
    READY_UNLOADED,
    LOADING,
    LOADED,
    ERROR
}

data class LocalAiUiState(
    val status: LocalAiStatus = LocalAiStatus.NOT_DOWNLOADED,
    val modelName: String = "",
    val backendActive: String = "",
    val progressPct: Int = 0,
    val detail: String = "Local AI model abhi download nahi hua."
)

/**
 * Built-in 100% offline on-device LLM powered by Google LiteRT-LM (Apache 2.0).
 * Runs directly inside PocketMuse with no Termux, no API key, and no internet after one-time model download.
 */
class EmbeddedLocalLlm(
    private val context: Context,
    private val prefs: AppPrefs
) {
    private val modelsDir: File = File(context.filesDir, "local_models").apply { mkdirs() }
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pocketmuse-litertlm").apply { isDaemon = true }
    }
    private val llmDispatcher = executor.asCoroutineDispatcher()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var activeBackendLabel: String = ""

    @Volatile
    private var cancelDownloadFlag = false

    private val _uiState = MutableStateFlow(LocalAiUiState())
    val uiState = _uiState.asStateFlow()

    init {
        refreshStateFromDisk()
    }

    fun selectedSpec(): LocalModelSpec =
        AVAILABLE_MODELS.firstOrNull { it.id == prefs.embeddedModelId } ?: AVAILABLE_MODELS.first()

    fun modelFile(spec: LocalModelSpec = selectedSpec()): File {
        val custom = prefs.embeddedCustomModelPath
        if (custom.isNotBlank()) {
            val f = File(custom)
            if (f.exists() && f.length() > 1_000_000L) return f
        }
        return File(modelsDir, spec.fileName)
    }

    fun isModelDownloaded(spec: LocalModelSpec = selectedSpec()): Boolean {
        val f = modelFile(spec)
        return f.exists() && f.length() > 50_000_000L
    }

    fun isLoaded(): Boolean = engine != null

    fun refreshStateFromDisk() {
        val spec = selectedSpec()
        val f = modelFile(spec)
        val current = _uiState.value
        if (current.status == LocalAiStatus.DOWNLOADING || current.status == LocalAiStatus.LOADING) return

        _uiState.value = when {
            engine != null && loadedModelPath == f.absolutePath -> LocalAiUiState(
                status = LocalAiStatus.LOADED,
                modelName = f.name,
                backendActive = activeBackendLabel,
                progressPct = 100,
                detail = "Ready offline (${f.name} • $activeBackendLabel)"
            )
            f.exists() && f.length() > 50_000_000L -> {
                val mb = f.length() / (1024L * 1024L)
                LocalAiUiState(
                    status = LocalAiStatus.READY_UNLOADED,
                    modelName = f.name,
                    detail = "Downloaded (${mb} MB). 'Load Local AI' dabayein."
                )
            }
            else -> LocalAiUiState(
                status = LocalAiStatus.NOT_DOWNLOADED,
                modelName = spec.displayName,
                detail = "${spec.displayName} (${spec.sizeLabel}) ek baar download karein — phir hamesha 100% offline chalega."
            )
        }
    }

    suspend fun downloadSelectedModel(): Result<File> = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val spec = selectedSpec()
        val target = File(modelsDir, spec.fileName)
        val part = File(modelsDir, "${spec.fileName}.part")
        cancelDownloadFlag = false

        _uiState.value = LocalAiUiState(
            status = LocalAiStatus.DOWNLOADING,
            modelName = spec.displayName,
            progressPct = 0,
            detail = "Connecting to HuggingFace (${spec.sizeLabel})..."
        )

        try {
            val req = Request.Builder().url(spec.downloadUrl).build()
            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = "Download failed: HTTP ${resp.code}"
                    _uiState.value = LocalAiUiState(LocalAiStatus.ERROR, spec.displayName, detail = err)
                    return@withContext Result.failure(RuntimeException(err))
                }
                val body = resp.body ?: throw RuntimeException("Empty response body")
                val total = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(part).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelDownloadFlag) {
                                output.flush()
                                part.delete()
                                _uiState.value = LocalAiUiState(
                                    LocalAiStatus.NOT_DOWNLOADED,
                                    spec.displayName,
                                    detail = "Download cancelled."
                                )
                                return@withContext Result.failure(RuntimeException("Cancelled"))
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
                            if (pct != lastPct) {
                                lastPct = pct
                                val dlMb = downloaded / (1024L * 1024L)
                                val totMb = if (total > 0) total / (1024L * 1024L) else 0L
                                _uiState.value = LocalAiUiState(
                                    status = LocalAiStatus.DOWNLOADING,
                                    modelName = spec.displayName,
                                    progressPct = pct,
                                    detail = if (totMb > 0) "Downloading: $pct% ($dlMb / $totMb MB)" else "Downloading: $dlMb MB"
                                )
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            prefs.embeddedCustomModelPath = ""
            refreshStateFromDisk()
            Result.success(target)
        } catch (e: Exception) {
            runCatching { part.delete() }
            val msg = "Download error: ${e.message ?: "network failed"}"
            _uiState.value = LocalAiUiState(LocalAiStatus.ERROR, spec.displayName, detail = msg)
            Result.failure(e)
        }
    }

    fun cancelDownload() {
        cancelDownloadFlag = true
    }

    suspend fun loadModel(): Result<String> = withContext(llmDispatcher) {
        val spec = selectedSpec()
        val f = modelFile(spec)
        if (!f.exists() || f.length() < 50_000_000L) {
            val msg = "Model file nahi mili. Pehle Download dabayein."
            _uiState.value = LocalAiUiState(LocalAiStatus.NOT_DOWNLOADED, spec.displayName, detail = msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        if (engine != null && loadedModelPath == f.absolutePath) {
            return@withContext Result.success("Already loaded (${f.name} • $activeBackendLabel)")
        }

        closeEngineInternal()

        _uiState.value = LocalAiUiState(
            status = LocalAiStatus.LOADING,
            modelName = f.name,
            detail = "Loading ${f.name} into memory..."
        )

        runCatching { Engine.setNativeMinLogSeverity(LogSeverity.ERROR) }

        val attempts = if (prefs.embeddedUseGpu) listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())
        else listOf("CPU" to Backend.CPU())

        var lastError: Throwable? = null
        for ((label, backend) in attempts) {
            try {
                val cfg = EngineConfig(
                    modelPath = f.absolutePath,
                    backend = backend,
                    cacheDir = context.cacheDir.absolutePath
                )
                val newEngine = Engine(cfg)
                newEngine.initialize()
                // Store only after initialize() returns without throwing (Google LiteRT-LM contract)
                engine = newEngine
                loadedModelPath = f.absolutePath
                activeBackendLabel = label
                _uiState.value = LocalAiUiState(
                    status = LocalAiStatus.LOADED,
                    modelName = f.name,
                    backendActive = label,
                    progressPct = 100,
                    detail = "Ready offline (${f.name} • $label)"
                )
                return@withContext Result.success("Loaded ${f.name} on $label")
            } catch (t: Throwable) {
                lastError = t
            }
        }

        val err = "Local AI load failed: ${lastError?.message ?: "unknown error"}"
        _uiState.value = LocalAiUiState(LocalAiStatus.ERROR, f.name, detail = err)
        Result.failure(lastError ?: RuntimeException(err))
    }

    suspend fun unload() = withContext(llmDispatcher) {
        closeEngineInternal()
        refreshStateFromDisk()
    }

    suspend fun deleteModel() = withContext(llmDispatcher) {
        closeEngineInternal()
        val f = modelFile(selectedSpec())
        if (f.exists()) f.delete()
        File(modelsDir, "${selectedSpec().fileName}.part").delete()
        prefs.embeddedCustomModelPath = ""
        refreshStateFromDisk()
    }

    suspend fun generate(systemPrompt: String, userPrompt: String): Result<LlmResponse> =
        withContext(llmDispatcher) {
            val activeEngine = engine
            if (activeEngine == null) {
                if (!isModelDownloaded()) {
                    return@withContext Result.failure(IllegalStateException("Local model downloaded nahi hai"))
                }
                val loaded = loadModel()
                if (loaded.isFailure) return@withContext Result.failure(loaded.exceptionOrNull()!!)
            }

            val eng = engine ?: return@withContext Result.failure(IllegalStateException("Local AI unavailable"))
            var conversation: Conversation? = null
            try {
                val cfg = runCatching {
                    ConversationConfig(
                        systemInstruction = Contents.of(systemPrompt),
                        samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.3),
                        thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0)
                    )
                }.getOrElse {
                    ConversationConfig(
                        systemInstruction = Contents.of(systemPrompt),
                        samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.3)
                    )
                }

                conversation = eng.createConversation(cfg)
                val msg = conversation.sendMessage(userPrompt)
                val raw = msg.toString()
                    .replace(Regex("""<think>[\s\S]*?</think>"""), "")
                    .trim()
                if (raw.isEmpty()) {
                    return@withContext Result.failure(RuntimeException("Empty local AI output"))
                }
                Result.success(
                    LlmResponse(
                        text = raw,
                        sourceName = "LOCAL AI ($activeBackendLabel)",
                        modelUsed = File(loadedModelPath ?: "").name
                    )
                )
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                val c = conversation
                conversation = null
                if (c != null) runCatching { c.close() }
            }
        }

    private fun closeEngineInternal() {
        val e = engine
        engine = null
        loadedModelPath = null
        activeBackendLabel = ""
        if (e != null) {
            runCatching { e.close() }
        }
    }

    companion object {
        const val MODEL_COMPACT_ID = "qwen3_06b_compact"
        const val MODEL_PRO_ID = "qwen3_17b_compact"
        const val MODEL_STANDARD_ID = "qwen3_06b_std"

        val AVAILABLE_MODELS = listOf(
            LocalModelSpec(
                id = MODEL_COMPACT_ID,
                displayName = "Qwen3 0.6B Compact (Fast)",
                fileName = "Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
                sizeLabel = "~328 MB"
            ),
            LocalModelSpec(
                id = MODEL_PRO_ID,
                displayName = "Qwen3 1.7B Pro (Smarter • Honor 600)",
                fileName = "Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Qwen3-1.7B/resolve/main/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm",
                sizeLabel = "~932 MB"
            ),
            LocalModelSpec(
                id = MODEL_STANDARD_ID,
                displayName = "Qwen3 0.6B Standard (CPU/GPU)",
                fileName = "Qwen3-0.6B.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
                sizeLabel = "~585 MB"
            )
        )
    }
}
