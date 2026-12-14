package com.glassesminds.app

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveTranslationTest {
    // JVM tests control the frame decision independently of Android's native VAD.
    private fun testVad() = VoiceDetector { frame -> frame.count { kotlin.math.abs(it.toInt()) > 400 } > 30 }

    private fun pcm(frames: Int, amplitude: Int): ByteArray {
        val bytes = ByteBuffer.allocate(frames * 320).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames * 160) { i ->
            bytes.putShort((5200 + if (i % 16 < 8) amplitude else -amplitude).toShort())
        }
        return bytes.array()
    }

    @Test fun silenceAndDcAreIgnoredAndSpeechEndsAtPause() {
        val chunks = mutableListOf<ByteArray>()
        val detector = SpeechSegmenter(testVad()) { chunks.add(it) }
        detector.accept(pcm(3500, 20))
        assertTrue(chunks.isEmpty())
        detector.accept(pcm(50, 1200))
        detector.accept(pcm(35, 0))
        assertEquals(1, chunks.size)
        assertEquals("RIFF", String(chunks.single(), 0, 4))
        assertTrue(chunks.single().size in 16044..28044)
        detector.flush()
        assertEquals(1, chunks.size)
    }

    @Test fun continuousSpeechStaysTogetherUntilManualStop() {
        val chunks = mutableListOf<ByteArray>()
        val detector = SpeechSegmenter(testVad()) { chunks.add(it) }
        detector.accept(pcm(425, 1000))
        assertTrue(chunks.isEmpty())
        assertEquals(SpeechPhase.SPEAKING, detector.phase)
        detector.flush()
        detector.flush()
        assertEquals(listOf(425 * 320 + 44), chunks.map { it.size })
        assertEquals(SpeechPhase.WAITING, detector.phase)
    }

    @Test fun resumedSpeechExtendsEndpointAndNextUtteranceStartsFresh() {
        val chunks = mutableListOf<ByteArray>()
        val detector = SpeechSegmenter(testVad()) { chunks.add(it) }
        detector.accept(pcm(210, 1000))
        detector.accept(pcm(26, 0))
        assertEquals(SpeechPhase.PAUSED, detector.phase)
        detector.accept(pcm(70, 1000))
        detector.accept(pcm(35, 0))
        assertTrue(chunks.isEmpty())
        detector.accept(pcm(30, 1000))
        detector.accept(pcm(52, 0))
        assertEquals(1, chunks.size)
        assertTrue(chunks.first().size > 7 * 16000)
        detector.accept(pcm(25, 1000))
        detector.accept(pcm(33, 0))
        assertEquals(2, chunks.size)
        detector.flush()
        assertEquals(2, chunks.size)
    }

    @Test fun briefClicksAndLoudNonSpeechAreRejected() {
        val click = SpeechSegmenter(testVad()) { fail("click must not trigger transcription") }
        click.accept(pcm(2, 2000))
        click.accept(pcm(60, 0))
        click.flush()
        val noise = SpeechSegmenter(VoiceDetector { false }) { fail("VAD rejected these frames") }
        noise.accept(pcm(500, 900))
        noise.flush()
    }

    @Test fun preRollAndPartialBleFrameSurviveManualStop() {
        val chunks = mutableListOf<ByteArray>()
        val detector = SpeechSegmenter(testVad()) { chunks.add(it) }
        val bytes = pcm(60, 0) + pcm(26, 1500) + byteArrayOf(0, 0)
        for (offset in bytes.indices step 118) {
            detector.accept(bytes.copyOfRange(offset, minOf(offset + 118, bytes.size)))
        }
        detector.flush()
        assertEquals((16 + 26 - 4) * 320 + 2 + 44, chunks.single().size)
    }

    private val settings = AppSettings(groqKey = "test", chatModel = "openai/gpt-oss-120b")

    @Test fun liveMulawStillCapturesAfterOneMinuteAndSkipsSilentTranscripts() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":""}"""))
            val session = LiveTranslation(11, AiClient(groqBase = server.url("/v1").toString()),
                settings, null, TranslationLanguage.SIMPLIFIED_CHINESE, ::testVad)
            repeat(6200) { index ->
                val samples = ByteArray(80) { i ->
                    if (index < 6100) (-1).toByte() else if (i % 16 < 8) 0 else (-128).toByte()
                }
                session.accept(byteArrayOf(index.toByte(), (index shr 8).toByte(), 0) + samples)
            }
            session.finish()
            assertEquals(1, session.pending)
            session.run { fail("empty transcription should not produce a caption") }
            assertEquals(1, server.requestCount)
            assertFalse(server.takeRequest().body.readUtf8().contains("name=\"language\""))
        }
    }

    @Test fun streamingUsesLanguageAndDisplaysContentOnlyInOrder() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"こんにちは"}"""))
            val events = listOf(
                """: keepalive""",
                """data: {"choices":[{"delta":{"role":"assistant","content":null,"reasoning":"private"}}]}""",
                """data: {"choices":[{"delta":{"content":"你"}}]}""",
                """data: {"choices":[{"delta":{"content":"好"}}]}""",
                """data: [DONE]"""
            )
            server.enqueue(MockResponse().setChunkedBody(events.joinToString("\n\n", postfix = "\n\n"), 5))
            val session = LiveTranslation(1, AiClient(groqBase = server.url("/v1").toString()), settings,
                TranslationLanguage.JAPANESE, TranslationLanguage.SIMPLIFIED_CHINESE, ::testVad)
            val packet = byteArrayOf(-1, -1, 0) + pcm(20, 1400)
            session.accept(packet)
            session.accept(packet)
            session.accept(byteArrayOf(1, 0, 0) + pcm(1, 1400))
            assertEquals(1, session.lost)
            session.finish()
            val results = mutableListOf<Caption>()
            session.run { results.add(it) }
            assertEquals(Caption(1, "こんにちは"), results.first())
            assertTrue(results.any { it.translation.isNotBlank() && !it.complete })
            assertEquals(Caption(1, "こんにちは", "你好", true), results.last())
            assertEquals(0, session.pending)
            val form = server.takeRequest().body.readUtf8()
            assertTrue(form.contains("name=\"language\""))
            assertTrue(form.contains("\r\nja\r\n"))
            val body = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(body.getBoolean("stream"))
            assertEquals(settings.chatModel, body.getString("model"))
            assertTrue(body.toString().contains("zh-Hans"))
        }
    }

    @Test fun truncatedStreamNeverCompletesAsSuccess() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"))
            val client = AiClient(groqBase = server.url("/v1").toString())
            try {
                client.streamTranslation(settings, "你好", TranslationLanguage.JAPANESE).collect()
                fail("missing [DONE]")
            } catch (_: IOException) {
                // The subscriber must be told this utterance is incomplete.
            }
        }
    }
}
