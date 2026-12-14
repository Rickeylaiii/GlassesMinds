package com.glassesminds.app

import android.app.Application
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaPlayer
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class Photo(val id: String, val image: Bitmap, val jpeg: ByteArray, val description: String = "")
data class ScreenState(
    val streaming: Boolean = false, val videoFrame: Bitmap? = null, val videoFile: File? = null,
    val originalText: String = "", val translatedText: String = "",
    val targetLanguage: TranslationLanguage = TranslationLanguage.ENGLISH,
    val photos: List<Photo> = emptyList(), val question: String = "", val answer: String = "",
    val error: String? = null, val working: String? = null, val capturing: Boolean = false,
    val recording: Boolean = false, val seconds: Float = 0f, val audioLoss: Int = 0,
    val hasRecording: Boolean = false, val playing: Boolean = false,
    val wakeActive: Boolean = false,
)

class GlassesViewModel(application: Application) : AndroidViewModel(application) {
    private val app get() = getApplication<GlassesApp>()
    internal val reader = AnswerReader(application, ::error)
    internal var wakeRequested = false
        private set
    var pendingExport: ByteArray? = null
    val ble = BleClient(application)
    private val mutable = MutableStateFlow(ScreenState())
    val state = mutable.asStateFlow()
    private val store = SettingsStore(application)
    private val config = MutableStateFlow(AppSettings())
    val settings = config.asStateFlow()
    private val ai = AiClient()
    private val amap = AmapClient()
    private val live = MutableStateFlow(LiveState())
    val liveState = live.asStateFlow()
    private var session: LiveTranslation? = null
    private var liveJob: Job? = null
    private var aiJob: Job? = null
    private var captureDeadline: Job? = null
    private var recordDeadline: Job? = null
    private var audio: AudioCapture? = null
    private var wakeQuestion: WakeQuestion? = null
    private var wav: ByteArray? = null
    private var player: MediaPlayer? = null
    private var clip: VideoClip? = null
    private var videoDecode: Job? = null
    private var videoTimeout: Job? = null
    private var videoSettings = AppSettings()
    private var encoderFailed = false
    private var photoGeneration = 0
    private var requestGeneration = 0
    private var lastAudioUpdate = 0L
    init {
        try { config.value = store.load() } catch (_: Exception) { error("无法读取已保存设置，请重新填写并保存") }
        ble.onWake = { if (wakeRequested && app.resumed?.phoneListening != true && !reader.speaking) onJarvis() }
        ble.onError = { error(it); mutable.value = mutable.value.copy(capturing = false) }
        ble.onDisconnected = {
            if (wakeRequested) setWake(false)
            if (state.value.wakeActive) cancelAi()
            stopVideo()
            if (audio != null) stopRecording(false)
            stopLive()
            captureDeadline?.cancel()
            mutable.value = mutable.value.copy(capturing = false)
        }
        ble.onVideo = ::receiveVideo
        ble.onPhoto = { data -> receivePhoto(data) }
        ble.onAudio = { packet ->
            wakeQuestion?.let { question ->
                try { question.accept(packet) }
                catch (e: Exception) { cancelAi(); error(e.message ?: "提问收音失败") }
            }
            if (live.value.listening) {
                try {
                    val active = checkNotNull(session)
                    active.accept(packet)
                    if (live.value.speech != active.speech || live.value.pending != active.pending) {
                        live.value = live.value.copy(speech = active.speech, pending = active.pending)
                    }
                } catch (e: Exception) { cancelLive(); error(e.message ?: "实时音频接收失败") }
            }
            val recording = audio
            if (recording != null) {
                try {
                    recording.accept(packet)
                    val now = System.currentTimeMillis()
                    if (now - lastAudioUpdate > 200) {
                        mutable.value = mutable.value.copy(seconds = recording.seconds, audioLoss = recording.missingPackets)
                        lastAudioUpdate = now
                    }
                    if (recording.full) stopRecording()
                } catch (e: Exception) { stopRecording(); error(e.message ?: "音频包错误") }
            }
        }
    }
    fun error(message: String?) { mutable.value = mutable.value.copy(error = message) }
    fun question(text: String) { mutable.value = mutable.value.copy(question = text) }
    fun saveSettings(value: AppSettings): Boolean = try {
        require(value.rotation in listOf(0, 90, 180, 270)) { "旋转角度无效" }
        store.save(value)
        if (value.amapKey != config.value.amapKey) amap.reset()
        config.value = value; error(null); true
    } catch (e: Exception) { error(e.message ?: "保存设置失败"); false }
    fun capture() {
        if (state.value.wakeActive) { error("请先结束 Jarvis 提问"); return }
        if (mutable.value.streaming || mutable.value.capturing || !ble.state.value.ready || ble.state.value.busy) return
        error(null)
        mutable.value = mutable.value.copy(capturing = true)
        ble.capture()
        captureDeadline?.cancel()
        captureDeadline = viewModelScope.launch {
            delay(60000)
            if (mutable.value.capturing) { mutable.value = mutable.value.copy(capturing = false); error("拍照超时，请重试") }
        }
    }
    private fun receivePhoto(bytes: ByteArray) {
        captureDeadline?.cancel()
        val generation = photoGeneration
        val options = config.value
        viewModelScope.launch {
            try {
                val photo = withContext(Dispatchers.Default) {
                    // Only debug builds retain the most recent raw frame for device diagnostics.
                    val app = getApplication<Application>()
                    if (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                        File(app.cacheDir, "last-received.jpg").writeBytes(bytes)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096 &&
                        bounds.outWidth.toLong() * bounds.outHeight <= 6000000) { "JPEG 无法解码（${bounds.outWidth}×${bounds.outHeight}，${bytes.size} 字节），请重新拍照" }
                    val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: kotlin.error("JPEG 解码失败")
                    val image = orient(original, options)
                    val output = ByteArrayOutputStream()
                    check(image.compress(Bitmap.CompressFormat.JPEG, 92, output))
                    Photo(UUID.randomUUID().toString(), image, output.toByteArray())
                }
                if (generation == photoGeneration) mutable.value = mutable.value.copy(photos = (mutable.value.photos + photo).takeLast(8), capturing = false)
            } catch (e: Exception) { error(e.message ?: "照片处理失败"); mutable.value = mutable.value.copy(capturing = false) }
        }
    }
    private fun orient(original: Bitmap, options: AppSettings): Bitmap {
        val transform = Matrix().apply {
            setRotate(options.rotation.toFloat())
            if (options.mirrorPhoto) postScale(-1f, 1f)
        }
        if (transform.isIdentity) return original
        return Bitmap.createBitmap(original, 0, 0, original.width, original.height, transform, true)
            .also { if (it !== original) original.recycle() }
    }

