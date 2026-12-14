package com.glassesminds.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Mint = Color(0xff9be8cc)
private val Background = Color(0xff101919)
private val Panel = Color(0xff1b2928)
private val Muted = Color(0xffa0b3ae)

class MainActivity : ComponentActivity() {
    private val app get() = application as GlassesApp
    internal val model by lazy { app.model }
    internal val phoneListening get() = listening
    private var speech: SpeechRecognizer? = null
    private var listening by mutableStateOf(false)
    private var mapPermission: CompletableDeferred<Boolean>? = null
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!PhoneLocation.allowed(this)) mapPermission?.complete(false)
        else if (app.resumed === this) mapPermission?.complete(true)
    }
    internal suspend fun requestMapLocation(): Boolean {
        if (PhoneLocation.allowed(this)) return true
        val request = CompletableDeferred<Boolean>()
        mapPermission = request
        return try {
            locationPermission.launch(PhoneLocation.permissions)
            request.await()
        } finally { mapPermission = null }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        app.attach()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Mint, onPrimary = Color(0xff12352a),
                background = Background, surface = Background, surfaceVariant = Panel, onSurfaceVariant = Muted,
                secondaryContainer = Color(0xff285246), onSecondaryContainer = Mint)) {
                val voiceNames by model.reader.voices.collectAsStateWithLifecycle()
                val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                    if (!allowed) model.error("未允许通知，后台打开应用时需先返回助手。")
                }
                val state by model.state.collectAsStateWithLifecycle()
                val ble by model.ble.state.collectAsStateWithLifecycle()
                val settings by model.settings.collectAsStateWithLifecycle()
                var tab by rememberSaveable { mutableIntStateOf(0) }
                var pendingPermission by remember { mutableStateOf("") }
                val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
                    if (results.values.all { it }) {
                        if (pendingPermission == "ble") model.ble.scan() else startSpeech()
                    } else model.error("权限未允许。可在系统设置 → GlassesMinds → 权限中开启。")
                    pendingPermission = ""
                }
                val savePhoto = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg"), ::exportResult)
                val saveVideo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
                    val source = model.state.value.videoFile
                    if (uri != null && source != null) lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val output = contentResolver.openOutputStream(uri) ?: error("无法打开保存位置")
                                output.use { dest -> source.inputStream().use { it.copyTo(dest) } }
                            }
                            android.widget.Toast.makeText(this@MainActivity, "视频已保存", android.widget.Toast.LENGTH_SHORT).show()
                        } catch (_: Exception) { model.error("视频保存失败，请重选位置") }
                    }
                }
                val saveAudio = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav"), ::exportResult)
                fun requestScan() {
                    val required = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                    if (required.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) model.ble.scan()
                    else { pendingPermission = "ble"; permissions.launch(required) }
                }
                fun requestSpeech() {
                    if (listening) { speech?.cancel(); listening = false; return }
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startSpeech()
                    else { pendingPermission = "speech"; permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
                }
                Scaffold(containerColor = Background, bottomBar = {
                    NavigationBar(containerColor = Panel) {
                        listOf("眼镜" to "◉", "助手" to "✦", "同传" to "译", "设置" to "☷").forEachIndexed { index, item ->
                            NavigationBarItem(selected = tab == index, onClick = {
                                if (tab == 2 && index != tab) model.stopLive()
                                tab = index
                            },
                                icon = { Text(item.second, fontSize = 22.sp) }, label = { Text(item.first) })
                        }
                    }
                }) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                        Row(Modifier.fillMaxWidth().padding(22.dp, 18.dp), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text("GLASSES / MINDS", color = Mint, fontSize = 13.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                                Text(when (tab) { 0 -> "看见眼前"; 1 -> "随时问一问"; 2 -> "实时翻译"; else -> "连接你的服务" }, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(if (ble.ready) "● 已连接" else "○ 未连接", color = if (ble.ready) Mint else Muted, fontSize = 12.sp)
                        }
                        state.error?.let { message ->
                            Surface(color = Color(0xff4b302a), shape = RoundedCornerShape(12.dp), modifier = Modifier.padding(horizontal = 20.dp).fillMaxWidth()) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(message, Modifier.weight(1f), fontSize = 13.sp)
                                    TextButton(onClick = { model.error(null) }) { Text("关闭") }
                                }
                            }
                        }
                        when (tab) {
                            0 -> DeviceScreen(state, ble, model, ::requestScan,
                                { model.pendingExport = model.latestPhotoBytes(); savePhoto.launch("glasses-${System.currentTimeMillis()}.jpg") },
                                { saveVideo.launch("glasses-${System.currentTimeMillis()}.mp4") }, { tab = 1 })
                            1 -> AssistantScreen(state, ble, model, listening, ::requestSpeech,
                                { model.speak(state.answer) }, { model.reader.stop() },
                                { enabled ->
                                    model.setWake(enabled)
                                    if (enabled && model.wakeRequested && Build.VERSION.SDK_INT >= 33 &&
                                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                                        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                },
                                { model.pendingExport = model.recordingBytes(); saveAudio.launch("glasses-${System.currentTimeMillis()}.wav") })
                            2 -> LiveScreen(ble, model) { tab = 0 }
                            3 -> SettingsScreen(settings, voiceNames, { model.speak("你好，我是你的眼镜助手。", it) }, model.reader::stop) { if (model.saveSettings(it)) tab = 0 }
                        }
                    }
                }
            }
        }
    }
    private fun exportResult(uri: Uri?) {
        val bytes = model.pendingExport
        model.pendingExport = null
        if (uri == null) return
        if (bytes == null) { model.error("会话已结束，无法保存，请重新拍摄或录音"); return }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = contentResolver.openOutputStream(uri) ?: error("无法打开保存位置")
                    output.use { it.write(bytes) }
                }
            } catch (_: Exception) { model.error("保存失败，请检查目标文件夹") }
        }
    }
    private fun startSpeech() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { model.error("手机未安装语音识别服务，可使用眼镜录音转写或键盘输入"); return }
        model.reader.stop(); speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { listening = true }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { listening = false }
                override fun onError(error: Int) { listening = false; model.error("语音识别未完成（$error），请重试或输入文字") }
                override fun onResults(results: Bundle?) {
                    listening = false
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { model.question(it) }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN"))
        }
        listening = true
    }
    override fun onResume() {
        super.onResume()
        app.resumed = this
        if (PhoneLocation.allowed(this)) {
            mapPermission?.complete(true)
            if (model.wakeRequested && !app.locationServiceActive) {
                startService(Intent(this, JarvisService::class.java).setAction(JarvisService.REFRESH))
            }
        }
    }
    override fun onPause() {
        if (app.resumed === this) app.resumed = null
        super.onPause()
    }
    override fun onStop() {
        if (!isChangingConfigurations) model.cancelLive()
        speech?.cancel()
        listening = false
        if (!model.wakeRequested) model.reader.stop()
        if (model.state.value.recording) model.stopRecording()
        model.stopVideo()
        model.stopPlayback()
        super.onStop()
    }
    override fun onDestroy() {
        mapPermission?.complete(false)
        speech?.destroy()
        app.detach(isChangingConfigurations)
        super.onDestroy()
    }
}

