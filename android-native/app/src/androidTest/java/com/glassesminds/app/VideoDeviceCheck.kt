package com.glassesminds.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.SystemClock

/** Hardware regression check. Run with -e address <known OpenGlass BLE address>. */
class VideoDeviceCheck : Instrumentation() {
    private lateinit var address: String
    override fun onCreate(arguments: Bundle) {
        address = arguments.getString("address") ?: error("Pass the target BLE address")
        start()
    }

    private fun waitFor(seconds: Int, description: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + seconds * 1000L
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { description }
            SystemClock.sleep(100)
        }
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val intent = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = startActivitySync(intent) as MainActivity
            lateinit var model: GlassesViewModel
            runOnMainSync { model = activity.model; model.ble.scan() }
            waitFor(15, "target not discovered") { model.ble.state.value.devices.any { it.address.equals(address, true) } }
            runOnMainSync { model.ble.connect(address) }
            waitFor(20, "BLE not ready") { model.ble.state.value.ready }
            check(model.ble.state.value.supportsVideo)
            repeat(2) { run ->
                runOnMainSync { model.startVideo() }
                waitFor(18, "no first frame: ${model.state.value.error}") { model.state.value.videoFrame != null }
                val first = model.state.value.videoFrame
                waitFor(8, "preview froze") { model.state.value.videoFrame !== first }
                SystemClock.sleep(3500)
                runOnMainSync { model.stopVideo() }
                check(model.state.value.error == null) { model.state.value.error.orEmpty() }
                val clip = checkNotNull(model.state.value.videoFile)
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(clip.path)
                    check(extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME) == "video/avc")
                    extractor.selectTrack(0)
                    var frames = 0
                    while (extractor.sampleTime >= 0) { frames++; extractor.advance() }
                    check(frames >= 3) { "Only $frames encoded frames" }
                    result.putInt("clip${run + 1}_frames", frames)
                } finally { extractor.release() }
                val decoder = MediaMetadataRetriever()
                try {
                    decoder.setDataSource(clip.path)
                    val frame = checkNotNull(decoder.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST))
                    check(setOf(frame.width, frame.height) == setOf(240, 320))
                    frame.recycle()
                } finally { decoder.release() }
            }
            runOnMainSync { model.ble.disconnect() }
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            result.putString("error", e.stackTraceToString()); finish(Activity.RESULT_CANCELED, result)
        }
    }
}