    fun startVideo() {
        if (state.value.wakeActive) { error("请先结束 Jarvis 提问"); return }
        val link = ble.state.value
        if (!link.ready || !link.supportsVideo || link.busy || state.value.capturing || state.value.streaming) return
        videoSettings = settings.value
        encoderFailed = false
        mutable.value = state.value.copy(streaming = true, videoFrame = null, error = null)
        ble.setVideo(true)
        armVideoTimeout()
    }

    private fun armVideoTimeout() {
        videoTimeout?.cancel()
        videoTimeout = viewModelScope.launch {
            delay(15000)
            stopVideo()
            error("视频帧接收超时，请检查眼镜连接后重试")
        }
    }

    private fun receiveVideo(data: ByteArray) {
        if (!state.value.streaming || videoDecode?.isActive == true) return
        val options = videoSettings
        videoDecode = viewModelScope.launch {
            val image = withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(data, 0, data.size)?.let { orient(it, options) }
            } ?: return@launch
            armVideoTimeout()
            mutable.value = state.value.copy(videoFrame = image)
            if (!encoderFailed) try {
                val recorder = clip ?: VideoClip(File.createTempFile("glasses-video-", ".mp4",
                    getApplication<Application>().cacheDir), image.width, image.height).also { clip = it }
                recorder.append(image)
            } catch (e: Exception) {
                encoderFailed = true
                finalizeVideo()
                error("视频录制失败：${e.localizedMessage}")
            }
        }
    }

    private fun finalizeVideo() {
        val recorder = clip ?: return
        clip = null
        try {
            val file = recorder.finish()
            state.value.videoFile?.delete()
            mutable.value = state.value.copy(videoFile = file)
        } catch (_: Exception) { error("视频未能生成，录制时间可能过短") }
    }

    fun stopVideo() {
        if (!state.value.streaming) return
        mutable.value = state.value.copy(streaming = false, videoFrame = null)
        videoTimeout?.cancel()
        videoDecode?.cancel()
        ble.setVideo(false)
        finalizeVideo()
    }

    fun clearPhotos() {
        photoGeneration++; cancelAi()
        mutable.value = mutable.value.copy(photos = emptyList(), answer = "", capturing = false)
        File(getApplication<Application>().cacheDir, "last-received.jpg").delete()
    }
    private fun runAi(label: String, block: suspend () -> Unit) {
        if (aiJob?.isActive == true) return
        val request = ++requestGeneration
        mutable.value = mutable.value.copy(working = label, error = null)
        aiJob = viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error(e.message ?: "请求失败") }
            finally { if (request == requestGeneration) mutable.value = mutable.value.copy(working = null) }
        }
    }
    fun cancelAi() {
        requestGeneration++; aiJob?.cancel(); aiJob = null
        mutable.value = mutable.value.copy(working = null)
    }
    private suspend fun describePhoto(photo: Photo, options: AppSettings): String {
        if (photo.description.isNotBlank()) return photo.description
        val text = ai.describe(options, photo.jpeg)
        mutable.value = mutable.value.copy(photos = mutable.value.photos.map { if (it.id == photo.id) it.copy(description = text) else it })
        return text
    }
    fun describeLatest() {
        val photo = mutable.value.photos.lastOrNull() ?: return
        val options = config.value
        runAi("正在识别画面…") { reply(describePhoto(photo, options)) }
    }
    private fun reply(text: String, read: Boolean = true) {
        mutable.value = state.value.copy(answer = text)
        if (read && settings.value.autoSpeak && (wakeRequested || app.resumed != null)) speak(text)
    }
    fun speak(text: String, voice: String = settings.value.voiceName) = reader.speak(text, voice)

    private suspend fun handleCommand(text: String, options: AppSettings): Boolean {
        app.openIfRequested(text)?.let {
            reply(it.message, it.read)
            return true
        }
        val query = MapQuery.parse(text) ?: return false
        if (query is MapQuery.Weather && options.amapKey.isBlank() && options.weatherUrl.isNotBlank()) {
            reply(ai.legacyWeather(options, text))
            return true
        }
        mutable.value = state.value.copy(answer = "", working = "正在查询高德地图…")
        val answer = try {
            amap.answer(query, options.amapKey) {
                mutable.value = state.value.copy(working = "正在获取手机位置…")
                PhoneLocation.get(app).also { mutable.value = state.value.copy(working = "正在查询高德地图…") }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: SecurityException) { "无法使用位置，请检查手机定位权限。" }
        catch (e: IllegalStateException) { e.message ?: "暂时无法定位，请指定城市或地标。" }
        reply(answer)
        return true
    }
    fun ask() {
        val question = mutable.value.question.trim()
        if (question.isEmpty()) { error("请先输入问题"); return }
        val photos = mutable.value.photos
        val options = config.value
        runAi("正在思考…") {
            if (handleCommand(question, options)) return@runAi
            val descriptions = photos.map { describePhoto(it, options) }
            val answer = ai.answer(options, question, descriptions)
            reply(answer)
        }
    }
    fun setWake(enabled: Boolean) {
        if (enabled && (settings.value.groqKey.isBlank() || settings.value.chatModel.isBlank())) {
            error("请先在设置中填写 Groq API Key 和问答模型")
            return
        }
        if (enabled == wakeRequested) return
        val service = Intent(app, JarvisService::class.java)
        if (enabled) {
            if (!ble.state.value.ready || !ble.state.value.supportsWake) return
            try { ContextCompat.startForegroundService(app, service) }
            catch (_: RuntimeException) { error("无法启动后台问答，请回到前台并检查蓝牙权限"); return }
        } else {
            if (state.value.wakeActive) cancelAi()
            reader.stop()
            app.stopService(service)
        }
        wakeRequested = enabled
        ble.setWake(enabled)
    }

    fun onJarvis() {
        val link = ble.state.value
        val current = state.value
        if (!link.ready || !link.wakeEnabled || link.busy || link.audioEnabled || current.working != null ||
            current.recording || current.playing || current.streaming || current.capturing || live.value.active) return
        val options = settings.value
        runAi("已唤醒，请说出问题…") {
            val capture = try { WakeQuestion(link.codec, WebRtcVoiceDetector()) }
                catch (_: LinkageError) { kotlin.error("手机无法加载语音检测组件，请重新安装应用") }
            val power = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GlassesMinds:JarvisQuestion")
            power.acquire(120_000L)
            mutable.value = state.value.copy(wakeActive = true)
            try {
                val speech = try {
                    wakeQuestion = capture
                    ble.setAudio(true)
                    capture.listen { mutable.value = state.value.copy(working = "正在听你的问题…") }
                } finally {
                    wakeQuestion = null
                    capture.close()
                    if (ble.state.value.ready) ble.setAudio(false)
                }
                currentCoroutineContext().ensureActive()
                mutable.value = state.value.copy(working = "正在转写问题…")
                if (options.autoSpeak && options.voiceName.isBlank()) reader.prepare()
                val text = ai.transcribe(options, speech)
                mutable.value = state.value.copy(question = text, answer = "", working = "正在思考…")
                if (!handleCommand(text, options)) reply(ai.answer(options, text, emptyList()))
            } finally {
                if (power.isHeld) power.release()
                mutable.value = state.value.copy(wakeActive = false)
            }
        }
    }

    fun startRecording() {
        if (state.value.wakeActive || live.value.listening || audio != null) return
        if (!ble.state.value.ready || ble.state.value.busy) { error("请先连接眼镜，等待设备准备完成"); return }
        try { audio = AudioCapture(ble.state.value.codec) } catch (e: Exception) { error(e.message); return }
        stopPlayback(); wav = null
        mutable.value = mutable.value.copy(originalText = "", translatedText = "")
        mutable.value = mutable.value.copy(recording = true, seconds = 0f, audioLoss = 0, hasRecording = false, error = null)
        ble.setAudio(true)
        recordDeadline?.cancel()
        recordDeadline = viewModelScope.launch { delay(60000); stopRecording() }
    }
    fun stopRecording(disableNotify: Boolean = true) {
        recordDeadline?.cancel()
        val captured = audio; audio = null
        if (disableNotify) ble.setAudio(false)
        if (captured != null) {
            wav = captured.wav().takeIf { it.size > 44 }
            mutable.value = mutable.value.copy(recording = false, seconds = captured.seconds,
                audioLoss = captured.missingPackets, hasRecording = wav != null)
        }
    }
    fun recordingBytes() = wav
    fun liveLanguages(source: TranslationLanguage?, target: TranslationLanguage) {
        if (!live.value.active) live.value = live.value.copy(source = source, target = target)
    }

    fun startLive() {
        if (state.value.wakeActive) { error("请先结束 Jarvis 提问"); return }
        val link = ble.state.value
        val current = live.value
        val options = settings.value
        if (current.active) return
        if (!link.ready || link.busy) { error("请先连接眼镜，等待设备准备完成"); return }
        if (audio != null || state.value.wakeActive || state.value.streaming || state.value.capturing) { error("请先结束录音、视频流或拍照"); return }
        if (options.groqKey.isBlank() || options.chatModel.isBlank()) { error("请先在设置中填写 Groq API Key 和问答模型"); return }
        if (current.source == current.target) { error("请选择不同的原文和译文语言"); return }
        val active = try { LiveTranslation(link.codec, ai, options, current.source, current.target) }
            catch (e: IllegalArgumentException) { error(e.message); return }
            catch (_: LinkageError) { error("手机无法加载语音检测组件，请重新安装应用"); return }
        stopPlayback()
        error(null)
        session = active
        live.value = LiveState(current.source, current.target, listening = true)
        liveJob = viewModelScope.launch {
            try {
                coroutineScope {
                    val monitor = launch {
                        var lastCount = 0L
                        var idleSeconds = 0
                        while (live.value.listening) {
                            delay(1000)
                            if (!live.value.listening) break
                            idleSeconds = if (active.received == lastCount) idleSeconds + 1 else 0
                            check(idleSeconds < 8) { "未收到眼镜音频，请重新连接" }
                            lastCount = active.received
                            live.value = live.value.copy(elapsed = live.value.elapsed + 1, lost = active.lost, pending = active.pending)
                        }
                    }
                    active.run { caption ->
                        val history = live.value.captions
                        val previous = if (history.firstOrNull()?.id == caption.id) history.drop(1) else history
                        live.value = live.value.copy(captions = listOf(caption) + previous.take(59), pending = active.pending)
                    }
                    monitor.cancel()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error(e.message ?: "实时翻译中断") }
            finally { if (session === active) releaseLive() }
        }
        ble.setAudio(true)
    }

    fun stopLive() {
        if (!live.value.listening) return
        val active = session ?: return
        live.value = live.value.copy(listening = false, finishing = true, lost = active.lost, speech = SpeechPhase.WAITING)
        ble.setAudio(false)
        try { active.finish() }
        catch (e: Exception) { cancelLive(); error(e.message) }
    }

    fun cancelLive() {
        liveJob?.cancel()
        if (session != null) releaseLive()
    }

    private fun releaseLive() {
        val listening = live.value.listening
        session?.close()
        session = null
        liveJob = null
        live.value = live.value.copy(listening = false, finishing = false, pending = 0, speech = SpeechPhase.WAITING)
        if (listening) ble.setAudio(false)
    }
    fun latestPhotoBytes() = mutable.value.photos.lastOrNull()?.jpeg
    fun transcribe() {
        val recording = wav ?: return
        val options = config.value
        runAi("正在转写录音…") {
            val text = ai.transcribe(options, recording)
            if (wav === recording) mutable.value = state.value.copy(question = text, originalText = text, translatedText = "")
        }
    }
    fun editOriginal(text: String) {
        mutable.value = state.value.copy(originalText = text, translatedText = "")
    }

    fun selectTarget(language: TranslationLanguage) {
        mutable.value = state.value.copy(targetLanguage = language, translatedText = "")
    }

    fun translateInput() {
        val recording = wav
        val current = state.value
        val target = current.targetLanguage
        val options = settings.value
        if (current.recording || (current.originalText.isBlank() && recording == null)) return
        runAi(if (current.originalText.isBlank()) "正在识别录音语言并转写…" else "正在翻译…") {
            val source = current.originalText.ifBlank { ai.transcribe(options, checkNotNull(recording)) }
            if (wav !== recording || state.value.originalText != current.originalText) return@runAi
            mutable.value = state.value.copy(originalText = source, translatedText = "", working = "正在翻译…")
            val translation = ai.translate(options, source, target)
            if (wav === recording && state.value.originalText == source && state.value.targetLanguage == target) {
                mutable.value = state.value.copy(translatedText = translation)
            }
        }
    }

    fun playback() {
        if (state.value.wakeActive) return
        val bytes = wav ?: return
        stopPlayback()
        try {
            val file = File(getApplication<Application>().cacheDir, "last-recording.wav").apply { writeBytes(bytes) }
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { stopPlayback() }
                setOnErrorListener { _, _, _ -> stopPlayback(); error("录音播放失败"); true }
                prepare(); start()
            }
            mutable.value = mutable.value.copy(playing = true)
        } catch (e: Exception) { stopPlayback(); error("录音播放失败") }
    }
    fun stopPlayback() { player?.release(); player = null; mutable.value = mutable.value.copy(playing = false) }
    override fun onCleared() {
        reader.close()
        cancelLive()
        stopVideo(); ble.disconnect(); stopPlayback()
        state.value.videoFile?.delete()
        listOf("last-recording.wav", "last-received.jpg").forEach { File(getApplication<Application>().cacheDir, it).delete() }
        super.onCleared()
    }
}
