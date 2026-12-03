package com.example.procam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * ProCam: rear lenses, 60 fps where supported, fully manual (no auto exposure / focus / white balance).
 * Every control, the lens and the zoom can be changed live, including while recording.
 */
class MainActivity : Activity() {

    private class Cand(
        val openId: String,            // camera id that is opened
        val physicalId: String?,       // physical lens inside a logical camera (null = open directly)
        val chars: CameraCharacteristics,
        val openChars: CameraCharacteristics,
        val equiv: Float,              // 35 mm equivalent focal length
        val modes: List<Mode>
    ) { var label = "" }

    private data class Mode(val size: Size, val fps: Int) {
        override fun toString() = "${size.width}x${size.height} (${min(size.width, size.height)}p) ${fps}fps"
    }

    companion object {
        private const val MIN_SIDE = 240        // lowest resolution offered
        // kept in the companion so they survive screen rotation
        var isoF = 0.25f
        var shutF = 0.55f
        var focusF = 0f
        var wbF = 0.43f
        var zoomF = 0f
        var torch = false
        var camIndex = -1
        var modeKey = ""
    }

    // ---- camera objects
    private lateinit var manager: CameraManager
    private var cands = listOf<Cand>()
    private val cur: Cand get() = cands[camIndex]
    private var camera: CameraDevice? = null
    private var opening = false
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var recorder: MediaRecorder? = null
    private var previewSurface: Surface? = null
    private var currentFile: File? = null
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler

    // ---- UI
    private lateinit var texture: TextureView
    private lateinit var recBtn: Button
    private lateinit var resSpinner: Spinner
    private lateinit var isoLabel: TextView
    private lateinit var shutLabel: TextView
    private lateinit var focusLabel: TextView
    private lateinit var wbLabel: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var zoomBar: SeekBar
    private var lensButtons = listOf<Button>()

    private var mode: Mode? = null
    private var recording = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun modeKeyOf(m: Mode) = "${m.size.width}x${m.size.height}@${m.fps}"
    private fun frameNs() = 1_000_000_000L / (mode?.fps ?: 60)

