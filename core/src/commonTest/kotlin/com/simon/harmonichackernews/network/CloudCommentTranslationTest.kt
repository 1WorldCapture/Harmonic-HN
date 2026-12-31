package com.simon.harmonichackernews.network

import com.simon.harmonichackernews.platform.CommentTranslationResult
import com.simon.harmonichackernews.settings.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class CloudCommentTranslationTest {
    @Test fun translatesAllProseTogetherWithTheTranslationProfileAndPreservesMarkup() = runTest {
        for (anthropic in listOf(false, true)) {
            val settings = AiSummarySettingsRepository(TestKeyValueStore(), TestCredentialStore(), emptyFlow())
            settings.setText(AiSummaryTextSetting.API_KEY, "summary-key")
            settings.setModel("expensive")
            assertTrue(settings.saveProvider(null, "Proxy", "https://proxy.test/v1", anthropic, "translate-key"))
            settings.selectModel(settings.snapshot().providers.last(), "cheap", translation = true)
            var calls = 0
            val client = HttpClient(MockEngine { request ->
                calls++
                val path = if (anthropic) "messages" else "chat/completions"
                assertEquals("https://proxy.test/v1/$path", request.url.toString())
                if (anthropic) assertEquals("translate-key", request.headers["x-api-key"])
                else assertEquals("Bearer translate-key", request.headers["Authorization"])
                val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                val json = Json.parseToJsonElement(body).jsonObject
                assertEquals("cheap", json.getValue("model").jsonPrimitive.content)
                assertTrue("zh-Hans" in body)
                val input = json.getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonPrimitive.content
                assertEquals(listOf("The", "bank", "by the river"), Json.decodeFromString<List<String>>(input))
                val result = JsonPrimitive(if (calls == 1) "[\"missing spans\"]" else """["<那>","河岸","在河边"]""")
                respond(if (anthropic) """{"content":[{"type":"text","text":$result}]}"""
                    else """{"choices":[{"message":{"content":$result}}]}""")
            })
            try {
                val useCase = SummaryUseCase(KtorCloudSummaryRepository(KtorHttpClient(client), "test"))
                val html = """The <i>bank</i> <a href="https://private.test">by the river</a><pre>code()</pre>"""
                assertFalse(CloudCommentTranslation(settings, useCase, settings.awaitSnapshot()).ready)
                settings.setCloudComments(true)
                val translator = CloudCommentTranslation(settings, useCase, settings.awaitSnapshot())
                assertEquals(CommentTranslationResult.SameLanguage, translator.translate("已经是简体中文", "zh-Hans"))
                assertEquals(CommentTranslationResult.Unsupported, translator.translate("<code>fn()</code>", "zh-Hans"))
                assertEquals(0, calls)
                assertFailsWith<IllegalStateException> { translator.translate(html, "zh-Hans") }
                assertEquals(CommentTranslationResult.Translated(
                    """&lt;那&gt; <i>河岸</i> <a href="https://private.test">在河边</a><pre>code()</pre>"""),
                    translator.translate(html, "zh-Hans"))
                settings.setEnabled(false)
                assertFailsWith<IllegalStateException> { translator.translate(html, "zh-Hans") }
                settings.setEnabled(true)
                settings.setCloudComments(false)
                assertFailsWith<IllegalStateException> { translator.translate(html, "zh-Hans") }
                assertEquals(2, calls)
            } finally { client.close() }
        }
    }
}
