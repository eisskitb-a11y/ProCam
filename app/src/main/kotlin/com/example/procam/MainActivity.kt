package com.example.procam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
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
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * ProCam: rear camera, 60 fps, fully manual (no auto exposure / focus / white balance).
 * Every control can be changed live, including while recording.
 */
class MainActivity : Activity() {

    companion object {
        private const val FPS = 60
        private const val FRAME_NS = 1_000_000_000L / FPS   // 16.67 ms
        private const val MIN_SIDE = 240                    // lowest resolution offered
    }

    // ---- camera objects
    private lateinit var manager: CameraManager
    private lateinit var chars: CameraCharacteristics
    private var camId = ""
    private var camera: CameraDevice? = null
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
    private lateinit var focusBar: SeekBar

    // ---- state (all manual)
    private var sizes = listOf<Size>()
    private var size: Size? = null
    private var recording = false
    private var isoF = 0.25f
    private var shutF = 0.55f
    private var focusF = 0f
    private var wbF = 0.43f
    private var torch = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // =====================================================================================
    // Lifecycle
    // =====================================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        manager = getSystemService(CAMERA_SERVICE) as CameraManager
        pickBackCamera()
        buildUi()
        refreshLabels()
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera()
        else toast("Camera permission is required")
    }

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("cam").also { it.start() }
        handler = Handler(thread.looper)
        if (texture.isAvailable) openCamera()
    }

    override fun onPause() {
        if (recording) stopRecording(restart = false)
        closeSession()
        camera?.close(); camera = null
        thread.quitSafely()
        super.onPause()
    }

    // =====================================================================================
    // Camera selection and capability filtering
    // =====================================================================================
    private fun pickBackCamera() {
        camId = manager.cameraIdList.first {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        chars = manager.getCameraCharacteristics(camId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // only sizes that can really do 60 fps and are >= 280 on the short side
        sizes = map.getOutputSizes(MediaRecorder::class.java).orEmpty()
            .filter { min(it.width, it.height) >= MIN_SIDE }
            .filter { map.getOutputMinFrameDuration(MediaRecorder::class.java, it) <= 16_700_000L }
            .sortedByDescending { it.width.toLong() * it.height }
        size = sizes.firstOrNull { it.width == 1920 && it.height == 1080 } ?: sizes.firstOrNull()
        if (size == null) toast("No 60 fps recording size found on this camera")
    }

    private fun openCamera() {
        if (camera != null || !texture.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) { camera = c; startSession() }
                override fun onDisconnected(c: CameraDevice) { c.close(); camera = null }
                override fun onError(c: CameraDevice, e: Int) { c.close(); camera = null; toast("Camera error $e") }
            }, handler)
        } catch (e: Exception) { toast("Cannot open camera: ${e.message}") }
    }

    // =====================================================================================
    // Recorder + session
    // =====================================================================================
    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()

    private fun prepareRecorder(s: Size) {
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
        r.setVideoFrameRate(FPS)
        r.setVideoEncodingBitRate((s.width.toLong() * s.height * FPS * 0.15).toLong()
            .coerceIn(4_000_000L, 100_000_000L).toInt())
        if (hasAudio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
        }
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)!!
        @Suppress("DEPRECATION")
        val rot = windowManager.defaultDisplay.rotation
        val deg = when (rot) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
        r.setOrientationHint((sensor - deg + 360) % 360)
        r.prepare()
        recorder = r
    }

    private fun startSession() {
        val cam = camera ?: return
        val s = size ?: return
        if (!texture.isAvailable) return
        closeSession()
        try {
            prepareRecorder(s)
        } catch (e: Exception) { toast("Recorder setup failed: ${e.message}"); return }
        val st = texture.surfaceTexture!!
        st.setDefaultBufferSize(s.width, s.height)
        configureTransform(s)
        val prev = Surface(st)
        previewSurface = prev
        val rec = recorder!!.surface
        @Suppress("DEPRECATION")
        cam.createCaptureSession(listOf(prev, rec), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(sess: CameraCaptureSession) {
                session = sess
                builder = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(prev); addTarget(rec)
                }
                applyRequest()
            }
            override fun onConfigureFailed(sess: CameraCaptureSession) { toast("Session configuration failed") }
        }, handler)
    }

    private fun closeSession() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        builder = null
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        previewSurface?.release(); previewSurface = null
        if (!recording) { currentFile?.delete(); currentFile = null }
    }

    // =====================================================================================
    // Manual controls -> capture request (nothing automatic: 3A is fully off)
    // =====================================================================================
    private fun iso(): Int {
        val r = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        return (r.lower * (r.upper.toDouble() / r.lower).pow(isoF.toDouble())).roundToInt()
            .coerceIn(r.lower, r.upper)
    }

    /** Shutter is capped at 1/60 s because 60 fps needs a 16.67 ms frame. */
    private fun exposureNs(): Long {
        val r = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        val hi = min(r.upper, FRAME_NS)
        val lo = min(r.lower, hi)
        return (lo * (hi.toDouble() / lo).pow(shutF.toDouble())).toLong().coerceIn(lo, hi)
    }

    private fun focusDiopters(): Float =
        focusF * (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f)

    private fun kelvin(): Int = (2000 + wbF * 9000).roundToInt()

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
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, FRAME_NS)          // locks 60 fps
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters())
        b.set(CaptureRequest.FLASH_MODE,
            if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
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
        val rr = (r.coerceIn(1.0, 255.0)); val gg = g.coerceIn(1.0, 255.0); val bb = bl.coerceIn(1.0, 255.0)
        var gr = gg / rr; var gb = gg / bb
        val lowest = min(1.0, min(gr, gb))
        gr /= lowest; gb /= lowest
        return RggbChannelVector(gr.toFloat(), 1f / lowest.toFloat(), 1f / lowest.toFloat(), gb.toFloat())
    }

    // =====================================================================================
    // Recording
    // =====================================================================================
    private fun toggleRecording() { if (recording) stopRecording(restart = true) else startRecording() }

    private fun startRecording() {
        val r = recorder ?: return
        try { r.start() } catch (e: Exception) { toast("Start failed: ${e.message}"); return }
        recording = true
        recBtn.text = "■  STOP"
        recBtn.setBackgroundColor(Color.parseColor("#CC3333"))
        resSpinner.isEnabled = false            // resolution is locked while recording
    }

    private fun stopRecording(restart: Boolean) {
        val file = currentFile
        val r = recorder
        var ok = true
        try { r?.stop() } catch (_: RuntimeException) { ok = false }
        recording = false
        currentFile = null                       // keep the finished file alive through closeSession
        closeSession()
        recBtn.text = "●  REC"
        recBtn.setBackgroundColor(Color.parseColor("#333333"))
        resSpinner.isEnabled = true
        if (file != null) {
            if (ok) saveToGallery(file) else { file.delete(); toast("Recording too short to save") }
        }
        if (restart) startSession()
    }

    private fun saveToGallery(src: File) {
        Thread {
            try {
                val v = ContentValues().apply {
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
    // Preview transform
    // =====================================================================================
    private fun configureTransform(s: Size) {
        val vw = texture.width.toFloat(); val vh = texture.height.toFloat()
        if (vw == 0f || vh == 0f) return
        @Suppress("DEPRECATION")
        val rot = windowManager.defaultDisplay.rotation
        val m = Matrix()
        val view = RectF(0f, 0f, vw, vh)
        val buf = RectF(0f, 0f, s.height.toFloat(), s.width.toFloat())
        val cx = view.centerX(); val cy = view.centerY()
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            buf.offset(cx - buf.centerX(), cy - buf.centerY())
            m.setRectToRect(view, buf, Matrix.ScaleToFit.FILL)
            val scale = max(vh / s.height, vw / s.width)
            m.postScale(scale, scale, cx, cy)
            m.postRotate(90f * (rot - 2), cx, cy)
        }
        runOnUiThread { texture.setTransform(m) }
    }

    // =====================================================================================
    // UI (built in code, no XML)
    // =====================================================================================
    private fun buildUi() {
        val root = FrameLayout(this)
        texture = TextureView(this)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openCamera() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { size?.let { configureTransform(it) } }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        root.addView(texture, FrameLayout.LayoutParams(-1, -1))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#B3000000")); addView(col) }
        root.addView(scroll, FrameLayout.LayoutParams(dp(300), -1, Gravity.END))

        recBtn = Button(this).apply {
            text = "●  REC"; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#333333"))
            setOnClickListener { toggleRecording() }
        }
        col.addView(recBtn, LinearLayout.LayoutParams(-1, dp(52)))

        col.addView(label("Resolution (60 fps, locked while recording)"))
        resSpinner = Spinner(this)
        resSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            sizes.map { "${it.width}x${it.height}  (${min(it.width, it.height)}p)" })
        resSpinner.setSelection(sizes.indexOf(size).coerceAtLeast(0))
        resSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (recording || sizes.isEmpty() || sizes[pos] == size) return
                size = sizes[pos]; startSession()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        col.addView(resSpinner)

        isoLabel = label(""); col.addView(isoLabel)
        col.addView(bar(isoF) { isoF = it })
        shutLabel = label(""); col.addView(shutLabel)
        col.addView(bar(shutF) { shutF = it })
        focusLabel = label(""); col.addView(focusLabel)
        focusBar = bar(focusF) { focusF = it }; col.addView(focusBar)
        if ((chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) <= 0f) focusBar.isEnabled = false
        wbLabel = label(""); col.addView(wbLabel)
        col.addView(bar(wbF) { wbF = it })

        col.addView(Switch(this).apply {
            text = "Light (torch)"; setTextColor(Color.WHITE)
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
        val ns = exposureNs()
        shutLabel.text = "Shutter  1/${(1_000_000_000.0 / ns).roundToInt()} s"
        val d = focusDiopters()
        focusLabel.text = if (!focusBar.isEnabled) "Focus  fixed lens"
        else if (d < 0.01f) "Focus  ∞" else "Focus  ${"%.2f".format(1f / d)} m"
        wbLabel.text = "White balance  ${kelvin()} K"
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
}