@Composable private fun CardSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Panel, shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}
@Composable private fun DeviceScreen(state: ScreenState, ble: BleState, model: GlassesViewModel,
    scan: () -> Unit, save: () -> Unit, saveVideo: () -> Unit, assistant: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        CardSection("XIAO ESP32S3 · OpenGlass") {
            Text(ble.status, color = Muted, fontSize = 14.sp)
            if (ble.ready) {
                Text("MTU ${ble.mtu}  ·  ${if (ble.codec == 11) "μ-law" else "PCM"} / 8 kHz", color = Mint, fontSize = 12.sp)
                OutlinedButton(onClick = { model.ble.disconnect() }) { Text("断开连接") }
            } else {
                Button(onClick = if (ble.scanning) ({ model.ble.stopScan() }) else scan, enabled = !ble.busy) {
                    Text(if (ble.scanning) "停止搜索" else "搜索眼镜")
                }
                ble.devices.forEach { device ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = !ble.busy) { model.ble.connect(device.address) }
                        .padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column { Text(device.name, color = Mint); Text(device.address, color = Muted, fontSize = 11.sp) }
                        Text("${device.rssi} dBm  ›", color = Muted)
                    }
                }
                if (ble.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!ble.scanning && ble.devices.isEmpty()) Text("让眼镜保持开机，并断开其他手机的连接。", color = Muted, fontSize = 12.sp)
            }
        }
        val latest = state.photos.lastOrNull()
        Box(Modifier.fillMaxWidth().height(320.dp).clip(RoundedCornerShape(24.dp)).background(Panel), contentAlignment = Alignment.Center) {
            if (state.streaming) {
                val frame = state.videoFrame
                if (frame == null) Text("等待第一帧…", color = Muted)
                else Image(frame.asImageBitmap(), "眼镜视频", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            } else if (latest == null) Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("◎", color = Mint, fontSize = 60.sp)
                Text("把眼前，带进对话", fontSize = 20.sp)
                Text("连接眼镜后拍摄第一张照片", color = Muted, fontSize = 13.sp)
            } else Image(latest.image.asImageBitmap(), "眼镜拍摄的最新照片", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            if (state.capturing) Surface(Modifier.align(Alignment.BottomCenter).padding(16.dp), color = Color(0xdd101919), shape = RoundedCornerShape(16.dp)) {
                Text("正在接收 · ${ble.photoBytes / 1024} KB", Modifier.padding(12.dp), color = Mint)
            }
        }
        Button(onClick = model::capture, enabled = ble.ready && !ble.busy && !state.capturing && !state.streaming,
            modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(18.dp)) {
            Text(if (state.capturing) "拍摄中…" else "拍一张", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { if (state.streaming) model.stopVideo() else model.startVideo() },
                enabled = state.streaming || (ble.ready && ble.supportsVideo && !ble.busy && !state.capturing)) {
                Text(if (state.streaming) "关闭视频流" else "开启视频流")
            }
            if (state.videoFile != null && !state.streaming) TextButton(onClick = saveVideo) { Text("保存视频 MP4") }
        }
        if (ble.ready && !ble.supportsVideo) Text("当前眼镜固件不支持视频流", color = Muted)
        else Text("开启时录制无声视频，关闭后可保存。", color = Muted, fontSize = 12.sp)
        if (latest != null) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.photos, key = { it.id }) { photo -> Image(photo.image.asImageBitmap(), "已接收照片",
                    Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.Crop) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { model.describeLatest(); assistant() }, enabled = state.working == null) { Text("识别画面") }
                TextButton(onClick = save) { Text("保存照片") }
                TextButton(onClick = model::clearPhotos) { Text("清空") }
            }
            Text("会话保留最近 8 张照片。识别画面或提问时，照片会发送到你配置的图像服务。", color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable private fun AssistantScreen(state: ScreenState, ble: BleState, model: GlassesViewModel,
    listening: Boolean, speech: () -> Unit, speak: () -> Unit, stopSpeak: () -> Unit, toggleWake: (Boolean) -> Unit, saveAudio: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        CardSection("关于眼前，也关于日常") {
            if (ble.supportsWake) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Jarvis 语音唤醒", Modifier.weight(1f), color = if (ble.wakeEnabled) Mint else Color.White)
                    Switch(checked = ble.wakeEnabled, onCheckedChange = toggleWake, enabled = !ble.busy)
                }
                Text("说 Jarvis，稍停后提问。唤醒后将这句话交给 Groq 转写。切页和后台仍可用，可在通知栏关闭。",
                    color = Muted, fontSize = 12.sp)
            }
            Text("${state.photos.size} 张照片在当前会话中", fontSize = 12.sp, color = Mint)
            OutlinedTextField(value = state.question, onValueChange = model::question, label = { Text("你想知道什么？") },
                enabled = !state.wakeActive,
                placeholder = { Text("例如：明天天气怎么样？附近有哪些咖啡店？") }, modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = model::ask, enabled = state.working == null && state.question.isNotBlank()) { Text("发送问题") }
                OutlinedButton(onClick = speech, enabled = !state.wakeActive) { Text(if (listening) "停止聆听" else "手机语音输入") }
            }
            if (listening) Text("正在聆听…", color = Mint)
            state.working?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(it, Modifier.weight(1f), color = Muted)
                    TextButton(onClick = model::cancelAi) { Text("取消") }
                }
            }
        }
        if (state.answer.isNotBlank()) CardSection("助手回复") {
            Text(state.answer, fontSize = 17.sp, lineHeight = 28.sp)
            Row { TextButton(onClick = speak) { Text("朗读") }; TextButton(onClick = stopSpeak) { Text("停止播报") } }
        }
        CardSection("眼镜麦克风") {
            Text("8 kHz 单声道 · 最长 60 秒", color = Muted, fontSize = 12.sp)
            Text("%.1f 秒".format(state.seconds), fontSize = 32.sp, color = if (state.recording) Mint else Color.White)
            if (state.audioLoss > 0) Text("检测到 ${state.audioLoss} 个丢包，录音可能不连续", color = Color(0xffffc58a), fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (state.recording) model.stopRecording() else model.startRecording() }, enabled = ble.ready && !ble.busy && !state.wakeActive) {
                    Text(if (state.recording) "结束录音" else "眼镜录音")
                }
                if (state.hasRecording) OutlinedButton(enabled = !state.wakeActive, onClick = { if (state.playing) model.stopPlayback() else model.playback() }) {
                    Text(if (state.playing) "停止回放" else "回放录音")
                }
            }
            if (state.hasRecording) Row {
                TextButton(onClick = model::transcribe, enabled = state.working == null) { Text("转为问题文字") }
                TextButton(onClick = saveAudio) { Text("保存 WAV") }
            }
            Text("转写会把录音发送到 Groq；文字填入上方后，由你发送问题。", color = Muted, fontSize = 12.sp)
        }
        CardSection("多语种翻译") {
            val idle = state.working == null && !state.recording
            OutlinedTextField(value = state.originalText, onValueChange = model::editOriginal,
                enabled = idle, modifier = Modifier.fillMaxWidth(), minLines = 2,
                label = { Text("原文") }, placeholder = { Text("输入文字，或留空使用刚录的眼镜音频") })
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { menuOpen = true }, enabled = idle) { Text("译为${state.targetLanguage.label}") }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    TranslationLanguage.entries.forEach { language ->
                        DropdownMenuItem(text = { Text(language.label) }, onClick = {
                            model.selectTarget(language); menuOpen = false
                        })
                    }
                }
            }
            Button(onClick = model::translateInput, enabled = idle && (state.hasRecording || state.originalText.isNotBlank())) {
                Text(if (state.originalText.isBlank() && state.hasRecording) "转写并翻译录音" else "翻译原文")
            }
            if (state.translatedText.isNotBlank()) {
                Text("${state.targetLanguage.label}译文", color = Muted)
                androidx.compose.foundation.text.selection.SelectionContainer { Text(state.translatedText) }
            }
            Text("使用设置中的 Groq 服务。翻译录音时上传音频；修改原文或更换目标语言后，只发送文字。", color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable private fun LanguagePicker(
    selected: TranslationLanguage?, source: Boolean, enabled: Boolean, onPick: (TranslationLanguage?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Text((selected?.label ?: "自动识别") + " ▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (source) DropdownMenuItem(text = { Text("自动识别") }, onClick = { onPick(null); open = false })
            TranslationLanguage.entries.forEach { language ->
                DropdownMenuItem(text = { Text(language.label) }, onClick = { onPick(language); open = false })
            }
        }
    }
}

@Composable private fun LiveScreen(ble: BleState, model: GlassesViewModel, connect: () -> Unit) {
    val live by model.liveState.collectAsStateWithLifecycle()
    val view = LocalView.current
    DisposableEffect(view, live.listening) {
        val original = view.keepScreenOn
        if (live.listening) view.keepScreenOn = true
        onDispose { view.keepScreenOn = original }
    }
    val list = rememberLazyListState()
    LaunchedEffect(live.captions.firstOrNull()?.id) {
        if (live.captions.isNotEmpty() && list.firstVisibleItemIndex <= 1) list.scrollToItem(0)
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            LanguagePicker(live.source, source = true, enabled = !live.active) { model.liveLanguages(it, live.target) }
            Text("→", color = Mint, fontSize = 22.sp)
            LanguagePicker(live.target, source = false, enabled = !live.active) { model.liveLanguages(live.source, requireNotNull(it)) }
        }
        when {
            live.listening -> Button(onClick = model::stopLive, modifier = Modifier.fillMaxWidth()) {
                Text("停止收音  ·  %02d:%02d".format(live.elapsed / 60, live.elapsed % 60))
            }
            live.finishing -> OutlinedButton(onClick = model::cancelLive, modifier = Modifier.fillMaxWidth()) { Text("正在完成翻译 · 取消") }
            !ble.ready -> Button(onClick = connect, modifier = Modifier.fillMaxWidth()) { Text("前往连接眼镜") }
            else -> Button(onClick = model::startLive, enabled = !ble.busy, modifier = Modifier.fillMaxWidth()) { Text("开始实时翻译") }
        }
        if (live.listening) {
            val status = when (live.speech) {
                SpeechPhase.WAITING -> "等待说话"
                SpeechPhase.SPEAKING -> "正在收音"
                SpeechPhase.PAUSED -> "等待续说"
            }
            val progress = if (live.pending > 0) " · 正在处理 ${live.pending} 段语音" else ""
            Text(status + progress, color = Mint, fontSize = 13.sp)
        } else if (!live.finishing) {
            Text("开口自动收音，停顿后将这句话发送至 Groq 翻译。切换页面会停止收音，新会话会清空字幕。", color = Muted, fontSize = 13.sp)
        }
        if (live.lost > 0) Text("蓝牙丢包 ${live.lost} 个，字幕可能不完整", color = Color(0xffffc58a), fontSize = 13.sp)
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 20.dp)) {
            items(live.captions, key = { it.id }) { caption ->
                Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(caption.original, color = Muted, fontSize = 16.sp, lineHeight = 24.sp)
                            if (caption.translation.isNotEmpty()) Text(caption.translation, fontSize = 21.sp, lineHeight = 30.sp)
                            if (!caption.complete) Text(if (live.active) "翻译中…" else "翻译中断", color = Mint, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun SettingsScreen(saved: AppSettings, voices: List<Pair<String, String>>, preview: (String) -> Unit, stop: () -> Unit, onSave: (AppSettings) -> Unit) {
    var options by remember(saved) { mutableStateOf(saved) }
    var voicesOpen by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        CardSection("图像理解 · Ollama") {
            Text("填写电脑的局域网 IP。localhost 指手机本身。", fontSize = 12.sp, color = Muted)
            Field("Ollama 地址", options.ollamaUrl, "http://192.168.1.10:11434") { options = options.copy(ollamaUrl = it) }
            Field("图像模型", options.visionModel) { options = options.copy(visionModel = it) }
        }
        CardSection("问答与转写 · Groq") {
            OutlinedTextField(options.groqKey, { options = options.copy(groqKey = it) }, label = { Text("Groq API Key") },
                modifier = Modifier.fillMaxWidth(), singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Field("问答与翻译模型", options.chatModel) { options = options.copy(chatModel = it) }
            Text("Key 在手机上加密保存，不随 APK 分发。", fontSize = 12.sp, color = Muted)
        }
        CardSection("天气与周边 · 高德 MCP") {
            OutlinedTextField(options.amapKey, { options = options.copy(amapKey = it.trim()) },
                label = { Text("高德 Web 服务 Key") }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Text("指定城市或地标无需定位。查询本地天气或周边时，手机按需向高德发送位置。首次请在前台允许定位，后台 Jarvis 也可使用。", color = Muted, fontSize = 12.sp)
            Text("未填写高德 Key 时，可沿用旧版天气服务。", color = Muted, fontSize = 12.sp)
            Field("原 MCP API 地址", options.weatherUrl, "http://192.168.1.10:5000/api") { options = options.copy(weatherUrl = it) }
        }
        CardSection("照片与声音") {
            Text("照片旋转角度", color = Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0, 90, 180, 270).forEach { rotation ->
                    FilterChip(selected = options.rotation == rotation, onClick = { options = options.copy(rotation = rotation) }, label = { Text("$rotation°") })
                }
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = options.mirrorPhoto, role = Role.Switch,
                    onValueChange = { options = options.copy(mirrorPhoto = it) }
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("照片左右镜像", Modifier.weight(1f))
                Switch(checked = options.mirrorPhoto, onCheckedChange = null)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("自动朗读回复", Modifier.weight(1f)); Switch(options.autoSpeak, { options = options.copy(autoSpeak = it) })
            }
            Box {
                OutlinedButton(onClick = { voicesOpen = true }) {
                    Text(voices.firstOrNull { it.first == options.voiceName }?.second ?: "内置中文 · 快速离线")
                }
                DropdownMenu(expanded = voicesOpen, onDismissRequest = { voicesOpen = false }, modifier = Modifier.heightIn(max = 320.dp)) {
                    DropdownMenuItem(text = { Text("内置中文 · 快速离线") }, onClick = { options = options.copy(voiceName = ""); voicesOpen = false })
                    voices.forEach { (name, label) -> DropdownMenuItem(text = { Text(label, fontSize = 12.sp) },
                        onClick = { options = options.copy(voiceName = name); voicesOpen = false }) }
                }
            }
            Row {
                TextButton(onClick = { preview(options.voiceName) }) { Text("试听音色") }
                TextButton(onClick = stop) { Text("停止试听") }
            }
        }
        Button(onClick = { onSave(options) }, modifier = Modifier.fillMaxWidth().height(54.dp)) { Text("保存设置") }
        Text("照片和录音仅在当前会话保留，需留存时请使用保存按钮。", color = Muted, fontSize = 12.sp)
    }
}
@Composable private fun Field(label: String, value: String, placeholder: String = "", change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, placeholder = { Text(placeholder) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
}
