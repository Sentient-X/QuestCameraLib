package com.samusynth.questcamera.io

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sin

/**
 * The YUBI rig's load on the headset without the rig (bench reproduction of the head-camera stalls).
 *
 * Mirrors sx-rig-runtime's wrist path (media.rs): each of two wrist "cameras" delivers a 640x480 MJPEG
 * frame at [cameraHz] (the Sonix runs ~99 fps); frames on the 30 Hz grid are decoded in software to
 * NV12 and encoded by the SoC's hardware H.264 encoder (video/avc, 4 Mbps, 30 fps, 1 s GOP), and the
 * encoded stream is written to a file, as the rig writes its fragmented MP4. Two encoder threads emit
 * and parse the ESP32-C6 line protocol at 100 Hz (`<angle>` lines, a `# {json}` status line every
 * other one). The USB transport itself is not mimicked: no bus traffic reaches the headset's port.
 */
class RigLoadMimic(private val dir: File, private val cameraHz: Double = 99.0) {
    private val running = AtomicBoolean(false)
    private val threads = mutableListOf<Thread>()
    val framesIn = AtomicLong()
    val framesEncoded = AtomicLong()
    val encoderLines = AtomicLong()
    val lateFrames = AtomicLong()

    fun start() {
        running.set(true)
        val jpeg = syntheticJpeg()
        Log.i(TAG, "RIG MIMIC START jpeg=${jpeg.size} B camera_hz=$cameraHz")
        for (side in listOf("left", "right")) {
            threads += Thread({ wristCamera(side, jpeg) }, "mimic-wrist-$side")
            threads += Thread({ encoder(side) }, "mimic-encoder-$side")
        }
        threads.forEach { it.start() }
    }

    fun stop() {
        running.set(false)
        threads.forEach { it.join(5_000) }
        threads.clear()
        Log.i(TAG, "RIG MIMIC STOP frames_in=${framesIn.get()} encoded=${framesEncoded.get()} late=${lateFrames.get()} encoder_lines=${encoderLines.get()}")
    }

    /** A 640x480 picture with texture so the JPEG is the size of a real wrist frame. */
    private fun syntheticJpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        val random = java.util.Random(7)
        for (i in 0 until 4000) {
            paint.color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
            val x = random.nextInt(640).toFloat(); val y = random.nextInt(480).toFloat()
            canvas.drawRect(x, y, x + 2 + random.nextInt(24), y + 2 + random.nextInt(24), paint)
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    private fun wristCamera(side: String, jpeg: ByteArray) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 640, 480).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val out = FileOutputStream(File(dir, "mimic_${side}_wrist.h264"))
        val info = MediaCodec.BufferInfo()
        val period = (1e9 / cameraHz).toLong()
        val grid = 33_333_333L
        var next = SystemClock.elapsedRealtimeNanos()
        var lastSlot = -1L
        var index = 0L
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        var argb = IntArray(640 * 480)
        val transfer = ByteArray(jpeg.size)
        try {
            while (running.get()) {
                // One MJPEG frame arrives (the payload copy the UVC reader makes).
                System.arraycopy(jpeg, 0, transfer, 0, jpeg.size)
                framesIn.incrementAndGet()
                val now = SystemClock.elapsedRealtimeNanos()
                val slot = now / grid
                if (slot != lastSlot) {
                    lastSlot = slot
                    // Selected: software decode, convert to YUV, hardware encode.
                    val bitmap = BitmapFactory.decodeByteArray(transfer, 0, transfer.size, options)
                    bitmap.getPixels(argb, 0, 640, 0, 0, 640, 480)
                    bitmap.recycle()
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val image = codec.getInputImage(inIndex)!!
                        writeYuv(argb, image)
                        codec.queueInputBuffer(inIndex, 0, 640 * 480 * 3 / 2, index * grid / 1000, 0)
                        index += 1
                    }
                }
                drain(codec, info, out)
                next += period
                val sleep = next - SystemClock.elapsedRealtimeNanos()
                if (sleep > 0) Thread.sleep(sleep / 1_000_000, (sleep % 1_000_000).toInt())
                else { lateFrames.incrementAndGet(); if (sleep < -period * 10) next = SystemClock.elapsedRealtimeNanos() }
            }
        } finally {
            runCatching { codec.stop(); codec.release() }
            out.close()
        }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, out: FileOutputStream) {
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, 0)
            if (outIndex < 0) return
            val buffer = codec.getOutputBuffer(outIndex)!!
            val bytes = ByteArray(info.size)
            buffer.position(info.offset); buffer.get(bytes)
            out.write(bytes)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) framesEncoded.incrementAndGet()
            codec.releaseOutputBuffer(outIndex, false)
        }
    }

    private fun writeYuv(argb: IntArray, image: android.media.Image) {
        val (y, u, v) = image.planes
        val yBuf = y.buffer; val uBuf = u.buffer; val vBuf = v.buffer
        for (row in 0 until 480) {
            for (col in 0 until 640) {
                val p = argb[row * 640 + col]
                val r = (p shr 16) and 0xff; val g = (p shr 8) and 0xff; val b = p and 0xff
                yBuf.put(row * y.rowStride + col * y.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                if (row % 2 == 0 && col % 2 == 0) {
                    val ci = (row / 2) * u.rowStride + (col / 2) * u.pixelStride
                    val vi = (row / 2) * v.rowStride + (col / 2) * v.pixelStride
                    uBuf.put(ci, (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                    vBuf.put(vi, (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
                }
            }
        }
    }

    /** The ESP32-C6 encoder's 100 Hz stream, produced and parsed in-process. */
    private fun encoder(side: String) {
        val session = "%016x".format(java.util.Random().nextLong())
        var next = SystemClock.elapsedRealtimeNanos()
        var n = 0L
        val sb = StringBuilder()
        while (running.get()) {
            val t = n / 100.0
            val angle = 0.45 + 0.4 * sin(t * 2 * Math.PI / 4)
            sb.setLength(0)
            sb.append("%.6f\n".format(angle))
            if (n % 2 == 0L) sb.append("# {\"type\":\"state\",\"session\":\"$session\",\"ms\":${n * 10},\"gripper\":\"$side\",\"switch_enabled\":true,\"radians\":${"%.6f".format(angle)},\"encoder_ok\":true,\"event_id\":0,\"command\":\"NONE\"}\n")
            for (line in sb.split('\n')) {
                if (line.isEmpty() || line.startsWith("#")) continue
                val value = line.toDoubleOrNull() ?: continue
                if (value > 0.9599311) Log.w(TAG, "mimic encoder over limit")
                encoderLines.incrementAndGet()
            }
            n += 1
            next += 10_000_000L
            val sleep = next - SystemClock.elapsedRealtimeNanos()
            if (sleep > 0) Thread.sleep(sleep / 1_000_000, (sleep % 1_000_000).toInt())
        }
    }

    private companion object {
        const val TAG = "CameraSoak"
    }
}
