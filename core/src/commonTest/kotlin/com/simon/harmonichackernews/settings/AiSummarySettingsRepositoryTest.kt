package com.simon.harmonichackernews.settings

import com.simon.harmonichackernews.network.AiSummaryProviders
import com.simon.harmonichackernews.network.CloudSummaryDefaults
import com.simon.harmonichackernews.platform.CredentialIds
import com.simon.harmonichackernews.platform.CredentialStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class AiSummarySettingsRepositoryTest {
    @Test
    fun legacyProfileDefaultsToBothUsesAndAssignmentsRemainIndependentAfterRestart() = runTest {
        val store = TestKeyValueStore(mapOf(
            AiSummaryPreferenceKeys.BASE_URL to AiSummaryProviders.ANTHROPIC.baseUrl,
            AiSummaryPreferenceKeys.MODEL to "old-model",
        ))
        val credentials = TestCredentialStore(mapOf(CredentialIds.AI_SUMMARY_API_KEY to "original-key"))
        fun reopen() = AiSummarySettingsRepository(store, credentials, emptyFlow())
        val repository = reopen()
        val original = repository.awaitSnapshot()
        assertTrue(original.summaryProvider.anthropic)
        assertEquals(original.providers.single(), original.translationProvider)
        assertEquals("original-key", original.translationApiKey)
        assertEquals("old-model", original.translationModel)
        assertTrue(original.autoTranslate)
        assertEquals(ArticleLanguage.SIMPLIFIED_CHINESE, original.targetLanguage)
        assertTrue(repository.saveProvider(null, "Gateway", "https://gateway.test/v1", false, "second-key"))
        assertFalse(store.getString(AiSummaryPreferenceKeys.PROVIDERS)!!.contains("second-key"))
        val second = repository.snapshot().providers.last()
        repository.selectModel(second, "large", translation = false)
        val changed = reopen().awaitSnapshot()
        assertEquals("old-model", changed.translationModel)
        assertEquals("original-key", changed.translationApiKey)
        assertEquals("second-key", changed.apiKey)
        assertEquals("large", changed.model)
        assertFalse(repository.removeProvider(original.summaryProvider))
        repository.selectModel(second, "cheap", translation = true)
        repository.setTargetLanguage(ArticleLanguage.JAPANESE)
        repository.setAutoTranslate(false)
        assertTrue(repository.removeProvider(original.summaryProvider))
        assertNull(credentials.read(CredentialIds.AI_SUMMARY_API_KEY))
        val final = reopen().awaitSnapshot()
        assertEquals("cheap", final.translationModel)
        assertEquals("large", final.model)
        assertEquals("second-key", final.translationApiKey)
        assertFalse(final.autoTranslate)
        assertEquals(ArticleLanguage.JAPANESE, final.targetLanguage)
    }

    @Test
    fun changingAnEndpointRequiresANewKeyAndResetsOnlyItsModel() = runTest {
        val store = TestKeyValueStore(mapOf(AiSummaryPreferenceKeys.MODEL to "old-model"))
        val credentials = TestCredentialStore(mapOf(CredentialIds.AI_SUMMARY_API_KEY to "original-key"))
        val repository = AiSummarySettingsRepository(store, credentials, emptyFlow())
        val original = repository.awaitSnapshot().summaryProvider
        assertTrue(repository.saveProvider(null, "Other", "https://other.test", false, "other-key"))
        repository.selectModel(repository.snapshot().providers.last(), "small", translation = true)
        assertFalse(repository.saveProvider(original, "New", "https://new.test", true, ""))
        assertEquals(original.baseUrl, repository.cloudConfig().baseUrl)
        assertTrue(repository.saveProvider(original, "New", "https://new.test", true, "new-key"))
        val changed = AiSummarySettingsRepository(store, credentials, emptyFlow()).awaitSnapshot()
        assertEquals("new-key", changed.apiKey)
        assertEquals("", changed.model)
        assertTrue(changed.summaryProvider.anthropic)
        assertNull(credentials.read(CredentialIds.AI_SUMMARY_API_KEY))
        assertEquals("other-key", changed.translationApiKey)
        assertEquals("small", changed.translationModel)
    }

    @Test
    fun customModelIdsRoundTripThroughPickerAndCloudConfiguration() = runTest {
        for (url in listOf("https://api.groq.com/openai/v1", "https://api.deepseek.com/v1")) {
            val legacyId = "deepseek/deepseek-v4-pro"
            val store = TestKeyValueStore(mapOf(
                AiSummaryPreferenceKeys.BASE_URL to url,
                AiSummaryPreferenceKeys.MODEL to legacyId,
            ))
            val repository = AiSummarySettingsRepository(store, TestCredentialStore(), emptyFlow())
            assertEquals(legacyId, repository.modelForPicker())
            assertEquals(legacyId, repository.cloudConfig().model)
            for (id in listOf("openai/gpt-oss-120b", "team/private-model:free", " padded ")) {
                repository.setModelForCurrentProvider(id)
                assertEquals(id, store.getString(AiSummaryPreferenceKeys.MODEL))
                assertEquals(id, repository.modelForPicker())
                assertEquals(id, repository.cloudConfig().model)
            }
        }
    }

    @Test
    fun observingModesReadsOnlyModeChangesAndLeavesCredentialsUnloaded() = runTest {
        val store = TestKeyValueStore()
        val changes = flow {
            store.putBoolean(AiSummaryPreferenceKeys.ENABLED, true)
            emit(Unit)
            store.putString(AiSummaryPreferenceKeys.MODE, AiSummaryMode.LOCAL.storedValue)
            emit(Unit)
        }
        val repository = AiSummarySettingsRepository(store, TestCredentialStore(), changes)

        assertEquals(listOf(AiSummaryMode.CLOUD, AiSummaryMode.LOCAL), repository.modeUpdates.toList())
        assertFalse(repository.snapshot().credentialsLoaded)
    }

    @Test
    fun localOnlyHostIgnoresSavedCloudConfigurationAndCannotFallBackToCloud() = runTest {
        val store = TestKeyValueStore(mapOf(
            AiSummaryPreferenceKeys.MODE to AiSummaryMode.CLOUD.storedValue,
            AiSummaryPreferenceKeys.MODEL to "saved-cloud-model",
            AiSummaryPreferenceKeys.ENABLED to true,
        ))
        val credentials = TestCredentialStore(mapOf(CredentialIds.AI_SUMMARY_API_KEY to "saved-key"))
        val repository = AiSummarySettingsRepository(
            store, credentials, emptyFlow(), cloudAiSupported = false,
        )

        val settings = repository.awaitSnapshot()
        assertEquals(AiSummaryMode.LOCAL, settings.mode)
        assertEquals("", settings.apiKey)
        assertTrue(settings.credentialsLoaded)
        assertFalse(settings.enabled(localConfigurationReady = false))
        assertTrue(settings.enabled(localConfigurationReady = true))
        repository.forceCloudMode()
        repository.setMode(AiSummaryMode.CLOUD)
        assertEquals(AiSummaryMode.LOCAL, repository.snapshot().mode)
        assertFailsWith<IllegalStateException> { repository.cloudConfig() }

        // Applying a host restriction must not erase saved configuration or an explicit opt-out.
        assertEquals("saved-key", credentials.read(CredentialIds.AI_SUMMARY_API_KEY))
        assertEquals("saved-cloud-model", store.getString(AiSummaryPreferenceKeys.MODEL))
        repository.setEnabled(false)
        assertFalse(repository.snapshot().enabled(localConfigurationReady = true))
    }

    @Test
    fun localOnlyHostUsesLocalModeBeforeAnySettingsHaveBeenSaved() {
        val repository = AiSummarySettingsRepository(
            TestKeyValueStore(), TestCredentialStore(), emptyFlow(), cloudAiSupported = false,
        )
        assertEquals(AiSummaryMode.LOCAL, repository.snapshot().mode)
        assertFalse(repository.snapshot().enabled(localConfigurationReady = false))
        assertTrue(repository.snapshot().enabled(localConfigurationReady = true))
    }

    @Test
    fun defaultsAndValidationArePortable() {
        val repository = AiSummarySettingsRepository(
            TestKeyValueStore(),
            TestCredentialStore(),
            emptyFlow(),
        )

        val settings = repository.snapshot()
        assertEquals(AiSummaryMode.CLOUD, settings.mode)
        assertEquals(AiSummaryProviders.defaultBaseUrl, settings.baseUrl)
        assertEquals(CloudSummaryDefaults.SYSTEM_PROMPT, settings.systemPrompt)
        assertEquals(GeminiNanoSummaryMode.SYSTEM_PROMPT, settings.geminiNanoSummaryMode)
        assertFalse(settings.autoSummarizeArticles)
        assertTrue(settings.enableBoldFormatting)
        assertFalse(settings.showAdditionalInfo)
        assertFalse(settings.cloudConfigurationComplete)
        assertFalse(settings.enabled(localConfigurationReady = false))
    }

    @Test
    fun availableBuiltInLocalProviderEnablesSummariesByDefault() {
        val store = TestKeyValueStore()
        val repository = AiSummarySettingsRepository(store, TestCredentialStore(), emptyFlow())

        repository.preferLocalModeByDefault(localAvailable = true)

        val settings = repository.snapshot()
        assertEquals(AiSummaryMode.LOCAL, settings.mode)
        assertTrue(settings.enabled(localConfigurationReady = true))
        assertNull(settings.explicitlyEnabled)
        assertFalse(settings.enabled(localConfigurationReady = false))
    }

    @Test
    fun unavailableLocalProviderDoesNotPersistCloudFallback() {
        val store = TestKeyValueStore()
        val repository = AiSummarySettingsRepository(store, TestCredentialStore(), emptyFlow())

        repository.preferLocalModeByDefault(localAvailable = false)
        repository.forceCloudMode()

        assertEquals(AiSummaryMode.CLOUD, repository.snapshot().mode)
        assertFalse(repository.snapshot().enabled(localConfigurationReady = false))
        assertFalse(store.contains(AiSummaryPreferenceKeys.MODE))

        repository.preferLocalModeByDefault(localAvailable = true)
        assertTrue(repository.snapshot().enabled(localConfigurationReady = true))
    }

    @Test
    fun localDefaultPreservesExplicitOffAndProviderChoices() {
        val repository = AiSummarySettingsRepository(
            TestKeyValueStore(), TestCredentialStore(), emptyFlow(),
        )
        repository.setEnabled(false)
        repository.preferLocalModeByDefault(localAvailable = true)
        assertFalse(repository.snapshot().enabled(localConfigurationReady = true))

        repository.setMode(AiSummaryMode.CLOUD)
        repository.preferLocalModeByDefault(localAvailable = true)
        assertEquals(AiSummaryMode.CLOUD, repository.snapshot().mode)

        repository.setMode(AiSummaryMode.LOCAL)
        repository.preferLocalModeByDefault(localAvailable = false)
        assertEquals(AiSummaryMode.LOCAL, repository.snapshot().mode)
        repository.forceCloudMode()
        assertEquals(AiSummaryMode.CLOUD, repository.snapshot().mode)
    }

    @Test
    fun incompleteExplicitConfigurationIsDisabled() = runTest {
        val store = TestKeyValueStore(mapOf(AiSummaryPreferenceKeys.ENABLED to true))
        val repository = AiSummarySettingsRepository(store, TestCredentialStore(), emptyFlow())

        repository.awaitSnapshot()
        assertTrue(repository.disableIfConfigurationIncomplete(localConfigurationReady = false))
        assertFalse(store.getBoolean(AiSummaryPreferenceKeys.ENABLED, true))
        assertFalse(repository.disableIfConfigurationIncomplete(localConfigurationReady = false))
    }

    @Test
    fun unresolvedConfigurationNeverPersistsDisabledState() = runTest {
        val store = TestKeyValueStore(mapOf(AiSummaryPreferenceKeys.ENABLED to true))
        val repository = AiSummarySettingsRepository(store, TestCredentialStore(), emptyFlow())

        repository.awaitSnapshot()
        assertFalse(
            repository.disableIfConfigurationIncomplete(
                localConfigurationReady = false,
                configurationResolved = false,
            ),
        )
        assertTrue(store.getBoolean(AiSummaryPreferenceKeys.ENABLED, false))
    }

    @Test
    fun providerChangesTranslateCompatibleModelsAndClearIncompatibleModels() {
        val store = TestKeyValueStore(
            mapOf(
                AiSummaryPreferenceKeys.BASE_URL to AiSummaryProviders.defaultBaseUrl,
                AiSummaryPreferenceKeys.MODEL to "openai/gpt-4o",
            ),
        )
        val repository = AiSummarySettingsRepository(store, TestCredentialStore(), emptyFlow())

        val openAiUpdate = repository.setBaseUrl(AiSummaryProviders.OPENAI.baseUrl)
        assertEquals("gpt-4o", repository.snapshot().model)
        assertFalse(openAiUpdate.needsDefaultModel)

        val googleUpdate = repository.setBaseUrl(AiSummaryProviders.GOOGLE.baseUrl)
        assertEquals("", repository.snapshot().model)
        assertTrue(googleUpdate.needsDefaultModel)
        assertEquals(AiSummaryProviders.PROVIDER_GOOGLE, googleUpdate.provider?.id)
    }

    @Test
    fun secureTextUsesCredentialBoundary() = runTest {
        val credentials = TestCredentialStore()
        val repository = AiSummarySettingsRepository(TestKeyValueStore(), credentials, emptyFlow())

        assertTrue(repository.setText(AiSummaryTextSetting.API_KEY, "secret"))
        assertEquals("secret", repository.snapshot().apiKey)
        assertNull(credentials.read("unrelated"))
    }

    @Test
    fun snapshotDoesNotSynchronouslyReadCredentials() = runTest {
        val credentials = TestCredentialStore(
            mapOf(CredentialIds.AI_SUMMARY_API_KEY to "secret"),
        )
        val repository = AiSummarySettingsRepository(TestKeyValueStore(), credentials, emptyFlow())

        assertFalse(repository.snapshot().credentialsLoaded)
        assertEquals("", repository.snapshot().apiKey)
        assertEquals("secret", repository.awaitSnapshot().apiKey)
    }

    @Test
    fun localBehaviorPreferencesRoundTrip() {
        val repository = AiSummarySettingsRepository(
            TestKeyValueStore(),
            TestCredentialStore(),
            emptyFlow(),
        )

        repository.setAutoSummarizeArticles(true)
        repository.setGeminiNanoSummaryMode(GeminiNanoSummaryMode.THREE_BULLETS)
        repository.setEnableBoldFormatting(false)
        repository.setShowAdditionalInfo(true)

        assertTrue(repository.snapshot().autoSummarizeArticles)
        assertEquals(
            GeminiNanoSummaryMode.THREE_BULLETS,
            repository.snapshot().geminiNanoSummaryMode,
        )
        assertFalse(repository.snapshot().enableBoldFormatting)
        assertTrue(repository.snapshot().showAdditionalInfo)
    }
}

internal class TestCredentialStore(
    initialValues: Map<String, String> = emptyMap(),
) : CredentialStore {
    private val values = initialValues.toMutableMap()

    override fun read(id: String): String? = values[id]

    override fun write(id: String, value: String): Boolean {
        values[id] = value
        return true
    }

    override fun remove(id: String): Boolean {
        values.remove(id)
        return true
    }
}
