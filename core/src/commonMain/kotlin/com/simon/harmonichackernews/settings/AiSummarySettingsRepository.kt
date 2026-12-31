package com.simon.harmonichackernews.settings

import com.simon.harmonichackernews.network.AiSummaryProviders
import com.simon.harmonichackernews.network.CloudSummaryConfig
import com.simon.harmonichackernews.network.CloudSummaryDefaults
import com.simon.harmonichackernews.platform.CredentialIds
import com.simon.harmonichackernews.platform.CredentialStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

object AiSummaryPreferenceKeys {
    const val ENABLED = "pref_ai_summary_enabled"
    const val MODE = "pref_ai_summary_mode"
    const val BASE_URL = "pref_ai_summary_base_url"
    const val MODEL = "pref_ai_summary_model"
    const val PROVIDERS = "pref_ai_providers"
    const val SUMMARY_PROVIDER = "pref_ai_summary_provider"
    const val TRANSLATION_PROVIDER = "pref_ai_translation_provider"
    const val TRANSLATION_MODEL = "pref_ai_translation_model"
    const val TARGET_LANGUAGE = "pref_ai_article_target_language"
    const val AUTO_TRANSLATE = "pref_ai_auto_translate_article"
    const val CLOUD_COMMENTS = "pref_ai_cloud_comment_translation"
    const val DISCUSSION_SYSTEM_PROMPT = "pref_ai_discussion_system_prompt"
    const val SYSTEM_PROMPT = "pref_ai_summary_system_prompt"
    const val STREAM_RESPONSES = "pref_ai_summary_stream_responses"
    const val AUTO_SUMMARIZE_ARTICLES = "pref_ai_summary_auto_summarize_articles"
    const val GEMINI_NANO_SUMMARY_MODE = "pref_ai_summary_gemini_nano_summary_mode"
    const val ENABLE_BOLD_FORMATTING = "pref_ai_summary_enable_bold_formatting"
    const val SHOW_ADDITIONAL_INFO = "pref_debug_show_llm_summary_info"
}

enum class GeminiNanoSummaryMode(val storedValue: String) {
    SYSTEM_PROMPT("system_prompt"),
    THREE_BULLETS("three_bullets");

    companion object {
        fun fromStored(value: String?): GeminiNanoSummaryMode =
            entries.firstOrNull { it.storedValue == value } ?: SYSTEM_PROMPT
    }
}

enum class AiSummaryMode(val storedValue: String) {
    LOCAL("local"),
    CLOUD("cloud");

    companion object {
        fun fromStored(value: String?): AiSummaryMode =
            entries.firstOrNull { it.storedValue == value } ?: CLOUD
    }
}

enum class AiSummaryTextSetting { API_KEY, SYSTEM_PROMPT, DISCUSSION_SYSTEM_PROMPT }

@Serializable
data class CloudProvider(val id: String, val name: String, val baseUrl: String, val anthropic: Boolean) {
    internal val credentialId get() = if (id == "default") CredentialIds.AI_SUMMARY_API_KEY
        else CredentialIds.AI_PROVIDER_PREFIX + id
}

enum class ArticleLanguage(val label: String, val code: String) {
    SIMPLIFIED_CHINESE("简体中文", "zh-Hans"), TRADITIONAL_CHINESE("繁體中文", "zh-Hant"),
    ENGLISH("English", "en"), JAPANESE("日本語", "ja"), KOREAN("한국어", "ko"),
    FRENCH("Français", "fr"), GERMAN("Deutsch", "de"), SPANISH("Español", "es"),
    PORTUGUESE("Português", "pt"), ITALIAN("Italiano", "it"), RUSSIAN("Русский", "ru"),
}

