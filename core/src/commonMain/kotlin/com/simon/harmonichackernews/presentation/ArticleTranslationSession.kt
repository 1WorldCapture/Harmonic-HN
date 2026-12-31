package com.simon.harmonichackernews.presentation

import com.simon.harmonichackernews.network.ArticleProgress
import com.simon.harmonichackernews.network.ArticleTranslator
import com.simon.harmonichackernews.network.RenderedArticle
import com.simon.harmonichackernews.settings.AiSummaryMode
import com.simon.harmonichackernews.settings.AiSummarySettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ArticleTranslationState(
    val target: String,
    val original: RenderedArticle? = null,
    val progress: ArticleProgress? = null,
    val loading: Boolean = false,
    val sameLanguage: Boolean = false,
    val error: String? = null,
)

/** One session per browser, independent of whether its comment header is currently composed. */
class ArticleTranslationSession(
    private val scope: CoroutineScope,
    private val settings: AiSummarySettingsRepository,
    private val translator: ArticleTranslator,
    private val pageUrl: () -> String?,
    private val extract: suspend () -> RenderedArticle?,
) {
    private val display = MutableStateFlow<ArticleTranslationState?>(null)
    val state = display.asStateFlow()
    private var job: Job? = null
    private var url: String? = null

    fun pageChanged() {
        job?.cancel()
        display.value = null
        url = null
    }

    fun open(dragged: Boolean, manual: Boolean = false) {
        val page = pageUrl()
        if (url != page) pageChanged()
        if (job?.isActive == true) return
        url = page
        job = scope.launch {
            val config = settings.awaitSnapshot()
            if (config.mode != AiSummaryMode.CLOUD || config.explicitlyEnabled == false ||
                (!config.translationConfigured && !config.cloudConfigurationComplete)) {
                display.value = null
                return@launch
            }
            val initial = ArticleTranslationState(config.targetLanguage.label)
            if (!manual && (!dragged || !config.autoTranslate)) {
                if (display.value?.target != initial.target) display.value = initial
                return@launch
            }
            if (!config.translationConfigured) {
                display.value = initial.copy(error = "Choose a translation provider and model in AI features.")
                return@launch
            }
            try {
                display.value = initial.copy(loading = true)
                val article = page?.let { extract() }
                if (article == null || pageUrl() != page) {
                    display.value = initial.copy(error = "No readable article yet. Finish loading or verification in the browser, then retry.")
                    return@launch
                }
                val source = initial.copy(original = article)
                if (article.inLanguage(config.targetLanguage)) {
                    display.value = source.copy(sameLanguage = true)
                    return@launch
                }
                display.value = source.copy(loading = true)
                translator.translate(page, article, config) { progress ->
                    if (pageUrl() != page) {
                        pageChanged()
                        throw CancellationException("Article changed")
                    }
                    display.value = source.copy(progress = progress, loading = progress.completed < progress.total)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                display.value = (display.value ?: initial).copy(loading = false,
                    error = error.message?.take(180) ?: "Translation failed.")
            }
        }
    }
}
