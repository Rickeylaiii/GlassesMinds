package com.glassesminds.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object GlassesProtocol {
    val service: UUID = uuid(0)
    val audio: UUID = uuid(1)
    val codec: UUID = uuid(2)
    val photo: UUID = uuid(5)
    val control: UUID = uuid(6)
    val video: UUID = uuid(7)
    val wake: UUID = uuid(8)
    val cccd: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private fun uuid(id: Int) = UUID.fromString("19b1000$id-e8f2-537e-4f6c-d104768a1214")
}

/** A missing/out-of-order packet discards the frame; packet zero resynchronizes. */
class PhotoAssembler(private val maxBytes: Int = 2 * 1024 * 1024) {
    private val bytes = ByteArrayOutputStream()
    private var next = 0
    var receiving = false; private set
    val size get() = bytes.size()
    fun reset() { bytes.reset(); next = 0; receiving = false }
    fun accept(packet: ByteArray): ByteArray? {
        require(packet.size >= 2) { reset(); "照片包过短" }
        val index = (packet[0].toInt() and 255) or ((packet[1].toInt() and 255) shl 8)
        if (index == 65535) {
            val result = bytes.toByteArray()
            val complete = receiving && packet.size == 2 && result.size >= 4 &&
                result[0] == 0xff.toByte() && result[1] == 0xd8.toByte() &&
                result[result.lastIndex - 1] == 0xff.toByte() && result.last() == 0xd9.toByte()
            reset()
            require(complete) { "照片不完整，请重新拍照" }
            return result
        }
        if (index == 0) { reset(); receiving = true }
        require(receiving && index == next) { reset(); "照片分包丢失，请重新拍照" }
        require(packet.size > 2 && size + packet.size - 2 <= maxBytes) { reset(); "照片数据超出限制" }
        bytes.write(packet, 2, packet.size - 2)
        next++
        return null
    }
}

/** Both firmware codecs decode to mono signed PCM16LE at 8 kHz. */
class AudioCapture(private val codec: Int, private val maxSamples: Int = 8000 * 60) {
    private val output = ByteArrayOutputStream()
    private var previous: Int? = null
    var missingPackets = 0; private set
    val seconds get() = output.size() / 16000f
    val full get() = output.size() >= maxSamples * 2
    init { require(codec == 1 || codec == 11) { "不支持的音频编码：$codec" } }
    fun accept(packet: ByteArray) {
        require(packet.size >= 4 && packet[2] == 0.toByte()) { "无效音频包" }
        if (codec == 1) require((packet.size - 3) % 2 == 0) { "PCM 样本不完整" }
        val sequence = (packet[0].toInt() and 255) or ((packet[1].toInt() and 255) shl 8)
        previous?.let {
            val distance = (sequence - it) and 65535
            if (distance == 0 || distance > 32768) return // Duplicate/stale packet.
            missingPackets += distance - 1
        }
        previous = sequence
        if (codec == 1) {
            val count = minOf(packet.size - 3, maxSamples * 2 - output.size())
            output.write(packet, 3, count)
        } else {
            for (i in 3 until packet.size) {
                if (full) break
                val pcm = decodeMulaw(packet[i])
                output.write(pcm and 255); output.write((pcm ushr 8) and 255)
            }
        }
    }
    // Drain decoded audio while retaining BLE sequence tracking across live segments.
    fun takePcm(): ByteArray = output.toByteArray().also { output.reset() }
    fun wav(): ByteArray = wavHeader(output.size()) + output.toByteArray()
    companion object {
        fun decodeMulaw(value: Byte): Int {
            val u = value.toInt().inv() and 255
            val magnitude = (((u and 15) shl 3) + 132) shl ((u ushr 4) and 7)
            return if (u and 128 != 0) 132 - magnitude else magnitude - 132
        }
        fun wavHeader(size: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + size); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(size)
        }.array()
    }
}
