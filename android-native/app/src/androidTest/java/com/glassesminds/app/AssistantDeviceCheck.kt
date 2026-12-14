package com.glassesminds.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Bundle
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Only the synthetic phrase below may reach the network during this test. */
class AssistantDeviceCheck : Instrumentation() {
    private var mode = ""
    override fun onCreate(args: Bundle) {
        mode = args.getString("mode").orEmpty()
        start()
    }

    private fun await(label: String, seconds: Int = 15, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + seconds * 1000
        do {
            var ready = false
            runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Timeout: $label")
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            lateinit var model: GlassesViewModel
            runOnMainSync { model = activity.model }
            val app = activity.application as GlassesApp
            val icon = activity.getDrawable(app.applicationInfo.icon) as AdaptiveIconDrawable
            val preview = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, 256, 256)
            icon.draw(Canvas(preview))
            check(preview.getPixel(128, 128) != preview.getPixel(32, 128))
            app.openFileOutput("launcher-check.png", 0).use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val commands = listOf("打开淘宝", "打开网易云音乐", "打开B站")
            for (text in commands) {
                val target = checkNotNull(AppCommands.target(text))
                val intent = runBlocking { AppCommands.resolve(activity.packageManager, target) }
                check(intent.component?.packageName == AppCommands.knownPackage(target))
                result.putString(text, intent.component?.packageName)
            }
            if (mode in listOf("0", "1", "2")) {
                runOnMainSync { model.question(commands[mode.toInt()]); model.ask() }
                await("foreground launch") { app.resumed == null && model.state.value.answer.startsWith("正在打开") }
            } else if (mode == "wake") {
                val audio = sample()
                runOnMainSync { model.ble.scan() }
                await("scan") { model.ble.state.value.devices.isNotEmpty() }
                runOnMainSync { model.ble.connect(model.ble.state.value.devices.single().address) }
                await("connect", 25) { model.ble.state.value.ready }
                check(model.ble.state.value.codec == 1)
                val deliver = model.ble.onAudio
                runOnMainSync {
                    model.ble.onAudio = {}
                    model.setWake(true)
                }
                await("wake subscription") { model.ble.state.value.wakeEnabled && !model.ble.state.value.busy }
                runOnMainSync { activity.moveTaskToBack(true) }
                await("background") { app.resumed == null && !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) }
                SystemClock.sleep(1200)
                runOnMainSync { model.ble.onWake() }
                await("capturing") { model.state.value.wakeActive && model.ble.state.value.audioEnabled }
                runOnMainSync {
                    for (i in 0 until audio.size / 80) {
                        val packet = ByteBuffer.allocate(163).order(ByteOrder.LITTLE_ENDIAN)
                        packet.putShort(i.toShort()).put(0)
                        repeat(80) { packet.putShort(audio[i * 80 + it]) }
                        deliver(packet.array())
                    }
                }
                await("answer", 55) { !model.state.value.wakeActive }
                result.putString("question", model.state.value.question)
                result.putString("answer", model.state.value.answer.take(70))
                result.putString("error", model.state.value.error)
                result.putBoolean("stillEnabled", model.ble.state.value.wakeEnabled)
                result.putBoolean("speaking", model.reader.speaking)
                await("speech", 60) { !model.reader.speaking }
                check(model.state.value.answer.isNotBlank() && model.state.value.error == null)
                runOnMainSync { model.setWake(false) }
                await("unsubscribe") { !model.ble.state.value.wakeEnabled }
                runOnMainSync { model.ble.disconnect() }
            } else {
                val begin = SystemClock.elapsedRealtime()
                runOnMainSync { model.reader.speak("1 + 1 = 2，因为把两个一合并后得到两个单位，即二。如果您有其他具体问题，请告诉我。", "", 0f) }
                await("offline audio", 60) { !model.reader.speaking }
                result.putLong("totalMs", SystemClock.elapsedRealtime() - begin)
                check(model.state.value.error == null) { model.state.value.error.orEmpty() }
                result.putString("offline", "ok")
            }
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            result.putString("failure", e.stackTraceToString().take(800))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun sample(): ShortArray {
        val tts = OfflineTts(targetContext.assets, OfflineTtsConfig(model = OfflineTtsModelConfig(
            vits = OfflineTtsVitsModelConfig(model = "tts/model.int8.onnx", lexicon = "tts/lexicon.txt", tokens = "tts/tokens.txt"))))
        try {
            val audio = tts.generate("请问，一加一等于几？", 0, 0.95f)
            check(audio.samples.any { kotlin.math.abs(it) > 0.01f })
            return ShortArray(2400) + ShortArray(audio.samples.size * 8000 / audio.sampleRate) {
                val base = (it.toLong() * audio.sampleRate / 8000).toInt()
                val window = audio.sampleRate / 8000
                val avg = (0 until window).sumOf { i -> audio.samples[base + i].toDouble() } / window
                (avg * 25000).toInt().coerceIn(-32768, 32767).toShort()
            } + ShortArray(16000)
        } finally { tts.release() }
    }
}
