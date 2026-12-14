package com.glassesminds.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.util.concurrent.Executors

internal const val HD_VOICE = "builtin:melo"
internal fun speechChunks(text: String): List<String> {
    val cleaned = text.replace(Regex("[*`#_“”]+"), " ").replace(' ', ' ')
        .replace(Regex("""(?<=\d)\s*\+\s*(?=\d)"""), "加")
        .replace(Regex("""(?<=\d)\s*=\s*(?=\d)"""), "等于").trim()
    val parts = mutableListOf<String>()
    var start = 0
    cleaned.forEachIndexed { index, c ->
        if (c in "。！？!?；\n" || index - start >= 39 ||
            (index - start >= 6 && c in "，、,：")) {
            parts += cleaned.substring(start, index + 1)
            start = index + 1
        }
    }
    parts += cleaned.substring(start)
    return parts.map { it.trim() }.filter { part -> part.any(Char::isLetterOrDigit) }
}

/** One worker owns the native engine, including destruction after pending inference. */
internal class AnswerReader(private val context: Context, private val error: (String) -> Unit) {
    private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private var engine: OfflineTts? = null
    private var loadedHd = false
    private var job: Job? = null
    private var system: TextToSpeech? = null
    private val builtIn = listOf(HD_VOICE to "内置高清女声 · 中英")
    val voices = MutableStateFlow(builtIn)
    val speaking get() = job?.isActive == true || system?.isSpeaking == true

    init {
        if (context.packageManager.queryIntentServices(android.content.Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()) {
            system = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    voices.value = builtIn + system?.voices.orEmpty().sortedWith(compareBy({ it.locale.language != "zh" }, { it.name }))
                        .map { it.name to "${it.locale.displayName} · ${it.name}" }
                }
            }
        }
    }

    private fun load(hd: Boolean): OfflineTts {
        if (loadedHd == hd) engine?.let { return it }
        engine?.release()
        engine = null
        val dir = if (hd) "tts" else "tts/fast"
        return OfflineTts(context.assets, OfflineTtsConfig(
            model = OfflineTtsModelConfig(vits = OfflineTtsVitsModelConfig(
                model = if (hd) "$dir/model.int8.onnx" else "$dir/model.onnx",
                tokens = "$dir/tokens.txt", lexicon = "$dir/lexicon.txt"
            ), numThreads = 2),
            ruleFsts = "tts/phone.fst,tts/date.fst,tts/number.fst"
        )).also { engine = it; loadedHd = hd }
    }

    // Overlap the first model load with the transcription request, never with idle listening.
    fun prepare() {
        scope.launch {
            try { load(false) }
            catch (e: LinkageError) { Log.w("GlassesTTS", "Native library unavailable", e) }
            catch (e: Exception) { Log.w("GlassesTTS", "Will retry at playback", e) }
        }
    }

    fun speak(text: String, selected: String, volume: Float = 1f) {
        stop()
        val tts = system
        if (selected.isNotBlank() && selected != HD_VOICE && tts != null) {
            val voice = tts.voices?.firstOrNull { it.name == selected }
            if (voice != null && tts.setVoice(voice) == TextToSpeech.SUCCESS &&
                tts.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, "answer") == TextToSpeech.SUCCESS) return
        }
        job = scope.launch {
            try {
                val chunks = speechChunks(text)
                check(chunks.isNotEmpty())
                val hd = selected == HD_VOICE || !text.any { it in '\u3400'..'\u9fff' }
                val model = load(hd)
                ensureActive()
                val rate = model.sampleRate()
                val format = AudioFormat.Builder().setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).build()
                val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(rate, AudioTrack.getMinBufferSize(rate, format.channelMask, format.encoding))).build()
                try {
                    track.setVolume(volume)
                    var frames = 0L
                    val audio = flow {
                        for (chunk in chunks) {
                            currentCoroutineContext().ensureActive()
                            val pcm = model.generate(chunk, if (hd) 0 else 10, 1f).samples
                            if (pcm.isNotEmpty()) emit(pcm)
                        }
                    }.flowOn(worker).buffer(1)
                    withContext(Dispatchers.IO) {
                        audio.collect { samples ->
                            if (frames == 0L) track.play()
                            var offset = 0
                            while (offset < samples.size) {
                                ensureActive()
                                val n = track.write(samples, offset, samples.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                                check(n >= 0)
                                if (n == 0) delay(15)
                                offset += n
                            }
                            frames += samples.size
                        }
                    }
                    check(frames > 0)
                    // Pad a short utterance so the output reaches its start threshold.
                    if (frames < track.bufferSizeInFrames) {
                        val padding = FloatArray(track.bufferSizeInFrames - frames.toInt())
                        track.write(padding, 0, padding.size, AudioTrack.WRITE_NON_BLOCKING)
                    }
                    withTimeout(5000) {
                        while (track.playbackHeadPosition.toLong() < frames) delay(20)
                    }
                    Log.i("GlassesTTS", "Offline speech completed, frames=$frames rate=$rate route=${track.routedDevice?.type}")
                } finally {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) { track.pause(); track.flush() }
                    track.release()
                }
            } catch (e: TimeoutCancellationException) {
                report(e)
            } catch (e: CancellationException) { throw e }
            catch (e: LinkageError) { report(e) }
            catch (e: Exception) { report(e) }
        }
    }

    private suspend fun report(e: Throwable) {
        Log.e("GlassesTTS", "Offline speech failed", e)
        withContext(Dispatchers.Main) { error("离线朗读失败，请重试或选择已安装的系统音色") }
    }

    fun stop() {
        job?.cancel()
        system?.stop()
    }

    fun close() {
        stop()
        system?.shutdown()
        scope.launch { engine?.release(); engine = null; worker.close() }
    }
}
