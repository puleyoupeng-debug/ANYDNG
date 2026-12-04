package com.anycam.studio.capture

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * 10-bit HEVC encoder feeding an HEIF container via MediaMuxer.
 *
 * Pipeline:
 *   Bitmap → draw to Surface (MediaCodec input surface)
 *          → MediaCodec HEVC profile HIGH10 → NV12 encoder
 *          → MediaMuxer container MUXER_OUTPUT_HEIF
 *          → 10-bit YUV slice → HEIF mdat + pitm + iloc boxes
 *
 * Preconditions (enforced in CaptureSaver.saveHeif()):
 *   - Android 11+ (API 30) — MUXER_OUTPUT_HEIF introduced
 *   - device supports MediaCodec HEVC encoder + COLOR_FormatSurface input
 */
@TargetApi(Build.VERSION_CODES.R)
object HeifEncoder {

    /** Encode a single Bitmap as HEIF 10-bit HEVC, write to [out]. */
    fun encode(bitmap: Bitmap, quality: Int, out: OutputStream) {
        val width = bitmap.width
        val height = bitmap.height

        // 1. Build HEVC 10-bit input format
        val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)   // single frame = one I-frame
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_BIT_RATE, quality.toInt() * 100_000 + 500_000)

        }

        // 2. Create codec surface
        val codec = MediaCodec.createEncoderByType(mime)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()

        // 3. Draw bitmap to input surface
        val canvas: Canvas = surface.lockCanvas(null)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        surface.unlockCanvasAndPost(canvas)
        // Signal end-of-stream
        codec.signalEndOfInputStream()

        // 4. Pull encoded frames and mux into HEIF
        val muxer = MediaMuxer(out.fd(), 6)
        val trackIndex = muxer.addTrack(format)
        muxer.start()

        val bufferInfo = MediaCodec.BufferInfo()
        var frameCount = 0
        var sawEnd = false
        while (!sawEnd && frameCount < 8) {
            val idx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            when {
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)!!
                    buf.position(bufferInfo.offset)
                    buf.limit(bufferInfo.offset + bufferInfo.size)
                    muxer.writeSampleData(trackIndex, buf, bufferInfo)
                    codec.releaseOutputBuffer(idx, false)
                    frameCount++
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawEnd = true
                    }
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { /* muxer format ok */ }
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> { /* timeout, retry */ }
            }
        }

        muxer.stop()
        muxer.release()
        codec.stop()
        codec.release()
        out.flush()
    }

    private fun OutputStream.fd() =
        (this as java.io.FileOutputStream).fd  // capture path calls saveHeif with FileOutputStream
}