    // =====================================================================================
    // Lifecycle
    // =====================================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        manager = getSystemService(CAMERA_SERVICE) as CameraManager
        buildCandidates()
        if (cands.isEmpty()) { toast("No usable rear camera found"); finish(); return }
        if (camIndex !in cands.indices) {
            camIndex = cands.indices.minByOrNull { Math.abs(cands[it].equiv - 26f) } ?: 0
        }
        mode = pickMode(cur)
        mode?.let { modeKey = modeKeyOf(it) }
        buildUi()
        refreshLabels()
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) reconnect()
        else toast("Camera permission is required")
    }

    override fun onResume() {
        super.onResume()
        if (cands.isEmpty()) return
        thread = HandlerThread("cam").also { it.start() }
        handler = Handler(thread.looper)
        if (texture.isAvailable) reconnect()
    }

    override fun onPause() {
        if (cands.isNotEmpty()) {
            if (recording) stopRecording(restart = false)
            teardown(keepRecorder = false)
            camera?.close(); camera = null
            opening = false
            thread.quitSafely()
        }
        super.onPause()
    }

    // =====================================================================================
    // Finding every rear lens (including physical lenses hidden inside a logical camera)
    // =====================================================================================
    private fun modesFor(c: CameraCharacteristics): List<Mode> {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val out = mutableListOf<Mode>()
        for (s in map.getOutputSizes(MediaRecorder::class.java).orEmpty()) {
            if (min(s.width, s.height) < MIN_SIDE) continue
            val d = map.getOutputMinFrameDuration(MediaRecorder::class.java, s)
            val fps = if (d <= 16_700_000L) 60 else if (d <= 33_400_000L) 30 else continue
            out += Mode(s, fps)
        }
        return out.sortedWith(compareByDescending<Mode> { it.fps }.thenByDescending { it.size.width.toLong() * it.size.height })
    }

    private fun equivFocal(c: CameraCharacteristics): Float {
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 26f
        val sz = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 26f
        return f * 43.27f / hypot(sz.width, sz.height)
    }

    private fun buildCandidates() {
        val back = manager.cameraIdList.filter {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        val raw = mutableListOf<Cand>()
        for (id in back) {
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
            if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue
            val phys = c.physicalCameraIds
            var added = 0
            for (p in phys) {
                if (p in back) continue                 // will be listed on its own
                val pc = try { manager.getCameraCharacteristics(p) } catch (e: Exception) { null } ?: continue
                val m = modesFor(pc)
                if (m.isNotEmpty()) { raw += Cand(id, p, pc, c, equivFocal(pc), m); added++ }
            }
            if (added == 0 && phys.none { it in back }) {
                val m = modesFor(c)
                if (m.isNotEmpty()) raw += Cand(id, null, c, c, equivFocal(c), m)
            }
        }
        val sorted = raw.sortedBy { it.equiv }
        val mainEq = sorted.minByOrNull { Math.abs(it.equiv - 26f) }?.equiv ?: 26f
        sorted.forEach {
            val x = it.equiv / mainEq
            val name = if (it.equiv < 20f) "UW" else if (x >= 1.8f) "TELE" else "WIDE"
            it.label = "$name\n${"%.1f".format(x).removeSuffix(".0")}x"
        }
        cands = sorted
    }

    private fun pickMode(c: Cand): Mode? =
        c.modes.firstOrNull { modeKeyOf(it) == modeKey }
            ?: c.modes.firstOrNull { it.size.width == 1920 && it.size.height == 1080 && it.fps == 60 }
            ?: c.modes.firstOrNull()

    // =====================================================================================
    // Opening the camera / creating the session
    // =====================================================================================
    /** Makes sure the right camera is open, then builds the session. */
    private fun reconnect() {
        if (cands.isEmpty() || !texture.isAvailable) return
        val want = cur.openId
        val open = camera
        if (open != null && open.id != want) { open.close(); camera = null }
        if (camera != null) { createSession(); return }
        if (opening) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        opening = true
        try {
            manager.openCamera(want, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) { opening = false; camera = c; createSession() }
                override fun onDisconnected(c: CameraDevice) { opening = false; c.close(); camera = null }
                override fun onError(c: CameraDevice, e: Int) { opening = false; c.close(); camera = null; toast("Camera error $e") }
            }, handler)
        } catch (e: Exception) { opening = false; toast("Cannot open camera: ${e.message}") }
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()

    private fun prepareRecorder(m: Mode) {
        val s = m.size
        val file = File(cacheDir, "rec_${System.nanoTime()}.mp4")
        currentFile = file
        val hasAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val r = newRecorder()
        if (hasAudio) r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(file.absolutePath)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setVideoSize(s.width, s.height)
        r.setVideoFrameRate(m.fps)
        r.setVideoEncodingBitRate((s.width.toLong() * s.height * m.fps * 0.15).toLong()
            .coerceIn(4_000_000L, 100_000_000L).toInt())
        if (hasAudio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
        }
        val sensor = cur.chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        @Suppress("DEPRECATION")
        val rot = windowManager.defaultDisplay.rotation
        val deg = when (rot) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
        r.setOrientationHint((sensor - deg + 360) % 360)
        r.prepare()
        recorder = r
    }

    private fun createSession() {
        val cam = camera ?: return
        val m = mode ?: return
        if (!texture.isAvailable) return
        if (recorder == null) {
            if (recording) return
            try { prepareRecorder(m) } catch (e: Exception) { toast("Recorder setup failed: ${e.message}"); return }
        }
        val st = texture.surfaceTexture!!
        st.setDefaultBufferSize(m.size.width, m.size.height)
        configureTransform(m.size)
        val prev = Surface(st)
        previewSurface = prev
        val rec = recorder!!.surface
        val o1 = OutputConfiguration(prev)
        val o2 = OutputConfiguration(rec)
        cur.physicalId?.let { o1.setPhysicalCameraId(it); o2.setPhysicalCameraId(it) }
        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, listOf(o1, o2),
            Executor { handler.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) {
                    session = sess
                    builder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(prev); addTarget(rec)
                    }
                    applyRequest()
                }
                override fun onConfigureFailed(sess: CameraCaptureSession) { toast("This lens/resolution combination failed") }
            })
        try { cam.createCaptureSession(cfg) } catch (e: Exception) { toast("Session error: ${e.message}") }
    }

    private fun teardown(keepRecorder: Boolean) {
        try { session?.close() } catch (_: Exception) {}
        session = null
        builder = null
        previewSurface?.release(); previewSurface = null
        if (!keepRecorder) {
            try { recorder?.release() } catch (_: Exception) {}
            recorder = null
            if (!recording) { currentFile?.delete(); currentFile = null }
        }
    }

    // =====================================================================================
    // Manual controls -> capture request (nothing automatic: 3A is fully off)
    // =====================================================================================
    private fun isoRange(): Range<Int> =
        cur.chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: cur.openChars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)

    private fun expRange(): Range<Long> =
        cur.chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: cur.openChars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 33_000_000L)

    private fun iso(): Int {
        val r = isoRange()
        return (r.lower * (r.upper.toDouble() / r.lower).pow(isoF.toDouble())).roundToInt().coerceIn(r.lower, r.upper)
    }

    /** Shutter is capped at one frame time (1/60 s or 1/30 s) so the frame rate holds. */
    private fun exposureNs(): Long {
        val r = expRange()
        val hi = min(r.upper, frameNs())
        val lo = min(r.lower, hi)
        return (lo * (hi.toDouble() / lo).pow(shutF.toDouble())).toLong().coerceIn(lo, hi)
    }

    private fun reportedMinFocus(): Float =
        cur.chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
            ?: cur.openChars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

    /** If the phone claims a fixed lens (0), still allow 0..10 diopters (infinity..10 cm) and let the lens try. */
    private fun focusDiopters(): Float {
        val rep = reportedMinFocus()
        return focusF * (if (rep > 0f) rep else 10f)
    }

    private fun kelvin(): Int = (2000 + wbF * 9000).roundToInt()

    private fun maxZoom(): Float =
        min(cur.openChars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f, 10f)

    private fun zoomRatio(): Float = maxZoom().pow(zoomF)

    private fun applyRequest() {
        val b = builder ?: return
        val sess = session ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso())
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs())
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs())
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters())
        b.set(CaptureRequest.FLASH_MODE,
            if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        val a = cur.openChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (a != null) {
            val z = zoomRatio()
            val w = (a.width() / z).toInt(); val h = (a.height() / z).toInt()
            val l = a.left + (a.width() - w) / 2; val t = a.top + (a.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
        }
        val caps = cur.openChars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)) {
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToGains(kelvin()))
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, ColorSpaceTransform(
                intArrayOf(1, 1, 0, 1, 0, 1,  0, 1, 1, 1, 0, 1,  0, 1, 0, 1, 1, 1)))
        }
        try { sess.setRepeatingRequest(b.build(), null, handler) } catch (_: Exception) {}
    }

    /** Neutralises a light source of the given colour temperature (Tanner Helland approximation). */
    private fun kelvinToGains(k: Int): RggbChannelVector {
        val t = k / 100.0
        val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
        val g = if (t <= 66) 99.4708025861 * ln(t) - 161.1195681661 else 288.1221695283 * (t - 60).pow(-0.0755148492)
        val bl = if (t >= 66) 255.0 else if (t <= 19) 0.0 else 138.5177312231 * ln(t - 10) - 305.0447927307
        val rr = r.coerceIn(1.0, 255.0); val gg = g.coerceIn(1.0, 255.0); val bb = bl.coerceIn(1.0, 255.0)
        var gr = gg / rr; var gb = gg / bb
        val lowest = min(1.0, min(gr, gb))
        gr /= lowest; gb /= lowest
        return RggbChannelVector(gr.toFloat(), 1f / lowest.toFloat(), 1f / lowest.toFloat(), gb.toFloat())
    }

    // =====================================================================================
    // Switching lens (works while recording if the new lens supports the current resolution)
    // =====================================================================================
    private fun selectCamera(i: Int) {
        if (i == camIndex || i !in cands.indices) return
        val n = cands[i]
        if (recording) {
            val m = mode ?: return
            if (n.modes.none { it == m }) {
                toast("That lens can't record $m. Stop recording to switch.")
                return
            }
            camIndex = i
            teardown(keepRecorder = true)       // recorder keeps running, only the camera side changes
        } else {
            camIndex = i
            mode = pickMode(n)
            mode?.let { modeKey = modeKeyOf(it) }
            teardown(keepRecorder = false)
            fillSpinner()
        }
        zoomF = 0f
        zoomBar.progress = 0
        highlightLenses()
        refreshLabels()
        reconnect()
    }

    private fun highlightLenses() {
        lensButtons.forEachIndexed { i, b ->
            b.setBackgroundColor(Color.parseColor(if (i == camIndex) "#2E7D32" else "#333333"))
        }
    }

    // =====================================================================================
    // Recording
    // =====================================================================================
    private fun toggleRecording() { if (recording) stopRecording(restart = true) else startRecording() }

    private fun startRecording() {
        val r = recorder ?: return
        try { r.start() } catch (e: Exception) { toast("Start failed: ${e.message}"); return }
        recording = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED   // no rotation mid-recording
        recBtn.text = "■  STOP"
        recBtn.setBackgroundColor(Color.parseColor("#CC3333"))
        resSpinner.isEnabled = false
    }

    private fun stopRecording(restart: Boolean) {
        val file = currentFile
        var ok = true
        try { recorder?.stop() } catch (_: RuntimeException) { ok = false }
        recording = false
        currentFile = null
        teardown(keepRecorder = false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        recBtn.text = "●  REC"
        recBtn.setBackgroundColor(Color.parseColor("#333333"))
        resSpinner.isEnabled = true
        if (file != null) {
            if (ok) saveToGallery(file) else { file.delete(); toast("Recording too short to save") }
        }
        if (restart) createSession()
    }

    private fun saveToGallery(src: File) {
        Thread {
            try {
                val v = android.content.ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "PROCAM_${System.currentTimeMillis()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ProCam")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)!!
                contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
                v.clear(); v.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, v, null, null)
                toast("Saved to Movies/ProCam")
            } catch (e: Exception) { toast("Save failed: ${e.message}") }
            finally { src.delete() }
        }.start()
    }

    // =====================================================================================
    // Preview transform (portrait + both landscapes)
    // =====================================================================================
    private fun configureTransform(s: Size) {
        val vw = texture.width.toFloat(); val vh = texture.height.toFloat()
        if (vw == 0f || vh == 0f) return
        @Suppress("DEPRECATION")
        val rot = windowManager.defaultDisplay.rotation
        val m = Matrix()
        val cx = vw / 2f; val cy = vh / 2f
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            val view = RectF(0f, 0f, vw, vh)
            val buf = RectF(0f, 0f, s.height.toFloat(), s.width.toFloat())
            buf.offset(cx - buf.centerX(), cy - buf.centerY())
            m.setRectToRect(view, buf, Matrix.ScaleToFit.FILL)
            val scale = max(vh / s.height, vw / s.width)
            m.postScale(scale, scale, cx, cy)
            m.postRotate(90f * (rot - 2), cx, cy)
        } else {
            // portrait: fit the whole frame without stretching
            val aspect = s.height.toFloat() / s.width.toFloat()    // displayed width / height
            var sx = 1f; var sy = 1f
            if (vw / vh > aspect) sx = (vh * aspect) / vw else sy = (vw / aspect) / vh
            m.setScale(sx, sy, cx, cy)
            if (rot == Surface.ROTATION_180) m.postRotate(180f, cx, cy)
        }
        runOnUiThread { texture.setTransform(m) }
    }

    // =====================================================================================
    // UI (built in code, no XML) - side panel in landscape, bottom panel in portrait
    // =====================================================================================
    private fun fillSpinner() {
        resSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            cur.modes.map { it.toString() })
        resSpinner.setSelection(cur.modes.indexOf(mode).coerceAtLeast(0))
    }

    private fun buildUi() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

        texture = TextureView(this)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { reconnect() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { mode?.let { configureTransform(it.size) } }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        // pinch to zoom
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val mz = maxZoom()
                if (mz <= 1.01f) return true
                val ratio = (zoomRatio() * d.scaleFactor).coerceIn(1f, mz)
                zoomF = (ln(ratio) / ln(mz)).coerceIn(0f, 1f)
                zoomBar.progress = (zoomF * 1000).roundToInt()
                refreshLabels(); applyRequest()
                return true
            }
        })
        texture.setOnTouchListener { _, e -> pinch.onTouchEvent(e); true }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(24))
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#B3000000")); addView(col) }

        val root: ViewGroup
        if (portrait) {
            root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
            root.addView(texture, LinearLayout.LayoutParams(-1, 0, 1f))
            root.addView(scroll, LinearLayout.LayoutParams(-1, dp(300)))
        } else {
            root = FrameLayout(this)
            root.addView(texture, FrameLayout.LayoutParams(-1, -1))
            root.addView(scroll, FrameLayout.LayoutParams(dp(300), -1, Gravity.END))
        }

        recBtn = Button(this).apply {
            text = "●  REC"; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#333333"))
            setOnClickListener { toggleRecording() }
        }
        col.addView(recBtn, LinearLayout.LayoutParams(-1, dp(52)))

        // lens buttons
        col.addView(label("Lens (switch any time)"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lensButtons = cands.mapIndexed { i, c ->
            Button(this).apply {
                text = c.label; textSize = 12f; setTextColor(Color.WHITE)
                setOnClickListener { selectCamera(i) }
            }
        }
        lensButtons.forEach { row.addView(it, LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(2), 0, dp(2), 0) }) }
        col.addView(row)
        highlightLenses()

        zoomLabel = label(""); col.addView(zoomLabel)
        zoomBar = bar(zoomF) { zoomF = it }; col.addView(zoomBar)

        col.addView(label("Resolution (locked while recording)"))
        resSpinner = Spinner(this)
        fillSpinner()
        resSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val m = cur.modes.getOrNull(pos) ?: return
                if (recording || m == mode) return
                mode = m; modeKey = modeKeyOf(m)
                teardown(keepRecorder = false)
                refreshLabels()
                createSession()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        col.addView(resSpinner)

        isoLabel = label(""); col.addView(isoLabel)
        col.addView(bar(isoF) { isoF = it })
        shutLabel = label(""); col.addView(shutLabel)
        col.addView(bar(shutF) { shutF = it })
        focusLabel = label(""); col.addView(focusLabel)
        col.addView(bar(focusF) { focusF = it })
        wbLabel = label(""); col.addView(wbLabel)
        col.addView(bar(wbF) { wbF = it })

        col.addView(Switch(this).apply {
            text = "Light (torch)"; setTextColor(Color.WHITE); isChecked = torch
            setOnCheckedChangeListener { _, on -> torch = on; applyRequest() }
        })
        setContentView(root)
    }

    private fun label(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 13f; setPadding(0, dp(10), 0, 0)
    }

    private fun bar(initial: Float, onChange: (Float) -> Unit) = SeekBar(this).apply {
        max = 1000; progress = (initial * 1000).roundToInt()
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                onChange(p / 1000f); refreshLabels(); applyRequest()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    private fun refreshLabels() {
        isoLabel.text = "ISO  ${iso()}"
        shutLabel.text = "Shutter  1/${(1_000_000_000.0 / exposureNs()).roundToInt()} s"
        val d = focusDiopters()
        val est = if (reportedMinFocus() <= 0f) "  (phone reports fixed focus, trying anyway)" else ""
        focusLabel.text = (if (d < 0.01f) "Focus  ∞" else "Focus  ${"%.2f".format(1f / d)} m") + est
        wbLabel.text = "White balance  ${kelvin()} K"
        zoomLabel.text = "Zoom  ${"%.1f".format(zoomRatio())}x  (pinch the preview too)"
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
}
