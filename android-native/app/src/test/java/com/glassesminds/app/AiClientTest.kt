package com.glassesminds.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AiClientTest {
    @Test fun ollamaImagePayloadMatchesExistingService() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"message":{"content":"桌面上有一本书"}}"""))
            val options = AppSettings(ollamaUrl = server.url("/").toString())
            assertEquals("桌面上有一本书", AiClient().describe(options, byteArrayOf(1, 2, 3)))
            val request = server.takeRequest()
            assertEquals("/api/chat", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertFalse(body.getBoolean("stream"))
            assertEquals("AQID", body.getJSONArray("messages").getJSONObject(0).getJSONArray("images").getString(0))
            assertNull(request.getHeader("Authorization"))
        }
    }
    @Test fun qaIncludesPhotoContextAndUsesConfiguredModel() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"在桌面上。"}}]}"""))
            val api = AiClient(groqBase = server.url("/v1").toString())
            val settings = AppSettings(groqKey = "test-token", chatModel = "test-model")
            assertEquals("在桌面上。", api.answer(settings, "书在哪里？", listOf("桌面上有一本书")))
            val request = server.takeRequest()
            assertEquals("Bearer test-token", request.getHeader("Authorization"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals("test-model", body.getString("model"))
            assertTrue(body.getJSONArray("messages").getJSONObject(0).getString("content").contains("桌面上有一本书"))
        }
    }
    @Test fun httpFailureIsReportedWithoutSecret() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("secret-server-detail"))
            try {
                AiClient(groqBase = server.url("/v1").toString()).answer(AppSettings(groqKey = "private-token"), "你好", emptyList())
                fail("expected error")
            } catch (e: Exception) {
                assertTrue(e.message!!.contains("401"))
                assertFalse(e.message!!.contains("private-token"))
                assertFalse(e.message!!.contains("secret-server-detail"))
            }
        }
    }
    @Test fun translatesOriginalIntoSelectedLanguageWithoutAnsweringItsQuestion() = runBlocking {
        MockWebServer().use { server ->
            val client = AiClient(groqBase = server.url("/v1").toString())
            val options = AppSettings(groqKey = "test")
            val source = "Will it rain in Paris?"
            for ((target, expected) in listOf(TranslationLanguage.FRENCH to "Va-t-il pleuvoir à Paris ?",
                    TranslationLanguage.JAPANESE to "パリでは雨が降りますか？")) {
                server.enqueue(MockResponse().setBody(JSONObject().put("choices", org.json.JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", expected)))).toString()))
                assertEquals(expected, client.translate(options, source, target))
                val request = server.takeRequest()
                assertEquals("/v1/chat/completions", request.path)
                val messages = JSONObject(request.body.readUtf8()).getJSONArray("messages")
                assertTrue(messages.getJSONObject(0).getString("content").contains(target.tag))
                assertEquals(source, messages.getJSONObject(1).getString("content"))
            }
        }
    }
    @Test fun transcriptionUsesMultipartWav() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"眼前有什么"}"""))
            val result = AiClient(groqBase = server.url("/v1").toString()).transcribe(AppSettings(groqKey = "test"), byteArrayOf(1, 2))
            assertEquals("眼前有什么", result)
            val request = server.takeRequest()
            assertEquals("/v1/audio/transcriptions", request.path)
            val body = request.body.readUtf8()
            assertTrue(body.contains("whisper-large-v3-turbo"))
            assertTrue(body.contains("glasses.wav"))
        }
    }
}
