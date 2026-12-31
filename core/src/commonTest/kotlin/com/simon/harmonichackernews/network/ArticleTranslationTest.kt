package com.simon.harmonichackernews.network

import com.simon.harmonichackernews.presentation.ArticleTranslationSession
import com.simon.harmonichackernews.settings.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ArticleTranslationTest {
    @Test
    fun fullArticleIsSentOnceAndFirstParagraphAppearsBeforeTheStreamEnds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settings = AiSummarySettingsRepository(TestKeyValueStore(), TestCredentialStore(), emptyFlow(), dispatcher)
        settings.setText(AiSummaryTextSetting.API_KEY, "key")
        settings.setModel("model")
        val response = ByteChannel(autoFlush = true)
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine) {
            engine {
                this.dispatcher = dispatcher
                addHandler { request ->
                    val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    val json = Json.parseToJsonElement(body).jsonObject
                    assertTrue(json.getValue("stream").jsonPrimitive.boolean)
                    requests += json.getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonPrimitive.content
                    respond(response)
                }
            }
        }
        suspend fun send(chunk: String) {
            response.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":${JsonPrimitive(chunk)}}}]}\n\n")
        }
        try {
            val translator = ArticleTranslator(SummaryUseCase(KtorCloudSummaryRepository(KtorHttpClient(client), "test", dispatcher)))
            val image = ArticleBlock(emptyList(), image = "https://image.test/photo")
            val link = ArticleRun("bank", link = "https://example.com")
            val tail = "Story. ".repeat(2300) + "It was a river."
            val article = RenderedArticle("en", listOf(ArticleBlock(listOf(ArticleRun("The "), link)), image,
                ArticleBlock(listOf(ArticleRun(tail)))))
            val first = CompletableDeferred<ArticleProgress>()
            val updates = mutableListOf<ArticleProgress>()
            val job = launch {
                translator.translate("https://article.test", article, settings.awaitSnapshot()) {
                    updates += it
                    first.complete(it)
                }
            }
            send("""{"id":1,"text":["那条","河岸"]}""" + "\n" + """{"id":2,"text":["河""")
            val progress = first.await()
            assertEquals(1, progress.completed)
            assertEquals(2, progress.total)
            assertEquals(listOf(ArticleRun("那条 "), link.copy(text = "河岸")), progress.blocks.first().runs)
            assertEquals(image, progress.blocks.last())
            assertTrue(requests.single().contains(tail))
            assertTrue(requests.single().contains("bank"))
            assertTrue(job.isActive)
            send("""水。"]}""")
            response.writeStringUtf8("data: [DONE]\n\n")
            job.join()
            assertEquals(listOf(1, 2), updates.map { it.completed })
            assertEquals("河水。", updates.last().blocks.last().runs.single().text)
            assertEquals(1, requests.size)
        } finally { response.cancel(); client.close() }
    }

    @Test
    fun retrySendsAllProseForContextAndResumesAtTheFirstIncompleteParagraph() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settings = AiSummarySettingsRepository(TestKeyValueStore(), TestCredentialStore(), emptyFlow(), dispatcher)
        settings.setText(AiSummaryTextSetting.API_KEY, "other-key")
        settings.setModel("expensive")
        assertTrue(settings.saveProvider(null, "Proxy", "https://proxy.test/v1", true, "translation-key"))
        settings.selectModel(settings.snapshot().providers.last(), "cheap", translation = true)
        settings.setAutoTranslate(false)
        var reads = 0
        var page: RenderedArticle? = null
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            assertEquals("https://proxy.test/v1/messages", request.url.toString())
            assertEquals("translation-key", request.headers["x-api-key"])
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val json = Json.parseToJsonElement(body).jsonObject
            assertEquals("cheap", json.getValue("model").jsonPrimitive.content)
            val text = json.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content
            requests += text
            val result = if (requests.size == 1) {
                """{"id":1,"text":["译文Read this"]}""" + "\n" + """{"id":2,"text":["半"""
            } else {
                """{"id":2,"text":["最后一段"]}"""
            }
            respond("data: {\"delta\":{\"text\":${JsonPrimitive(result)}}}\n\ndata: {\"type\":\"message_stop\"}\n\n")
        })
        try {
            val translator = ArticleTranslator(SummaryUseCase(KtorCloudSummaryRepository(KtorHttpClient(client), "test", dispatcher)))
            val session = ArticleTranslationSession(this, settings, translator, { "https://article.test/post" }) { reads++; page }
            suspend fun open(manual: Boolean = false, dragged: Boolean = true) {
                session.open(dragged, manual)
                testScheduler.runCurrent()
                // The mock engine may complete outside the coroutine test scheduler.
                session.state.first { it?.loading != true }
                testScheduler.runCurrent()
            }
            open()
            assertEquals(0, reads)
            open(manual = true)
            assertNotNull(session.state.value?.error)
            assertTrue(requests.isEmpty())
            val link = ArticleRun("Read this", link = "https://link.test/secret")
            val code = ArticleRun("private.code()", code = true)
            val long = "a".repeat(2399) + "😀" + "xyz".repeat(4500) + "Tail"
            page = RenderedArticle("en", listOf(ArticleBlock(listOf(link, code), heading = 2), ArticleBlock(listOf(ArticleRun(long)))))
            open(manual = true)
            assertNotNull(session.state.value?.error)
            val first = session.state.value!!.progress!!.blocks.single()
            assertEquals(ArticleBlock(listOf(link.copy(text = "译文Read this"), code), heading = 2), first)
            assertTrue(requests.none { "private.code" in it || "link.test" in it })
            settings.setAutoTranslate(true)
            open(dragged = false)
            assertEquals(1, requests.size)
            open()
            val complete = session.state.value!!
            assertNull(complete.error)
            assertEquals(listOf(first, ArticleBlock(listOf(ArticleRun("最后一段")))), complete.progress!!.blocks)
            assertEquals(2, requests.size)
            assertTrue(requests.all { "Read this" in it && long in it })
            val count = requests.size
            open()
            assertEquals(count, requests.size)
            assertEquals(complete, session.state.value)
            settings.setModel("") // Translation is usable without a summary model.
            page = RenderedArticle("en", listOf(ArticleBlock(listOf(ArticleRun("这是中文文章，不需要翻译。")))))
            open()
            assertTrue(session.state.value!!.sameLanguage)
            assertEquals(count, requests.size)
            settings.setEnabled(false)
            open()
            assertNull(session.state.value)
        } finally { client.close() }
    }
}
