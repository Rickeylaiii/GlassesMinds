package com.glassesminds.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Record through the production BLE path; play a reference tone on the phone. */
class AudioDeviceCheck : Instrumentation() {
    private lateinit var address: String
    private var useSpeech = false
    override fun onCreate(args: Bundle) {
        address = requireNotNull(args.getString("address"))
        useSpeech = args.getString("reference") == "speech"
        start()
    }
    private fun waitFor(seconds: Int, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + seconds * 1000
        while (!predicate()) { check(SystemClock.elapsedRealtime() < end) { "Timed out" }; SystemClock.sleep(100) }
    }
    override fun onStart() {
        val result = Bundle()
        try {
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            lateinit var model: GlassesViewModel
            runOnMainSync { model = activity.model; model.ble.scan() }
            waitFor(16) { model.ble.state.value.devices.any { it.address.equals(address, true) } }
            runOnMainSync { model.ble.connect(address) }; waitFor(22) { model.ble.state.value.ready }
            result.putInt("mtu", model.ble.state.value.mtu)
            runOnMainSync { model.startRecording() }; waitFor(6) { model.state.value.seconds > .3f }
            SystemClock.sleep(1000)
            val reference = if (useSpeech) {
                val bytes = File(targetContext.cacheDir, "audio-check-reference.pcm").readBytes()
                require(bytes.size in 2..640000 && bytes.size % 2 == 0)
                val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                ShortArray(buffer.remaining()).also { buffer.get(it) }
            } else ShortArray(32000) { (7000 * sin(2 * PI * 997 * it / 16000)).toInt().toShort() }
            val samples = ShortArray(8000) + reference
            val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2).build()
            try {
                check(track.write(samples, 0, samples.size) == samples.size)
                track.setVolume(0f)
                track.play()
                SystemClock.sleep(250)
                val output = checkNotNull(track.routedDevice)
                result.putString("tone_output", if (output.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
                    "Bluetooth A2DP" else "Android output type ${output.type}")
                track.setVolume(1f)
                SystemClock.sleep(300L + reference.size * 1000L / 16000)
            }
            finally { track.release() }
            SystemClock.sleep(2000); runOnMainSync { model.stopRecording() }
            val wav = checkNotNull(model.recordingBytes()); File(targetContext.cacheDir,"audio-device-check.wav").writeBytes(wav)
            result.putFloat("seconds",model.state.value.seconds); result.putInt("packet_loss",model.state.value.audioLoss)
            runOnMainSync { model.playback() }; waitFor(2) { model.state.value.playing }; waitFor(12) { !model.state.value.playing }
            runOnMainSync { model.ble.disconnect() }
            val settings = model.settings.value
            if (settings.groqKey.isNotBlank()) {
                // Only synthetic text leaves this device during the network check.
                runBlocking {
                    for (language in listOf(TranslationLanguage.FRENCH, TranslationLanguage.JAPANESE)) {
                        result.putString(language.tag, AiClient().translate(settings, "The next train leaves at nine.", language))
                    }
                }
            } else result.putString("cloud", "no configured Groq key")
            finish(Activity.RESULT_OK,result)
        } catch(e: Throwable) { result.putString("error",e.stackTraceToString()); finish(Activity.RESULT_CANCELED,result) }
    }
}
