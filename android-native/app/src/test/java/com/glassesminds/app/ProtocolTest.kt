package com.glassesminds.app

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProtocolTest {
    private val jpeg = byteArrayOf(-1, -40, 12, 34, -1, -39)
    private fun photo(index: Int, vararg values: Byte) = byteArrayOf(index.toByte(), (index ushr 8).toByte()) + values
    private fun sound(index: Int, vararg values: Byte) = byteArrayOf(index.toByte(), (index ushr 8).toByte(), 0) + values
    @Test fun reconstructsVariableLengthJpeg() {
        val receiver = PhotoAssembler()
        assertNull(receiver.accept(photo(0, *jpeg.copyOfRange(0, 3))))
        assertNull(receiver.accept(photo(1, *jpeg.copyOfRange(3, 6))))
        assertArrayEquals(jpeg, receiver.accept(photo(65535)))
        assertFalse(receiver.receiving)
    }
    @Test fun missingPacketDiscardsAndNextZeroRecovers() {
        val receiver = PhotoAssembler()
        receiver.accept(photo(0, -1, -40))
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(photo(2, 1)) }
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(photo(65535)) }
        receiver.accept(photo(0, *jpeg))
        assertArrayEquals(jpeg, receiver.accept(photo(65535)))
    }
    @Test fun truncatedOrOversizedJpegIsRejected() {
        val receiver = PhotoAssembler(4)
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(photo(0, *jpeg)) }
        receiver.accept(photo(0, -1, -40, 1))
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(photo(65535)) }
        assertEquals(0, receiver.size)
    }
    @Test fun resetDropsPartialImage() {
        val receiver = PhotoAssembler()
        receiver.accept(photo(0, -1, -40))
        receiver.reset()
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(photo(1, -1, -39)) }
    }
    @Test fun pcmPreservesBytesAndWritesValidWav() {
        val capture = AudioCapture(1)
        capture.accept(sound(0, 0, -128, -1, 127))
        val wav = capture.wav()
        assertEquals("RIFF", String(wav.copyOfRange(0, 4)))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12)))
        assertEquals(8000, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(24))
        assertEquals(4, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
        assertArrayEquals(byteArrayOf(0, -128, -1, 127), wav.copyOfRange(44, wav.size))
    }
    @Test fun mulawKnownVectors() {
        assertEquals(0, AudioCapture.decodeMulaw(0xff.toByte()))
        assertEquals(0, AudioCapture.decodeMulaw(0x7f))
        assertEquals(-32124, AudioCapture.decodeMulaw(0x00))
        assertEquals(32124, AudioCapture.decodeMulaw(0x80.toByte()))
        val capture = AudioCapture(11)
        capture.accept(sound(1, -1, 127))
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), capture.wav().drop(44).toByteArray())
    }
    @Test fun audioSequenceWrapDuplicatesAndGap() {
        val capture = AudioCapture(1)
        capture.accept(sound(65535, 0, 0))
        capture.accept(sound(0, 1, 0))
        capture.accept(sound(0, 1, 0))
        capture.accept(sound(3, 2, 0))
        assertEquals(2, capture.missingPackets)
        assertEquals(50, capture.wav().size)
    }
    @Test fun captureLimitAndMalformedAudio() {
        val capture = AudioCapture(1, 1)
        assertThrows(IllegalArgumentException::class.java) { capture.accept(sound(0, 1)) }
        capture.accept(sound(0, 1, 2, 3, 4))
        assertTrue(capture.full)
        assertEquals(46, capture.wav().size)
        assertThrows(IllegalArgumentException::class.java) { AudioCapture(20) }
    }
}
