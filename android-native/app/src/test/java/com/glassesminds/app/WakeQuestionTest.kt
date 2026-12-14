package com.glassesminds.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WakeQuestionTest {
    @Test fun aWakeCapturesJustTheFirstUtteranceAndReleasesVad() = runBlocking {
        var closed = false
        val detector = object : VoiceDetector {
            override fun isSpeech(frame: ShortArray) = frame.count { it.toInt() > 500 } > 15
            override fun close() { closed = true }
        }
        WakeQuestion(1, detector).use { capture ->
            repeat(260) { packet ->
                val data = ByteBuffer.allocate(163).order(ByteOrder.LITTLE_ENDIAN)
                data.putShort(packet.toShort()).put(0)
                val loud = packet in 20..79 || packet >= 170
                repeat(80) { i -> data.putShort(if (loud && i % 16 < 8) 2000 else 0) }
                capture.accept(data.array())
            }
            var started = false
            val bytes = capture.listen { started = true }
            assertTrue(started)
            assertEquals("RIFF", String(bytes, 0, 4))
            assertTrue(bytes.size in 14000..16500)
        }
        assertTrue(closed)
    }
}
