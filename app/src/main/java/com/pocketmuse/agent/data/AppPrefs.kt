package com.pocketmuse.agent.data

import android.content.Context
import android.content.SharedPreferences
import com.pocketmuse.agent.ai.EmbeddedLocalLlm

class AppPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("pocketmuse_prefs", Context.MODE_PRIVATE)

    var brainMode: BrainMode
        get() = BrainMode.fromName(prefs.getString(KEY_BRAIN_MODE, BrainMode.AUTO.name))
        set(value) = prefs.edit().putString(KEY_BRAIN_MODE, value.name).apply()

    // Google AI Studio (Gemini Free Tier — no credit card)
    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_GEMINI_KEY, value.trim()).apply()

    var geminiModel: String
        get() = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL
        set(value) = prefs.edit().putString(KEY_GEMINI_MODEL, value.trim().ifEmpty { DEFAULT_GEMINI_MODEL }).apply()

    // Groq Free Tier — no credit card
    var groqApiKey: String
        get() = prefs.getString(KEY_GROQ_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_GROQ_KEY, value.trim()).apply()

    var groqModel: String
        get() = prefs.getString(KEY_GROQ_MODEL, DEFAULT_GROQ_MODEL) ?: DEFAULT_GROQ_MODEL
        set(value) = prefs.edit().putString(KEY_GROQ_MODEL, value.trim().ifEmpty { DEFAULT_GROQ_MODEL }).apply()

    // OpenRouter Free Models Router — no credit card
    var openRouterApiKey: String
        get() = prefs.getString(KEY_OPENROUTER_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OPENROUTER_KEY, value.trim()).apply()

    var openRouterModel: String
        get() = prefs.getString(KEY_OPENROUTER_MODEL, DEFAULT_OPENROUTER_MODEL) ?: DEFAULT_OPENROUTER_MODEL
        set(value) = prefs.edit().putString(KEY_OPENROUTER_MODEL, value.trim().ifEmpty { DEFAULT_OPENROUTER_MODEL }).apply()

    // Local OpenAI-compatible Server (e.g. Termux llama.cpp / PocketPal / Ollama)
    var localServerUrl: String
        get() = prefs.getString(KEY_LOCAL_URL, DEFAULT_LOCAL_URL) ?: DEFAULT_LOCAL_URL
        set(value) = prefs.edit().putString(KEY_LOCAL_URL, value.trim()).apply()

    var localServerModel: String
        get() = prefs.getString(KEY_LOCAL_MODEL, DEFAULT_LOCAL_MODEL) ?: DEFAULT_LOCAL_MODEL
        set(value) = prefs.edit().putString(KEY_LOCAL_MODEL, value.trim()).apply()

    var localServerEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOCAL_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCAL_ENABLED, value).apply()

    // Custom OpenAI-compatible free provider (Cloudflare Workers AI, SambaNova, etc.)
    var customUrl: String
        get() = prefs.getString(KEY_CUSTOM_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_URL, value.trim()).apply()

    var customApiKey: String
        get() = prefs.getString(KEY_CUSTOM_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_KEY, value.trim()).apply()

    var customModel: String
        get() = prefs.getString(KEY_CUSTOM_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_MODEL, value.trim()).apply()

    // Safety & UX
    var safetyGateEnabled: Boolean
        get() = prefs.getBoolean(KEY_SAFETY_GATE, true)
        set(value) = prefs.edit().putBoolean(KEY_SAFETY_GATE, value).apply()

    var voiceReplyEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_REPLY, true)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_REPLY, value).apply()

    // J.A.R.V.I.S. Wake Word & Voice Settings
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_ENABLED, value).apply()

    var wakePhrasesCsv: String
        get() = prefs.getString(KEY_WAKE_PHRASES, DEFAULT_WAKE_PHRASES) ?: DEFAULT_WAKE_PHRASES
        set(value) = prefs.edit().putString(KEY_WAKE_PHRASES, value.trim().ifEmpty { DEFAULT_WAKE_PHRASES }).apply()

    var jarvisSfxEnabled: Boolean
        get() = prefs.getBoolean(KEY_JARVIS_SFX, true)
        set(value) = prefs.edit().putBoolean(KEY_JARVIS_SFX, value).apply()

    var voicePitch: Float
        get() = prefs.getFloat(KEY_VOICE_PITCH, 1.02f)
        set(value) = prefs.edit().putFloat(KEY_VOICE_PITCH, value.coerceIn(0.8f, 1.3f)).apply()

    var voiceRate: Float
        get() = prefs.getFloat(KEY_VOICE_RATE, 1.12f)
        set(value) = prefs.edit().putFloat(KEY_VOICE_RATE, value.coerceIn(0.8f, 1.5f)).apply()

    var voiceLangTag: String
        get() = prefs.getString(KEY_VOICE_LANG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_VOICE_LANG, value.trim()).apply()

    var offlineVoiceName: String
        get() = prefs.getString(KEY_OFFLINE_VOICE_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OFFLINE_VOICE_NAME, value.trim()).apply()

    var useGeminiTts: Boolean
        get() = prefs.getBoolean(KEY_USE_GEMINI_TTS, true)
        set(value) = prefs.edit().putBoolean(KEY_USE_GEMINI_TTS, value).apply()

    var useGeminiLive: Boolean
        get() = prefs.getBoolean(KEY_USE_GEMINI_LIVE, true)
        set(value) = prefs.edit().putBoolean(KEY_USE_GEMINI_LIVE, value).apply()

    var geminiLiveModel: String
        get() = prefs.getString(KEY_GEMINI_LIVE_MODEL, DEFAULT_GEMINI_LIVE_MODEL) ?: DEFAULT_GEMINI_LIVE_MODEL
        set(value) = prefs.edit().putString(KEY_GEMINI_LIVE_MODEL, value.trim().ifEmpty { DEFAULT_GEMINI_LIVE_MODEL }).apply()

    var geminiTtsModel: String
        get() = prefs.getString(KEY_GEMINI_TTS_MODEL, DEFAULT_GEMINI_TTS_MODEL) ?: DEFAULT_GEMINI_TTS_MODEL
        set(value) = prefs.edit().putString(KEY_GEMINI_TTS_MODEL, value.trim().ifEmpty { DEFAULT_GEMINI_TTS_MODEL }).apply()

    // Default friendly & fast JARVIS voice
    var geminiTtsVoice: String
        get() = prefs.getString(KEY_GEMINI_TTS_VOICE, "Puck") ?: "Puck"
        set(value) = prefs.edit().putString(KEY_GEMINI_TTS_VOICE, value.trim().ifEmpty { "Puck" }).apply()

    var useSherpaKws: Boolean
        get() = prefs.getBoolean(KEY_USE_SHERPA_KWS, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_SHERPA_KWS, value).apply()

    // Synchronous commit flag: detects native SIGABRT/exit(-1) inside Sherpa-ONNX
    var sherpaInitInProgress: Boolean
        get() = prefs.getBoolean(KEY_SHERPA_INIT_GUARD, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SHERPA_INIT_GUARD, value).commit()
        }

    var sherpaDisabledReason: String
        get() = prefs.getString(KEY_SHERPA_DISABLED_REASON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SHERPA_DISABLED_REASON, value).apply()

    var voiceConfirmEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_CONFIRM, true)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_CONFIRM, value).apply()

    var speakerphoneCalls: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER_CALLS, true)
        set(value) = prefs.edit().putBoolean(KEY_SPEAKER_CALLS, value).apply()

    var overlayOrbEnabled: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_ORB, false)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY_ORB, value).apply()

    var selfImproveEnabled: Boolean
        get() = prefs.getBoolean(KEY_SELF_IMPROVE, true)
        set(value) = prefs.edit().putBoolean(KEY_SELF_IMPROVE, value).apply()

    // Voice Match speaker lock + direct reply while app is open
    var voiceMatchEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_MATCH_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_MATCH_ENABLED, value).apply()

    var voiceMatchStrict: Boolean
        get() = prefs.getBoolean(KEY_VOICE_MATCH_STRICT, false)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_MATCH_STRICT, value).apply()

    var voiceMatchThreshold: Float
        get() = prefs.getFloat(KEY_VOICE_MATCH_THRESHOLD, 0.80f)
        set(value) = prefs.edit().putFloat(KEY_VOICE_MATCH_THRESHOLD, value.coerceIn(0.35f, 0.95f)).apply()

    // Synchronous commit flag: detects native SIGABRT/exit(-1) inside sherpa-onnx speaker extractor
    var speakerModelInitInProgress: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER_INIT_GUARD, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SPEAKER_INIT_GUARD, value).commit()
        }

    var speakerModelDisabledReason: String
        get() = prefs.getString(KEY_SPEAKER_DISABLED_REASON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SPEAKER_DISABLED_REASON, value).apply()

    var liveAutoPrewarm: Boolean
        get() = prefs.getBoolean(KEY_LIVE_AUTO_PREWARM, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_AUTO_PREWARM, value).apply()

    var screenOffWakeLock: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_OFF_WAKELOCK, true)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_OFF_WAKELOCK, value).apply()

    var directReplyInApp: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_REPLY_IN_APP, false)
        set(value) = prefs.edit().putBoolean(KEY_DIRECT_REPLY_IN_APP, value).apply()

    var userCity: String
        get() = prefs.getString(KEY_USER_CITY, "Dubai") ?: "Dubai"
        set(value) = prefs.edit().putString(KEY_USER_CITY, value.trim().ifEmpty { "Dubai" }).apply()

    var newsRegion: String
        get() = prefs.getString(KEY_NEWS_REGION, "AE") ?: "AE"
        set(value) = prefs.edit().putString(KEY_NEWS_REGION, value.trim().uppercase().ifEmpty { "AE" }).apply()

    var preferOfflineSpeech: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_SPEECH, false)
        set(value) = prefs.edit().putBoolean(KEY_OFFLINE_SPEECH, value).apply()

    var backgroundServiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_BG_SERVICE, true)
        set(value) = prefs.edit().putBoolean(KEY_BG_SERVICE, value).apply()

    var batteryAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_ALERT, true)
        set(value) = prefs.edit().putBoolean(KEY_BATTERY_ALERT, value).apply()

    var whatsappAutoAnnounce: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_AUTO_ANNOUNCE, true)
        set(value) = prefs.edit().putBoolean(KEY_WHATSAPP_AUTO_ANNOUNCE, value).apply()

    // Built-in Offline Local AI (Google LiteRT-LM)
    var embeddedModelId: String
        get() = prefs.getString(KEY_EMBEDDED_MODEL_ID, EmbeddedLocalLlm.MODEL_COMPACT_ID) ?: EmbeddedLocalLlm.MODEL_COMPACT_ID
        set(value) = prefs.edit().putString(KEY_EMBEDDED_MODEL_ID, value).apply()

    var embeddedCustomModelPath: String
        get() = prefs.getString(KEY_EMBEDDED_CUSTOM_PATH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_EMBEDDED_CUSTOM_PATH, value.trim()).apply()

    var embeddedUseGpu: Boolean
        get() = prefs.getBoolean(KEY_EMBEDDED_USE_GPU, false)
        set(value) = prefs.edit().putBoolean(KEY_EMBEDDED_USE_GPU, value).apply()

    var lastActiveSource: String
        get() = prefs.getString(KEY_LAST_SOURCE, "OFFLINE") ?: "OFFLINE"
        set(value) = prefs.edit().putString(KEY_LAST_SOURCE, value).apply()

    var lastReviewSummary: String
        get() = prefs.getString(KEY_LAST_REVIEW, "Abhi tak koi nightly review run nahi hua.") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_REVIEW, value).apply()

    var cachedWeatherJson: String
        get() = prefs.getString(KEY_CACHED_WEATHER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CACHED_WEATHER, value).apply()

    var cachedNewsText: String
        get() = prefs.getString(KEY_CACHED_NEWS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CACHED_NEWS, value).apply()

    var cachedNewsTimeMs: Long
        get() = prefs.getLong(KEY_CACHED_NEWS_TIME, 0L)
        set(value) = prefs.edit().putLong(KEY_CACHED_NEWS_TIME, value).apply()

    fun buildFreeProviderChain(): List<ProviderSlot> {
        val slots = mutableListOf<ProviderSlot>()
        if (localServerEnabled && localServerUrl.isNotBlank()) {
            slots.add(
                ProviderSlot(
                    id = "local_llm",
                    displayName = "LOCAL LLM",
                    endpointUrl = normalizeChatUrl(localServerUrl),
                    apiKey = "local",
                    model = localServerModel.ifBlank { "local-model" },
                    isLocal = true
                )
            )
        }
        if (geminiApiKey.isNotBlank()) {
            slots.add(
                ProviderSlot(
                    id = "gemini",
                    displayName = "GEMINI FREE",
                    endpointUrl = GEMINI_OPENAI_URL,
                    apiKey = geminiApiKey,
                    model = geminiModel
                )
            )
        }
        if (groqApiKey.isNotBlank()) {
            slots.add(
                ProviderSlot(
                    id = "groq",
                    displayName = "GROQ FREE",
                    endpointUrl = GROQ_OPENAI_URL,
                    apiKey = groqApiKey,
                    model = groqModel
                )
            )
        }
        if (openRouterApiKey.isNotBlank()) {
            slots.add(
                ProviderSlot(
                    id = "openrouter",
                    displayName = "OPENROUTER FREE",
                    endpointUrl = OPENROUTER_OPENAI_URL,
                    apiKey = openRouterApiKey,
                    model = openRouterModel
                )
            )
        }
        if (customUrl.isNotBlank() && customModel.isNotBlank()) {
            slots.add(
                ProviderSlot(
                    id = "custom",
                    displayName = "CUSTOM API",
                    endpointUrl = normalizeChatUrl(customUrl),
                    apiKey = customApiKey,
                    model = customModel
                )
            )
        }
        return slots
    }

    fun hasAnyOnlineKey(): Boolean =
        geminiApiKey.isNotBlank() || groqApiKey.isNotBlank() ||
            openRouterApiKey.isNotBlank() || (customUrl.isNotBlank() && customModel.isNotBlank())

    companion object {
        const val GEMINI_OPENAI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
        const val GROQ_OPENAI_URL = "https://api.groq.com/openai/v1/chat/completions"
        const val OPENROUTER_OPENAI_URL = "https://openrouter.ai/api/v1/chat/completions"

        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-live-1"
        const val DEFAULT_GROQ_MODEL = "openai/gpt-oss-20b"
        const val DEFAULT_OPENROUTER_MODEL = "openrouter/free"
        const val DEFAULT_LOCAL_URL = "http://127.0.0.1:8080/v1/chat/completions"
        const val DEFAULT_LOCAL_MODEL = "gemma-3-1b-it"
        const val DEFAULT_GEMINI_TTS_MODEL = "gemini-3.8-flash-lite-tts"
        const val DEFAULT_WAKE_PHRASES = "hey jarvis, jarvis, okay jarvis, ok jarvis, hello jarvis, jarvice, jarvish, jarves, javis, sun jarvis, utho jarvis, جاروس"

        private const val KEY_BRAIN_MODE = "brain_mode"
        private const val KEY_GEMINI_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_GROQ_KEY = "groq_api_key"
        private const val KEY_GROQ_MODEL = "groq_model"
        private const val KEY_OPENROUTER_KEY = "openrouter_api_key"
        private const val KEY_OPENROUTER_MODEL = "openrouter_model"
        private const val KEY_LOCAL_URL = "local_server_url"
        private const val KEY_LOCAL_MODEL = "local_server_model"
        private const val KEY_LOCAL_ENABLED = "local_server_enabled"
        private const val KEY_CUSTOM_URL = "custom_url"
        private const val KEY_CUSTOM_KEY = "custom_api_key"
        private const val KEY_CUSTOM_MODEL = "custom_model"
        private const val KEY_SAFETY_GATE = "safety_gate_enabled"
        private const val KEY_VOICE_REPLY = "voice_reply_enabled"
        private const val KEY_WAKE_ENABLED = "wake_word_enabled"
        private const val KEY_WAKE_PHRASES = "wake_phrases_csv"
        private const val KEY_JARVIS_SFX = "jarvis_sfx_enabled"
        private const val KEY_VOICE_PITCH = "voice_pitch"
        private const val KEY_VOICE_RATE = "voice_rate"
        private const val KEY_VOICE_LANG = "voice_lang_tag"
        private const val KEY_OFFLINE_VOICE_NAME = "offline_voice_name"
        private const val KEY_USE_GEMINI_TTS = "use_gemini_tts"
        private const val KEY_USE_GEMINI_LIVE = "use_gemini_live"
        private const val KEY_GEMINI_LIVE_MODEL = "gemini_live_model_v2"
        private const val KEY_GEMINI_TTS_MODEL = "gemini_tts_model"
        private const val KEY_GEMINI_TTS_VOICE = "gemini_tts_voice"
        private const val KEY_USE_SHERPA_KWS = "use_sherpa_kws_v2"
        private const val KEY_SHERPA_INIT_GUARD = "sherpa_init_guard"
        private const val KEY_SHERPA_DISABLED_REASON = "sherpa_disabled_reason"
        private const val KEY_VOICE_CONFIRM = "voice_confirm_enabled"
        private const val KEY_SPEAKER_CALLS = "speakerphone_calls"
        private const val KEY_OVERLAY_ORB = "overlay_orb_enabled"
        private const val KEY_SELF_IMPROVE = "self_improve_enabled"
        private const val KEY_VOICE_MATCH_ENABLED = "voice_match_enabled"
        private const val KEY_VOICE_MATCH_STRICT = "voice_match_strict"
        private const val KEY_VOICE_MATCH_THRESHOLD = "voice_match_threshold"
        private const val KEY_SPEAKER_INIT_GUARD = "speaker_model_init_guard"
        private const val KEY_SPEAKER_DISABLED_REASON = "speaker_model_disabled_reason"
        private const val KEY_LIVE_AUTO_PREWARM = "live_auto_prewarm"
        private const val KEY_SCREEN_OFF_WAKELOCK = "screen_off_wakelock"
        private const val KEY_DIRECT_REPLY_IN_APP = "direct_reply_in_app_v2"
        private const val KEY_USER_CITY = "user_city"
        private const val KEY_NEWS_REGION = "news_region"
        private const val KEY_OFFLINE_SPEECH = "prefer_offline_speech"
        private const val KEY_BG_SERVICE = "background_service_enabled"
        private const val KEY_BATTERY_ALERT = "battery_alert_enabled"
        private const val KEY_WHATSAPP_AUTO_ANNOUNCE = "whatsapp_auto_announce"
        private const val KEY_EMBEDDED_MODEL_ID = "embedded_model_id"
        private const val KEY_EMBEDDED_CUSTOM_PATH = "embedded_custom_path"
        private const val KEY_EMBEDDED_USE_GPU = "embedded_use_gpu"
        private const val KEY_LAST_SOURCE = "last_active_source"
        private const val KEY_LAST_REVIEW = "last_review_summary"
        private const val KEY_CACHED_WEATHER = "cached_weather_json"
        private const val KEY_CACHED_NEWS = "cached_news_text"
        private const val KEY_CACHED_NEWS_TIME = "cached_news_time_ms"

        fun normalizeChatUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return when {
                trimmed.endsWith("/chat/completions") -> trimmed
                trimmed.endsWith("/v1") -> "$trimmed/chat/completions"
                trimmed.endsWith("/openai") -> "$trimmed/chat/completions"
                else -> "$trimmed/v1/chat/completions"
            }
        }
    }
}
