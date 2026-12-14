package com.glassesminds.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable

/** One confirmed utterance per Jarvis event, independent of saved manual recordings. */
internal class WakeQuestion(codec: Int, private val vad: VoiceDetector) : Closeable {
    private val decoder = AudioCapture(codec)
    private val started = CompletableDeferred<Unit>()
    private val utterance = CompletableDeferred<ByteArray>()
    private val segmenter = SpeechSegmenter(vad) { utterance.complete(it) }

    fun accept(packet: ByteArray) {
        if (utterance.isCompleted) return
        decoder.accept(packet)
        segmenter.accept(decoder.takePcm())
        if (segmenter.phase != SpeechPhase.WAITING || utterance.isCompleted) started.complete(Unit)
    }

    suspend fun listen(onSpeech: () -> Unit): ByteArray {
        withTimeoutOrNull(8000) { started.await() } ?: error("没有听到问题，请再说一次 Jarvis")
        onSpeech()
        return withTimeoutOrNull(30000) { utterance.await() }
            ?: error("提问超过 30 秒或收音中断，请重新唤醒")
    }

    override fun close() {
        vad.close()
    }
}
