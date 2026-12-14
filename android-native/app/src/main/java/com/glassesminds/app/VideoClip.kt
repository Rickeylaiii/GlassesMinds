package com.glassesminds.app

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/** Encodes decoded BLE frames directly into AVC buffers, without a recorder Surface. */
internal class VideoClip(private val file: File, private val width: Int, private val height: Int) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val muxer: MediaMuxer
    private val pixels = IntArray(width * height)
    private val info = MediaCodec.BufferInfo()
    private val startNs = System.nanoTime()
    private var track = -1
    private var samples = 0
    private var lastPts = -1L

    init {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 600_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 5)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Exception) {
            codec.release()
            file.delete()
            throw e
        }
    }

    fun append(frame: Bitmap) {
        drain()
        val index = codec.dequeueInputBuffer(10_000)
        if (index < 0) return
        val image = checkNotNull(codec.getInputImage(index)) { "编码器不支持 YUV 输入" }
        frame.getPixels(pixels, 0, width, 0, 0, width, height)
        writeYuv(image)
        lastPts = maxOf(lastPts + 1, (System.nanoTime() - startNs) / 1000)
        codec.queueInputBuffer(index, 0, width * height * 3 / 2, lastPts, 0)
        drain()
    }

    private fun writeYuv(image: Image) {
        val planes = image.planes
        val buffers = planes.map { it.buffer }
        val base = buffers.map { it.position() }
        val stride = planes.map { it.rowStride }
        val step = planes.map { it.pixelStride }
        val yPlane = buffers[0]
        val uPlane = buffers[1]
        val vPlane = buffers[2]
        for (y in 0 until height) {
            var yi = base[0] + y * stride[0]
            var ui = base[1] + y / 2 * stride[1]
            var vi = base[2] + y / 2 * stride[2]
            for (x in 0 until width) {
                val color = pixels[y * width + x]
                val r = color ushr 16 and 255
                val g = color ushr 8 and 255
                val b = color and 255
                yPlane.put(yi, (16 + ((66 * r + 129 * g + 25 * b + 128) shr 8)).toByte())
                yi += step[0]
                if ((x or y) and 1 == 0) {
                    uPlane.put(ui, (128 + ((-38 * r - 74 * g + 112 * b + 128) shr 8)).toByte())
                    vPlane.put(vi, (128 + ((112 * r - 94 * g - 18 * b + 128) shr 8)).toByte())
                    ui += step[1]
                    vi += step[2]
                }
            }
        }
    }

    private fun drain(waitUs: Long = 0): Boolean {
        var index = codec.dequeueOutputBuffer(info, waitUs)
        while (index != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (index >= 0) {
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(index)), info)
                        samples++
                    }
                } finally { codec.releaseOutputBuffer(index, false) }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
            }
            index = codec.dequeueOutputBuffer(info, 0)
        }
        return false
    }

    fun finish(): File {
        try {
            val deadline = System.nanoTime() + 2_000_000_000L
            var eosQueued = false
            do {
                check(System.nanoTime() < deadline) { "编码器结束超时" }
                if (!eosQueued) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        codec.queueInputBuffer(index, 0, 0, lastPts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    }
                }
            } while (!drain(10_000))
            check(samples > 0) { "没有可保存的视频帧" }
            muxer.stop()
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            try { codec.release() } finally { muxer.release() }
        }
    }
}