data class AiSummarySettingsSnapshot(
    val explicitlyEnabled: Boolean?,
    val mode: AiSummaryMode,
    val providers: List<CloudProvider>,
    val summaryProvider: CloudProvider,
    val apiKey: String,
    val model: String,
    val translationProvider: CloudProvider,
    val translationModel: String,
    val translationApiKey: String,
    val targetLanguage: ArticleLanguage,
    val autoTranslate: Boolean,
    val systemPrompt: String,
    val discussionSystemPrompt: String,
    val streamResponses: Boolean,
    val autoSummarizeArticles: Boolean,
    val geminiNanoSummaryMode: GeminiNanoSummaryMode,
    val enableBoldFormatting: Boolean,
    val showAdditionalInfo: Boolean,
    val credentialsLoaded: Boolean = true,
    val cloudComments: Boolean = false,
) {
    val baseUrl get() = summaryProvider.baseUrl
    val requestModel: String get() = AiSummaryProviders.getModelForRequest(baseUrl, model)

    val cloudConfigurationComplete: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank() &&
            systemPrompt.isNotBlank()

    val translationConfigured: Boolean
        get() = mode == AiSummaryMode.CLOUD && translationProvider.baseUrl.isNotBlank() &&
            translationApiKey.isNotBlank() && translationModel.isNotBlank()

    fun configurationComplete(localConfigurationReady: Boolean): Boolean =
        if (mode == AiSummaryMode.LOCAL) localConfigurationReady else cloudConfigurationComplete

    fun enabled(localConfigurationReady: Boolean): Boolean {
        val complete = configurationComplete(localConfigurationReady)
        return complete && (explicitlyEnabled ?: complete)
    }

    val apiKeyPreview: String
        get() = if (apiKey.isBlank()) "Not set" else apiKey.take(8) + "…"
}

data class AiBaseUrlUpdate(
    val provider: AiSummaryProviders.Provider?,
    val needsDefaultModel: Boolean,
)

