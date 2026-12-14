package com.glassesminds.app

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable

data class Caption(val id: Long, val original: String, val translation: String = "", val complete: Boolean = false)

data class LiveState(
    val source: TranslationLanguage? = TranslationLanguage.JAPANESE,
    val target: TranslationLanguage = TranslationLanguage.SIMPLIFIED_CHINESE,
    val listening: Boolean = false,
    val finishing: Boolean = false,
    val elapsed: Int = 0,
    val lost: Int = 0,
    val pending: Int = 0,
    val speech: SpeechPhase = SpeechPhase.WAITING,
    val captions: List<Caption> = emptyList(),
) {
    val active get() = listening || finishing
}

internal class LiveTranslation(
    codec: Int,
    private val ai: AiClient,
    private val options: AppSettings,
    private val source: TranslationLanguage?,
    private val target: TranslationLanguage,
    createVad: () -> VoiceDetector = ::WebRtcVoiceDetector,
) : Closeable {
    private val decoder = AudioCapture(codec)
    private val vad = createVad()
    private val segments = Channel<ByteArray>(capacity = 3)
    private val detector = SpeechSegmenter(vad) { wav ->
        check(segments.trySend(wav).isSuccess) { "翻译积压，已停止收音。请检查网络后重新开始" }
        pending++
    }
    var pending = 0
        private set
    val lost get() = decoder.missingPackets
    val speech get() = detector.phase
    var received = 0L
        private set

    fun accept(packet: ByteArray) {
        decoder.accept(packet)
        val pcm = decoder.takePcm()
        received += pcm.size
        detector.accept(pcm)
    }

    fun finish() {
        detector.flush()
        segments.close()
    }

    override fun close() {
        segments.cancel()
        vad.close()
    }

    // Transcribe the next phrase while the current translation is streaming, in speech order.
    suspend fun run(onCaption: (Caption) -> Unit) {
        var id = 0L
        segments.receiveAsFlow().map { wav ->
            withTimeoutOrNull(15000) { ai.transcribe(options, wav, source?.tag, live = true) }
                ?: error("语音转写超时，请检查网络")
        }.buffer(1).collect { text ->
            if (text.isNotBlank()) {
                var caption = Caption(++id, text)
                onCaption(caption)
                withTimeoutOrNull(15000) {
                    ai.streamTranslation(options, text, target).collect { partial ->
                        caption = caption.copy(translation = partial)
                        onCaption(caption)
                    }
                } ?: error("翻译超时，请检查网络")
                onCaption(caption.copy(complete = true))
            }
            pending--
        }
    }
}
