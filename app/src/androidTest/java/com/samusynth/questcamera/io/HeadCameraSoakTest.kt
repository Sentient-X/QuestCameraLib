package com.samusynth.questcamera.io

import android.Manifest
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.samusynth.questcamera.core.CameraPermissionManager
import com.samusynth.questcamera.core.CameraSessionManager
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Bench reproduction of the floor's head-camera gaps (pod-fleet recorded-vs-sealed, families A and D):
 * both passthrough cameras record through the same pipeline and arguments as [TwoCameraRecordingTest]
 * (OQC's), in back-to-back takes, for as long as asked. No rig and no wearer.
 *
 * While each take records, a watcher reads each eye's timestamp CSV every 250 ms and logs every gap
 * between selected frames over [gapLogMs] as one `SOAK GAP` line with the sensor time, the wall time,
 * the elapsed-realtime time, and the capture frame numbers either side (how many source frames the
 * camera never delivered). Each take ends with a `SOAK TAKE` line holding the capture report. MP4s
 * are deleted after each take unless it had a gap of at least [keepMs]; CSVs and reports are kept.
 *
 * Arguments (`am instrument -e name value`):
 *   seconds   total run length (default 600)
 *   take_s    length of one take (default 300, the floor's median take)
 *   pause_s   pause between takes, cameras kept open (default 5)
 *   reopen    "1": close and reopen both cameras between takes (the floor reopens per collection)
 *   gap_log_ms  smallest gap logged (default 100)
 *   rig       "1": run [RigLoadMimic] (two wrist cameras and two encoders' load) during each take
 */
@RunWith(AndroidJUnit4::class)
class HeadCameraSoakTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val totalS = args.getString("seconds")?.toLong() ?: 600L
    private val takeS = args.getString("take_s")?.toLong() ?: 300L
    private val pauseS = args.getString("pause_s")?.toLong() ?: 5L
    private val reopen = args.getString("reopen") == "1"
    private val gapLogMs = args.getString("gap_log_ms")?.toLong() ?: 100L
    private val rig = args.getString("rig") == "1"
    private val keepMs = 300L

    private class Eye(val name: String, val id: String, var recorder: VideoRecorderSurfaceProvider,
                      var session: CameraSessionManager)

    @Test
    fun soak() {
        val pkg = context.packageName
        for (permission in listOf(Manifest.permission.CAMERA, "horizonos.permission.HEADSET_CAMERA")) {
            instrumentation.uiAutomation.grantRuntimePermission(pkg, permission)
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, CameraGateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val root = File(context.getExternalFilesDir(null), "camera_soak").apply { mkdirs() }
        val permissions = CameraPermissionManager(activity)
        permissions.requestCameraPermissionIfNeeded()
        val foundBy = System.nanoTime() + 10_000_000_000L
        while ((permissions.getCameraManager() == null || permissions.getRightCameraId().isEmpty())
            && System.nanoTime() < foundBy) Thread.sleep(100)
        val cameraManager = permissions.getCameraManager()
        assertNotNull("no CameraManager", cameraManager)
        cameraManager!!
        val ids = listOf("left" to permissions.getLeftCameraId(), "right" to permissions.getRightCameraId())

        fun open(name: String, id: String, dir: File): Eye {
            val size = cameraManager.getCameraCharacteristics(id)
                .get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)!!
            val recorder = VideoRecorderSurfaceProvider(
                size.width, size.height, 720, 720, File(dir, "${name}_camera.mp4").path,
                File(dir, "${name}_camera_timestamps.csv").path, 30, 4, 1, false, 0, 0,
            )
            val session = CameraSessionManager()
            session.registerSurfaceProvider(recorder)
            session.setCaptureTemplateFromString("VIDEO_SNAPSHOT")
            session.openCamera(activity, cameraManager, id)
            return Eye(name, id, recorder, session)
        }
        fun waitOpen(eyes: List<Eye>) {
            val openBy = System.nanoTime() + 10_000_000_000L
            while (eyes.any { !it.session.isOpen() } && System.nanoTime() < openBy) Thread.sleep(100)
            for (eye in eyes) assertTrue("${eye.name} camera ${eye.id} did not open in 10 s", eye.session.isOpen())
        }
        fun close(eyes: List<Eye>) = eyes.forEach { runCatching { it.session.close() }; runCatching { it.recorder.close() } }

        val endAt = SystemClock.elapsedRealtime() + totalS * 1000
        var take = 0
        var eyes: List<Eye> = emptyList()
        Log.i(TAG, "SOAK START seconds=$totalS take_s=$takeS pause_s=$pauseS reopen=$reopen gap_log_ms=$gapLogMs rig=$rig")
        try {
            while (SystemClock.elapsedRealtime() < endAt) {
                take += 1
                val dir = File(root, "take_%04d".format(take)).apply { mkdirs() }
                if (eyes.isEmpty() || reopen) {
                    close(eyes)
                    eyes = ids.map { (name, id) -> open(name, id, dir) }
                    waitOpen(eyes)
                    Thread.sleep(1_000)
                }
                for (eye in eyes) {
                    eye.recorder.updateOutputFile(File(dir, "${eye.name}_camera.mp4").path,
                        File(dir, "${eye.name}_camera_timestamps.csv").path)
                }
                val startedWall = System.currentTimeMillis()
                Log.i(TAG, "SOAK TAKE START take=$take wall_ms=$startedWall elapsed_ns=${SystemClock.elapsedRealtimeNanos()}")
                val mimic = if (rig) RigLoadMimic(dir).also { it.start() } else null
                for (eye in eyes) eye.recorder.startRecording()
                val watchers = eyes.map { eye -> Watcher(take, eye.name, File(dir, "${eye.name}_camera_timestamps.csv")) }
                val takeEnd = minOf(SystemClock.elapsedRealtime() + takeS * 1000, endAt)
                while (SystemClock.elapsedRealtime() < takeEnd && eyes.all { it.recorder.getCaptureError().isEmpty() }) {
                    Thread.sleep(250)
                    watchers.forEach { it.poll() }
                }
                mimic?.stop()
                for (eye in eyes) eye.recorder.requestStopRecording()
                for (eye in eyes) runCatching { eye.recorder.stopRecording() }
                    .onFailure { Log.e(TAG, "SOAK STOP FAIL take=$take ${eye.name}: $it") }
                watchers.forEach { it.poll() }
                var maxGap = 0L
                for ((eye, w) in eyes.zip(watchers)) {
                    maxGap = maxOf(maxGap, w.maxGapMs)
                    Log.i(TAG, "SOAK TAKE take=$take eye=${eye.name} wall_ms=$startedWall frames=${eye.recorder.getSelectedFrameCount()} " +
                        "gaps=${w.gaps} max_gap_ms=${w.maxGapMs} error=\"${eye.recorder.getCaptureError()}\" report=${eye.recorder.getCaptureReportJson()}")
                }
                if (mimic != null) Log.i(TAG, "SOAK RIG take=$take wrist_frames_in=${mimic.framesIn.get()} wrist_encoded=${mimic.framesEncoded.get()} wrist_late=${mimic.lateFrames.get()} encoder_lines=${mimic.encoderLines.get()}")
                dir.listFiles { f -> f.name.endsWith(".h264") }?.forEach { it.delete() }
                if (maxGap < keepMs) dir.listFiles { f -> f.name.endsWith(".mp4") }?.forEach { it.delete() }
                if (eyes.any { it.recorder.getCaptureError().isNotEmpty() }) {
                    close(eyes); eyes = emptyList()
                }
                if (SystemClock.elapsedRealtime() < endAt) Thread.sleep(pauseS * 1000)
            }
            Log.i(TAG, "SOAK DONE takes=$take")
        } finally {
            close(eyes)
            activity.finish()
        }
    }

    /** Tails one eye's timestamp CSV and logs each gap between consecutive selected frames. */
    private inner class Watcher(val take: Int, val eye: String, val csv: File) {
        private var offset = 0L
        private var partial = ""
        private var lastTs = -1L
        private var lastFrame = -1L
        var gaps = 0
        var maxGapMs = 0L

        fun poll() {
            if (!csv.exists()) return
            val text = csv.inputStream().use { it.skip(offset); it.readBytes() }.toString(Charsets.UTF_8)
            offset += text.toByteArray(Charsets.UTF_8).size
            val lines = (partial + text).split('\n')
            partial = lines.last()
            for (line in lines.dropLast(1)) {
                val cols = line.split(',')
                val ts = cols.getOrNull(1)?.toLongOrNull() ?: continue
                val frame = cols.getOrNull(3)?.toLongOrNull() ?: -1L
                if (lastTs >= 0) {
                    val gapMs = (ts - lastTs) / 1_000_000
                    if (gapMs > maxGapMs) maxGapMs = gapMs
                    if (gapMs >= gapLogMs) {
                        gaps += 1
                        val nowElapsed = SystemClock.elapsedRealtimeNanos()
                        // Sensor time is on the boot clock, so the gap's wall time is now minus how long ago it was.
                        val gapStartWall = System.currentTimeMillis() - (nowElapsed - lastTs) / 1_000_000
                        Log.w(TAG, "SOAK GAP take=$take eye=$eye gap_ms=$gapMs start_sensor_ns=$lastTs end_sensor_ns=$ts " +
                            "start_wall_ms=$gapStartWall frame_before=$lastFrame frame_after=$frame " +
                            "source_frames_missing=${if (lastFrame >= 0 && frame >= 0) frame - lastFrame - 1 else -1}")
                    }
                }
                lastTs = ts
                lastFrame = frame
            }
        }
    }

    private companion object {
        const val TAG = "CameraSoak"
    }
}
