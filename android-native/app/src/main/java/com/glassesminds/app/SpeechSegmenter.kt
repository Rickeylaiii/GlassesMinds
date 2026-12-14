package com.glassesminds.app

import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

enum class SpeechPhase { WAITING, SPEAKING, PAUSED }

internal fun interface VoiceDetector : Closeable {
    fun isSpeech(frame: ShortArray): Boolean
    override fun close() {}
}

internal class WebRtcVoiceDetector : VoiceDetector {
    private val vad = VadWebRTC(SampleRate.SAMPLE_RATE_8K, FrameSize.FRAME_SIZE_160, Mode.AGGRESSIVE)
    override fun isSpeech(frame: ShortArray) = vad.isSpeech(frame)
    override fun close() = vad.close()
}

/** BLE packets can end anywhere within a 20 ms, 8 kHz frame. */
internal class SpeechSegmenter(
    private val vad: VoiceDetector,
    private val emit: (ByteArray) -> Unit,
) {
    private companion object {
        const val FRAME = 160
        const val PRE_ROLL = 16 * FRAME
        const val END_FRAMES = 32
        const val MAX_END_FRAMES = 50
        const val TRAILING_FRAMES = 8
        // Bound memory if a continuous sound keeps the detector active indefinitely.
        const val MAX_SAMPLES = 1_024_000
    }

    var phase = SpeechPhase.WAITING
        private set
    private val frame = ShortArray(FRAME)
    private var samples = ShortArray(8000)
    private var size = 0
    private var previous: Int? = null
    private var filtered = 0.0
    private var noise = 65.0
    private var onsetMask = 0
    private var quietFrames = 0
    private var endFrames = END_FRAMES

    fun accept(pcm: ByteArray) {
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        while (input.hasRemaining()) {
            val sample = input.short.toInt()
            // Remove the PDM microphone's DC offset before both VAD and transcription.
            filtered = 0.90 * filtered + sample - (previous ?: sample)
            previous = sample
            if (size == samples.size) samples = samples.copyOf(minOf(size * 2, MAX_SAMPLES))
            samples[size++] = filtered.toInt().coerceIn(-32768, 32767).toShort()
            if (size % FRAME == 0) processFrame()
        }
    }

    private fun processFrame() {
        samples.copyInto(frame, 0, size - FRAME, size)
        val rms = sqrt(frame.sumOf { it.toDouble() * it } / FRAME)
        val voice = vad.isSpeech(frame)
        if (phase == SpeechPhase.WAITING) {
            if (!voice) noise += (rms - noise) * 0.04
            val strong = voice && rms >= maxOf(80.0, noise * 2.75)
            // Require four voiced frames out of six to reject isolated clicks.
            onsetMask = ((onsetMask shl 1) or if (strong) 1 else 0) and 0x3f
            if (size > PRE_ROLL) {
                samples.copyInto(samples, 0, size - PRE_ROLL, size)
                size = PRE_ROLL
            }
            if (onsetMask.countOneBits() >= 4) phase = SpeechPhase.SPEAKING
            return
        }

        if (voice && rms >= maxOf(30.0, noise * 1.1)) {
            // A resumed phrase is evidence that this speaker needs more time between words.
            if (quietFrames >= 15) {
                endFrames = maxOf(endFrames, quietFrames * 3 / 2 + 4).coerceAtMost(MAX_END_FRAMES)
            }
            quietFrames = 0
            phase = SpeechPhase.SPEAKING
        } else {
            quietFrames++
            if (quietFrames >= 8) phase = SpeechPhase.PAUSED
        }
        if (quietFrames >= endFrames || size >= MAX_SAMPLES) flush()
    }

    fun flush() {
        if (phase != SpeechPhase.WAITING) {
            val count = size - (quietFrames - TRAILING_FRAMES).coerceAtLeast(0) * FRAME
            val wav = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
            wav.put(AudioCapture.wavHeader(count * 2))
            wav.asShortBuffer().put(samples, 0, count)
            emit(wav.array())
        }
        size = 0
        onsetMask = 0
        quietFrames = 0
        endFrames = END_FRAMES
        phase = SpeechPhase.WAITING
    }
}