/** Portable persistence, validation and provider-transition rules for AI summaries. */
class AiSummarySettingsRepository(
    private val store: KeyValueStore,
    private val credentials: CredentialStore,
    changes: Flow<Unit>,
    private val credentialDispatcher: CoroutineDispatcher = Dispatchers.Default,
    val cloudAiSupported: Boolean = true,
) {
    private val credentialMutex = Mutex()
    private val apiKeyState = MutableStateFlow<Map<String, String>?>(if (cloudAiSupported) null else emptyMap())

    // v3.2.13's single endpoint is the first profile. Keep its existing Keystore slot, even
    // after adding other profiles. Never copy a secret into ordinary preferences or exports.
    private fun providers(): List<CloudProvider> {
        store.getString(AiSummaryPreferenceKeys.PROVIDERS)?.let { encoded ->
            return Json.decodeFromString<List<CloudProvider>>(encoded)
        }
        val url = store.getString(AiSummaryPreferenceKeys.BASE_URL) ?: AiSummaryProviders.defaultBaseUrl
        val name = AiSummaryProviders.getProviderForBaseUrl(url)?.label ?: "Custom"
        return listOf(CloudProvider("default", name, url, AiSummaryProviders.isAnthropicBaseUrl(url)))
    }

    /** Host restrictions also apply to restored settings, before any UI is opened. */
    val mode: AiSummaryMode
        get() = if (cloudAiSupported) {
            AiSummaryMode.fromStored(store.getString(AiSummaryPreferenceKeys.MODE))
        } else {
            AiSummaryMode.LOCAL
        }

    val modeUpdates: Flow<AiSummaryMode> = changes
        .onStart { emit(Unit) }
        .map { mode }
        .distinctUntilChanged()

    fun snapshot(): AiSummarySettingsSnapshot {
        val profiles = providers()
        val summaryId = store.getString(AiSummaryPreferenceKeys.SUMMARY_PROVIDER)
        val translationId = store.getString(AiSummaryPreferenceKeys.TRANSLATION_PROVIDER)
        val targetCode = store.getString(AiSummaryPreferenceKeys.TARGET_LANGUAGE)
        val summary = profiles.find { it.id == summaryId } ?: profiles.first()
        val translation = profiles.find { it.id == translationId } ?: summary
        val model = store.getString(AiSummaryPreferenceKeys.MODEL).orEmpty()
        val keys = apiKeyState.value
        return AiSummarySettingsSnapshot(
            providers = profiles,
            summaryProvider = summary,
            apiKey = keys?.get(summary.id).orEmpty(),
            model = model,
            translationProvider = translation,
            translationModel = store.getString(AiSummaryPreferenceKeys.TRANSLATION_MODEL) ?: model,
            translationApiKey = keys?.get(translation.id).orEmpty(),
            targetLanguage = ArticleLanguage.entries.find { it.code == targetCode } ?: ArticleLanguage.SIMPLIFIED_CHINESE,
            autoTranslate = store.getBoolean(AiSummaryPreferenceKeys.AUTO_TRANSLATE, true),
            cloudComments = cloudAiSupported && store.getBoolean(AiSummaryPreferenceKeys.CLOUD_COMMENTS, false),
            explicitlyEnabled = if (store.contains(AiSummaryPreferenceKeys.ENABLED)) {
                store.getBoolean(AiSummaryPreferenceKeys.ENABLED, false)
            } else null,
            mode = mode,
            systemPrompt = store.getString(AiSummaryPreferenceKeys.SYSTEM_PROMPT) ?: CloudSummaryDefaults.SYSTEM_PROMPT,
            discussionSystemPrompt = store.getString(AiSummaryPreferenceKeys.DISCUSSION_SYSTEM_PROMPT)
                ?.takeIf(String::isNotBlank) ?: CloudSummaryDefaults.DISCUSSION_SYSTEM_PROMPT,
            streamResponses = store.getBoolean(AiSummaryPreferenceKeys.STREAM_RESPONSES, true),
            autoSummarizeArticles = store.getBoolean(AiSummaryPreferenceKeys.AUTO_SUMMARIZE_ARTICLES, false),
            geminiNanoSummaryMode = GeminiNanoSummaryMode.fromStored(
                store.getString(AiSummaryPreferenceKeys.GEMINI_NANO_SUMMARY_MODE),
            ),
            enableBoldFormatting = store.getBoolean(AiSummaryPreferenceKeys.ENABLE_BOLD_FORMATTING, true),
            showAdditionalInfo = store.getBoolean(AiSummaryPreferenceKeys.SHOW_ADDITIONAL_INFO, false),
            credentialsLoaded = keys != null,
        )
    }

    fun setAutoTranslate(value: Boolean) = store.putBoolean(AiSummaryPreferenceKeys.AUTO_TRANSLATE, value)
    fun setCloudComments(value: Boolean) = store.putBoolean(AiSummaryPreferenceKeys.CLOUD_COMMENTS, value)
    fun setTargetLanguage(value: ArticleLanguage) = store.putString(AiSummaryPreferenceKeys.TARGET_LANGUAGE, value.code)

    fun selectModel(provider: CloudProvider, model: String, translation: Boolean) {
        val current = snapshot()
        if (provider !in current.providers || model.isBlank()) return
        store.update {
            if (translation) {
                putString(AiSummaryPreferenceKeys.TRANSLATION_PROVIDER, provider.id)
                putString(AiSummaryPreferenceKeys.TRANSLATION_MODEL, model)
            } else {
                // Pin the migrated translation choice before changing the summary assignment.
                if (current.translationModel.isNotBlank() && current.translationApiKey.isNotBlank()) {
                    putString(AiSummaryPreferenceKeys.TRANSLATION_PROVIDER, current.translationProvider.id)
                    putString(AiSummaryPreferenceKeys.TRANSLATION_MODEL, current.translationModel)
                }
                putString(AiSummaryPreferenceKeys.SUMMARY_PROVIDER, provider.id)
                putString(AiSummaryPreferenceKeys.MODEL, model)
            }
        }
    }

    suspend fun saveProvider(existing: CloudProvider?, name: String, url: String, anthropic: Boolean, key: String): Boolean {
        check(cloudAiSupported)
        ensureApiKeyLoaded()
        return withContext(credentialDispatcher) {
            credentialMutex.withLock {
                val current = snapshot()
                val profiles = current.providers
                if (existing != null && existing !in profiles) return@withLock false
                // Never pair a previous host's key with a changed URL, even across a process
                // death between writing the credential and publishing the updated preferences.
                val id = existing?.takeIf { it.baseUrl == url }?.id ?: Uuid.random().toString()
                val profile = CloudProvider(id, name, url, anthropic)
                val keys = apiKeyState.value.orEmpty()
                if (key.isNotBlank()) {
                    if (!credentials.write(profile.credentialId, key)) return@withLock false
                } else if (existing?.baseUrl != url || keys[profile.id].isNullOrBlank()) return@withLock false
                val updated = if (existing == null) profiles + profile else profiles.map { if (it == existing) profile else it }
                if (key.isNotBlank()) apiKeyState.value = keys + (profile.id to key)
                store.update {
                    putString(AiSummaryPreferenceKeys.PROVIDERS, Json.encodeToString(updated))
                    if (existing != null && existing.id != id) {
                        if (existing == current.summaryProvider) {
                            putString(AiSummaryPreferenceKeys.SUMMARY_PROVIDER, id)
                            remove(AiSummaryPreferenceKeys.MODEL)
                        }
                        if (existing == current.translationProvider) {
                            putString(AiSummaryPreferenceKeys.TRANSLATION_PROVIDER, id)
                            if (existing == current.summaryProvider) remove(AiSummaryPreferenceKeys.TRANSLATION_MODEL)
                            else putString(AiSummaryPreferenceKeys.TRANSLATION_MODEL, "")
                        }
                    }
                }
                if (existing != null && existing.id != id) {
                    apiKeyState.value = apiKeyState.value.orEmpty() - existing.id
                    credentials.remove(existing.credentialId)
                }
                true
            }
        }
    }

    suspend fun removeProvider(provider: CloudProvider): Boolean = withContext(credentialDispatcher) {
        credentialMutex.withLock {
            val current = snapshot()
            if (provider == current.summaryProvider || provider == current.translationProvider ||
                !credentials.remove(provider.credentialId)) return@withLock false
            store.putString(AiSummaryPreferenceKeys.PROVIDERS, Json.encodeToString(current.providers - provider))
            apiKeyState.value = apiKeyState.value?.minus(provider.id)
            true
        }
    }

    val updates: Flow<AiSummarySettingsSnapshot> = merge(
        changes,
        apiKeyState.filterNotNull().map { Unit },
    ).onStart {
        ensureApiKeyLoaded()
    }.map {
        snapshot()
    }.distinctUntilChanged()

    suspend fun awaitSnapshot(): AiSummarySettingsSnapshot {
        ensureApiKeyLoaded()
        return snapshot()
    }

    fun setEnabled(value: Boolean) {
        store.putBoolean(AiSummaryPreferenceKeys.ENABLED, value)
    }

    fun setMode(value: AiSummaryMode) {
        if (value == AiSummaryMode.CLOUD && !cloudAiSupported) return
        store.putString(AiSummaryPreferenceKeys.MODE, value.storedValue)
    }

    /** Select a usable built-in local provider without replacing a saved mode or enable choice. */
    fun preferLocalModeByDefault(localAvailable: Boolean) {
        if (localAvailable && !store.contains(AiSummaryPreferenceKeys.MODE)) {
            setMode(AiSummaryMode.LOCAL)
        }
    }

    fun forceCloudMode() {
        // Do not persist the cloud fallback as a user choice before local support is available.
        if (snapshot().mode == AiSummaryMode.LOCAL) setMode(AiSummaryMode.CLOUD)
    }

    fun setStreamResponses(value: Boolean) {
        store.putBoolean(AiSummaryPreferenceKeys.STREAM_RESPONSES, value)
    }

    fun setAutoSummarizeArticles(value: Boolean) {
        store.putBoolean(AiSummaryPreferenceKeys.AUTO_SUMMARIZE_ARTICLES, value)
    }

    fun setGeminiNanoSummaryMode(value: GeminiNanoSummaryMode) {
        store.putString(AiSummaryPreferenceKeys.GEMINI_NANO_SUMMARY_MODE, value.storedValue)
    }

    fun setEnableBoldFormatting(value: Boolean) {
        store.putBoolean(AiSummaryPreferenceKeys.ENABLE_BOLD_FORMATTING, value)
    }

    fun setShowAdditionalInfo(value: Boolean) {
        store.putBoolean(AiSummaryPreferenceKeys.SHOW_ADDITIONAL_INFO, value)
    }

    fun disableIfConfigurationIncomplete(
        localConfigurationReady: Boolean,
        configurationResolved: Boolean = true,
    ): Boolean {
        if (!configurationResolved) return false
        val current = snapshot()
        if (!current.credentialsLoaded) return false
        if (current.explicitlyEnabled != true || current.configurationComplete(localConfigurationReady)) {
            return false
        }
        setEnabled(false)
        return true
    }

    suspend fun text(setting: AiSummaryTextSetting): String = when (setting) {
        AiSummaryTextSetting.API_KEY -> ensureApiKeyLoaded()
        AiSummaryTextSetting.DISCUSSION_SYSTEM_PROMPT -> snapshot().discussionSystemPrompt
        AiSummaryTextSetting.SYSTEM_PROMPT -> snapshot().systemPrompt
    }

    suspend fun setText(setting: AiSummaryTextSetting, value: String): Boolean = when (setting) {
        AiSummaryTextSetting.API_KEY -> withContext(credentialDispatcher) {
            credentialMutex.withLock {
                credentials.write(CredentialIds.AI_SUMMARY_API_KEY, value).also { saved ->
                    if (saved) apiKeyState.value = apiKeyState.value.orEmpty() + ("default" to value)
                }
            }
        }
        AiSummaryTextSetting.DISCUSSION_SYSTEM_PROMPT -> {
            store.putString(AiSummaryPreferenceKeys.DISCUSSION_SYSTEM_PROMPT, value.takeIf(String::isNotBlank))
            true
        }
        AiSummaryTextSetting.SYSTEM_PROMPT -> {
            store.putString(AiSummaryPreferenceKeys.SYSTEM_PROMPT, value)
            true
        }
    }

    fun setBaseUrl(value: String): AiBaseUrlUpdate {
        val previous = snapshot()
        val oldProvider = AiSummaryProviders.getProviderForBaseUrl(previous.baseUrl)
        val newProvider = AiSummaryProviders.getProviderForBaseUrl(value)
        store.putString(AiSummaryPreferenceKeys.BASE_URL, value)
        if (newProvider != null && newProvider.id != oldProvider?.id) {
            val translated = oldProvider?.let {
                AiSummaryProviders.translateModelId(it, newProvider, previous.model)
            }.orEmpty()
            if (translated.isEmpty()) {
                store.remove(AiSummaryPreferenceKeys.MODEL)
            } else {
                store.putString(AiSummaryPreferenceKeys.MODEL, translated)
            }
        }
        return AiBaseUrlUpdate(
            provider = newProvider,
            needsDefaultModel = newProvider != null && !store.contains(AiSummaryPreferenceKeys.MODEL),
        )
    }

    fun modelForPicker(): String = snapshot().requestModel

    fun setModelForCurrentProvider(openRouterModelId: String) {
        val current = snapshot()
        store.putString(
            AiSummaryPreferenceKeys.MODEL,
            AiSummaryProviders.getModelForRequest(current.baseUrl, openRouterModelId),
        )
    }

    fun setModel(value: String) {
        store.putString(AiSummaryPreferenceKeys.MODEL, value)
    }

    fun hasModelSelection(): Boolean = store.contains(AiSummaryPreferenceKeys.MODEL)

    suspend fun clearApiKey(): Boolean = withContext(credentialDispatcher) {
        credentialMutex.withLock {
            val removed = providers().map { credentials.remove(it.credentialId) }.all { it }
            apiKeyState.value = emptyMap()
            removed
        }
    }

    suspend fun cloudConfig(): CloudSummaryConfig {
        check(cloudAiSupported) { "Cloud AI is unavailable on this platform" }
        val current = awaitSnapshot()
        return CloudSummaryConfig(
            baseUrl = current.baseUrl,
            apiKey = current.apiKey,
            model = current.model,
            anthropic = current.summaryProvider.anthropic,
            systemPrompt = current.systemPrompt,
            streamResponses = current.streamResponses,
        )
    }

    private suspend fun ensureApiKeyLoaded(): String {
        if (apiKeyState.value == null) withContext(credentialDispatcher) {
            credentialMutex.withLock {
                if (apiKeyState.value == null) apiKeyState.value = providers().associate { provider ->
                    provider.id to runCatching { credentials.read(provider.credentialId) }.getOrNull().orEmpty()
                }
            }
        }
        return apiKeyState.value?.get("default").orEmpty()
    }
}
