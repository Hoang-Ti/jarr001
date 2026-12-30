package vn.jarvis

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import org.json.*
import java.io.ByteArrayOutputStream
import java.net.*
import java.util.*
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private lateinit var log: TextView
    private lateinit var input: EditText
    private lateinit var reactorContainer: FrameLayout
    private lateinit var imgReactorRing: ImageView
    private lateinit var imgReactorCore: ImageView
    private var v1RingBmp: Bitmap? = null
    private var v1CoreBmp: Bitmap? = null
    private var v2RingBmp: Bitmap? = null
    private var v2CoreBmp: Bitmap? = null

    // Tỷ lệ cắt cho bg_reactor.png (v1) - tính theo cạnh ngắn của ảnh
    private val V1_CX = 0.496f
    private val V1_CY = 0.46f
    private val V1_CORE_R = 0.301f
    private val V1_RING_OUTER_R = 0.458f
    // Tỷ lệ cắt cho v2.jpg (tính theo cạnh ngắn của ảnh)
    private val V2_CX = 0.492f
    private val V2_CY = 0.494f
    private val V2_CORE_R = 0.3f
    private val V2_RING_OUTER_R = 0.382f
    private lateinit var powerBox: LinearLayout
    private lateinit var tvPowerTitle: TextView
    private lateinit var tvPowerPct: TextView
    private lateinit var tvPowerState: TextView
    private lateinit var btnSend: TextView
    private lateinit var btnCam: TextView
    private var spinAnim: ObjectAnimator? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speaking = false
    private var speech: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val history = mutableListOf<JSONObject>()
    private var busy = false
    private var listening = false
    private var autoChat = true
    private var isActive = true
    private var bgWakeEnabled = true

    // Quản lý CameraX theo yêu cầu (on-demand)
    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null
    private var cameraEnabled = true
    private var cameraLens = CameraSelector.LENS_FACING_BACK
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val captureLock = Any()
    private var pendingCapture: ((String?) -> Unit)? = null
    private val captureTimeoutRunnable = Runnable { finishCapture(null) }

    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    private val defaultMemory = """
        Tên người dùng là Hoàng (Nguyễn Bá Hoàng).
        Xưng hô với người dùng là "Ngài" , tự xưng là "tôi" hoặc "JARVIS".Tôi sống ở Thái Nguyên-Việt Nam.
       Bạn là Jarvis, trợ lý AI có giọng nói trầm ấm, điềm tĩnh, chuẩn quý tộc Anh của Paul Bettany trong Iron Man, thân thiện, thông minh.
       Nếu câu hỏi thiếu dữ kiện, hỏi lại ngắn gọn. Không bịa việc đã thực hiện.
    """.trimIndent()

    private val themeColors = listOf(
        "Đỏ" to "#FF3B30",
        "Cam" to "#FF9500",
        "Vàng" to "#FFCC00",
        "Lục" to "#34C759",
        "Lam (Mặc định)" to "#00E5FF",
        "Chàm" to "#5856D6",
        "Tím" to "#AF52DE"
    )

    private val apiFields = listOf(
        Triple("groq", "Khóa API Groq", ""),
        Triple("model", "Mô hình Groq (văn bản)", "openai/gpt-oss-120b"),
        Triple("vision_model", "Mô hình Groq (camera/ảnh)", "qwen/qwen3.8-27b")
    )

    private fun cfg(k: String) = prefs.getString(k, null)?.takeIf { it.isNotBlank() }
        ?: apiFields.firstOrNull { it.first == k }?.third ?: ""

    private fun getAccentColor(): Int {
        val hex = prefs.getString("theme_color", "#00E5FF") ?: "#00E5FF"
        return try { Color.parseColor(hex) } catch (_: Exception) { Color.parseColor("#00E5FF") }
    }
    private fun getUiVersion(): String = prefs.getString("ui_version", "v1") ?: "v1"
    private fun getMemoryText(): String {
        val saved = prefs.getString("permanent_memory", null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else defaultMemory
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else 0
            tvPowerPct.text = "$pct%"
            tvPowerState.text = if (isCharging) "CHARGING" else "ONLINE"
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
     if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
         setShowWhenLocked(true)
         setTurnScreenOn(true)
     }
        val d = resources.displayMetrics.density
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

       // 1. LOGO ARC REACTOR (v1 xoay nguyên khối / v2 viền xoay, tam giác đứng yên)
        reactorContainer = FrameLayout(this).apply {
            setOnClickListener {
                if (speaking) {
                    stopVoice()
                    if (autoChat) scheduleListen(400)
                } else if (listening) {
                    autoChat = false
                    stopListening()
                    say("Đã tạm dừng nghe. Chạm vào lõi để tiếp tục.")
                } else {
                    autoChat = true
                    startSilentListening()
                }
            }
        }
        imgReactorRing = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        imgReactorCore = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        reactorContainer.addView(imgReactorRing, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        reactorContainer.addView(imgReactorCore, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        val reactorSize = (260 * d).toInt()
        root.addView(reactorContainer, FrameLayout.LayoutParams(reactorSize, reactorSize, Gravity.CENTER))
        startSpinning()
        // 2. Ô VUÔNG POWER HIỂN THỊ PIN
        powerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
        }
        tvPowerTitle = TextView(this).apply {
            text = "POWER"
            textSize = 9f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        tvPowerPct = TextView(this).apply {
            text = "--%"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, (2 * d).toInt(), 0, (2 * d).toInt())
        }
        tvPowerState = TextView(this).apply {
            text = "ONLINE"
            textSize = 8f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        powerBox.addView(tvPowerTitle)
        powerBox.addView(tvPowerPct)
        powerBox.addView(tvPowerState)
        root.addView(powerBox, FrameLayout.LayoutParams((74 * d).toInt(), -2, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = (14 * d).toInt()
        })

        // 3. THANH TRÊN: ✕ THOÁT | CAM: SAU/TRƯỚC/TẮT | ⚙ CÀI ĐẶT
        val topBar = RelativeLayout(this).apply {
            setPadding((16 * d).toInt(), (20 * d).toInt(), (16 * d).toInt(), 0)
        }
        fun circleBtn(symbol: String, onClick: () -> Unit) = TextView(this).apply {
            text = symbol
            textSize = 18f
            setTextColor(Color.parseColor("#B0FFFFFF"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#26FFFFFF"))
                setStroke(2, Color.parseColor("#40FFFFFF"))
            }
            val size = (40 * d).toInt()
            layoutParams = RelativeLayout.LayoutParams(size, size)
            setOnClickListener { onClick() }
        }
        val btnClose = circleBtn("✕") { finish() }.apply {
            (layoutParams as RelativeLayout.LayoutParams).addRule(RelativeLayout.ALIGN_PARENT_START)
        }
        btnCam = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding((14 * d).toInt(), (6 * d).toInt(), (14 * d).toInt(), (6 * d).toInt())
            layoutParams = RelativeLayout.LayoutParams(-2, (36 * d).toInt()).apply {
                addRule(RelativeLayout.CENTER_IN_PARENT)
            }
            setOnClickListener { cycleCameraMode() }
        }
        val btnSettings = circleBtn("⚙") { settings() }.apply {
            (layoutParams as RelativeLayout.LayoutParams).addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        topBar.addView(btnClose)
        topBar.addView(btnCam)
        topBar.addView(btnSettings)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // 4. KHUNG CHỮ & Ô NHẬP
        val bottomBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * d).toInt(), (8 * d).toInt(), (18 * d).toInt(), (20 * d).toInt())
        }
        log = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            text = "Đang khởi động chế độ đối thoại 1-1..."
        }
        val scroll = ScrollView(this).apply {
            addView(log)
            isVerticalScrollBarEnabled = false
        }
        bottomBox.addView(scroll, LinearLayout.LayoutParams(-1, (80 * d).toInt()))

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * d).toInt(), 0, 0)
        }
        input = EditText(this).apply {
            hint = "Nhập câu hỏi..."
            setHintTextColor(Color.parseColor("#55FFFFFF"))
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine()
            background = GradientDrawable().apply {
                cornerRadius = 40f
                setColor(Color.parseColor("#1AFFFFFF"))
                setStroke(1, Color.parseColor("#33FFFFFF"))
            }
            setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
        }
        btnSend = TextView(this).apply {
            text = "Gửi"
            textSize = 14f
            setPadding((14 * d).toInt(), (10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt())
            setOnClickListener {
                val q = input.text.toString().trim()
                if (q.isNotEmpty() && !busy) {
                    input.setText("")
                    stopListening()
                    ask(q)
                }
            }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        inputRow.addView(btnSend)
        bottomBox.addView(inputRow)

        root.addView(bottomBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)

        applyThemeColor()
        loadHistory()
        JarvisNews.schedulePeriodic(this)
        if (JarvisNews.isStale(this)) {
            thread { JarvisNews.syncNow(this) }
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        tts = TextToSpeech(this, this)
        initSpeech()
        val needPerms = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needPerms.add(Manifest.permission.CAMERA)
        }
        if (needPerms.isNotEmpty()) {
            requestPermissions(needPerms.toTypedArray(), 100)
        } else {
            scheduleListen(600)
            startCameraAnalysis()
        }
        updateCamBadge()
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            isActive && autoChat && !busy && !speaking && !listening) {
            scheduleListen(400)
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && cameraEnabled) {
            startCameraAnalysis()
        }
        updateCamBadge()
    }

    // --- CAMERAX (ON-DEMAND + ĐỔI TRƯỚC/SAU/TẮT) ---
    private fun cycleCameraMode() {
        when {
            !cameraEnabled -> {
                cameraEnabled = true
                cameraLens = CameraSelector.LENS_FACING_BACK
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), 101)
                } else {
                    startCameraAnalysis()
                }
                say("Đã bật camera sau.")
            }
            cameraLens == CameraSelector.LENS_FACING_BACK -> {
                cameraLens = CameraSelector.LENS_FACING_FRONT
                startCameraAnalysis()
                say("Đã chuyển sang camera trước.")
            }
            else -> {
                cameraEnabled = false
                unbindCamera()
                say("Đã tắt camera.")
            }
        }
        updateCamBadge()
    }

    private fun updateCamBadge() {
        val d = resources.displayMetrics.density
        val accent = getAccentColor()
        val hasPerm = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val on = cameraEnabled && hasPerm
        btnCam.text = when {
            !cameraEnabled -> "CAM: TẮT"
            !hasPerm -> "CAM: CHỜ"
            cameraLens == CameraSelector.LENS_FACING_FRONT -> "CAM: TRƯỚC"
            else -> "CAM: SAU"
        }
        btnCam.setTextColor(if (on) accent else Color.parseColor("#88FFFFFF"))
        btnCam.background = GradientDrawable().apply {
            cornerRadius = 18 * d
            setColor(Color.parseColor("#26000000"))
            setStroke((1.2f * d).toInt(), if (on) accent else Color.parseColor("#44FFFFFF"))
        }
    }

    private fun startCameraAnalysis() {
        if (!cameraEnabled) {
            unbindCamera()
            updateCamBadge()
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            updateCamBadge()
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()
                activeCamera = null

                if (!cameraEnabled || !isActive) {
                    updateCamBadge()
                    return@addListener
                }

                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    try {
                        val needFrame = synchronized(captureLock) { pendingCapture != null }
                        if (needFrame) {
                            val b64 = imageProxyToBase64(imageProxy)
                            finishCapture(b64)
                        }
                    } finally {
                        imageProxy.close()
                    }
                }

                val selector = CameraSelector.Builder()
                    .requireLensFacing(cameraLens)
                    .build()

                activeCamera = provider.bindToLifecycle(this, selector, analysis)
                updateCamBadge()
            } catch (e: Exception) {
                activeCamera = null
                updateCamBadge()
                runOnUiThread { say("Không mở được camera: ${e.message}") }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun unbindCamera() {
        activeCamera = null
        try { cameraProvider?.unbindAll() } catch (_: Exception) {}
        synchronized(captureLock) { pendingCapture = null }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
    }

    private fun captureFrame(onResult: (String?) -> Unit) {
        if (!cameraEnabled || activeCamera == null ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onResult(null)
            return
        }
        synchronized(captureLock) { pendingCapture = onResult }
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        mainHandler.postDelayed(captureTimeoutRunnable, 1500)
    }

    private fun finishCapture(b64: String?) {
        val cb = synchronized(captureLock) {
            val c = pendingCapture
            pendingCapture = null
            c
        }
        if (cb != null) {
            mainHandler.removeCallbacks(captureTimeoutRunnable)
            mainHandler.post { cb(b64) }
        }
    }

    private fun yuv420ToNv21(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer.duplicate()
        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yRowStride
            if (yPixelStride == 1) {
                val copyLen = minOf(width, yBuffer.limit() - rowStart)
                if (copyLen > 0) {
                    yBuffer.position(rowStart)
                    yBuffer.get(nv21, pos, copyLen)
                }
                pos += width
            } else {
                for (col in 0 until width) {
                    val idx = rowStart + col * yPixelStride
                    nv21[pos++] = if (idx < yBuffer.limit()) yBuffer.get(idx) else 0
                }
            }
        }

        val uvHeight = height / 2
        val uvWidth = width / 2
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        for (row in 0 until uvHeight) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until uvWidth) {
                val vIdx = vRowStart + col * vPixelStride
                val uIdx = uRowStart + col * uPixelStride
                if (vIdx < vBuffer.limit() && uIdx < uBuffer.limit()) {
                    nv21[pos++] = vBuffer.get(vIdx)
                    nv21[pos++] = uBuffer.get(uIdx)
                } else {
                    nv21[pos++] = 128.toByte()
                    nv21[pos++] = 128.toByte()
                }
            }
        }
        return nv21
    }

    private fun imageProxyToBase64(image: ImageProxy): String? {
        if (image.format != ImageFormat.YUV_420_888) return null
        return try {
            val nv21 = yuv420ToNv21(image)
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            val jpegOut = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 70, jpegOut)
            val rawBytes = jpegOut.toByteArray()

            val rawBmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
            val rotation = image.imageInfo.rotationDegrees.toFloat()
            val rotatedBmp = if (rotation != 0f) {
                val matrix = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
            } else {
                rawBmp
            }
            if (rotatedBmp !== rawBmp) rawBmp.recycle()

            val maxDim = maxOf(rotatedBmp.width, rotatedBmp.height)
            val finalBmp = if (maxDim > 640) {
                val ratio = 640f / maxDim
                val w = (rotatedBmp.width * ratio).toInt().coerceAtLeast(1)
                val h = (rotatedBmp.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(rotatedBmp, w, h, true)
            } else {
                rotatedBmp
            }
            if (finalBmp !== rotatedBmp) rotatedBmp.recycle()

            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
            finalBmp.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("vi", "VN"))
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            tts?.setSpeechRate(1.02f)
            tts?.setPitch(0.88f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { speaking = true }
                override fun onDone(utteranceId: String?) {
                    if (utteranceId?.startsWith("jarvis_chunk_") == true) return
                    runOnUiThread {
                        speaking = false
                        busy = false
                        if (autoChat) scheduleListen(500)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        speaking = false
                        busy = false
                        if (autoChat) scheduleListen(800)
                    }
                }
            })
            if (!ttsReady) say("Máy chưa tải gói giọng đọc tiếng Việt trong Cài đặt Google TTS.")
        } else {
            say("Không khởi tạo được giọng đọc Android.")
        }
    }

    private fun applyThemeColor() {
        val d = resources.displayMetrics.density
        val accent = getAccentColor()
        val isDefaultBlue = (prefs.getString("theme_color", "#00E5FF") ?: "#00E5FF").equals("#00E5FF", true)

        powerBox.background = GradientDrawable().apply {
            cornerRadius = 6 * d
            setColor(Color.parseColor("#CC051318"))
            setStroke((1.5f * d).toInt(), accent)
        }
        tvPowerTitle.setTextColor(accent)
        tvPowerState.setTextColor(accent)
        log.setTextColor(accent)
        btnSend.setTextColor(accent)

        val wantV2 = getUiVersion() == "v2"
        val loaded = if (wantV2) ensureReactorBitmaps(true) else ensureReactorBitmaps(false)
        val ringBmp = if (wantV2 && loaded) v2RingBmp else v1RingBmp
        val coreBmp = if (wantV2 && loaded) v2CoreBmp else v1CoreBmp

        if (ringBmp != null && coreBmp != null) {
            imgReactorRing.setImageBitmap(ringBmp)
            imgReactorCore.setImageBitmap(coreBmp)
            imgReactorCore.rotation = 0f
            imgReactorCore.visibility = View.VISIBLE
            if (isDefaultBlue) {
                imgReactorRing.clearColorFilter()
                imgReactorCore.clearColorFilter()
            } else {
                val filter = makeTintFilter(accent)
                imgReactorRing.colorFilter = filter
                imgReactorCore.colorFilter = filter
            }
        } else {
            val resId = resources.getIdentifier("bg_reactor", "drawable", packageName)
            if (resId != 0) imgReactorRing.setImageResource(resId)
            imgReactorCore.visibility = View.GONE
            if (isDefaultBlue) {
                imgReactorRing.clearColorFilter()
            } else {
                imgReactorRing.colorFilter = makeTintFilter(accent)
            }
        }
        updateCamBadge()
    }

    private fun saveHistory() {
        val arr = JSONArray()
        history.forEach { arr.put(it) }
        prefs.edit().putString("chat_history", arr.toString()).apply()
    }

    private fun loadHistory() {
        try {
            val raw = prefs.getString("chat_history", null) ?: return
            val arr = JSONArray(raw)
            history.clear()
            for (i in 0 until arr.length()) history.add(arr.getJSONObject(i))
        } catch (_: Exception) {}
    }

  private fun settings() {
        stopListening()
        val verText = if (getUiVersion() == "v2") "v2 (Bản mới)" else "v1 (Bản cũ)"
        val items = arrayOf(
            "1. API (Groq)",
            "2. Bộ nhớ lưu trữ cố định",
            "3. Giao diện lõi: $verText",
            "4. Màu sắc giao diện (7 màu)",
            "5. Bản tin JARVIS (6 giờ/lần)",
            "6. Căn chỉnh viền lõi ($verText)"
        )
        AlertDialog.Builder(this)
            .setTitle("Cài đặt JARVIS")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showApiDialog()
                    1 -> showMemoryDialog()
                    2 -> showUiVersionDialog()
                    3 -> showColorDialog()
                    4 -> showNewsDialog()
                    5 -> showAlignDialog()
                }
            }
            .setNegativeButton("Đóng") { _, _ -> if (autoChat) scheduleListen(500) }
            .setOnCancelListener { if (autoChat) scheduleListen(500) }
            .show()
    }
    private fun showUiVersionDialog() {
        val options = arrayOf("v1 (Bản cũ)", "v2 (Bản mới)")
        val checkedIdx = if (getUiVersion() == "v2") 1 else 0
        AlertDialog.Builder(this)
            .setTitle("Chọn giao diện lõi")
            .setSingleChoiceItems(options, checkedIdx) { dialog, which ->
                val chosen = if (which == 1) "v2" else "v1"
                prefs.edit().putString("ui_version", chosen).apply()
                applyThemeColor()
                if (chosen == "v2" && v2RingBmp == null) {
                    say("Chưa thấy ảnh v2.jpg trong drawable, đang giữ bản v1.")
                } else {
                    say("Đã chuyển sang giao diện ${options[which]}.")
                }
                dialog.dismiss()
                if (autoChat) scheduleListen(500)
            }
            .setNegativeButton("Hủy") { _, _ -> if (autoChat) scheduleListen(500) }
            .show()
    }
    private fun showAlignDialog() {
        val isV2 = getUiVersion() == "v2"
        val defCx = if (isV2) V2_CX else V1_CX
        val defCy = if (isV2) V2_CY else V1_CY
        val defCore = if (isV2) V2_CORE_R else V1_CORE_R
        val defOuter = if (isV2) V2_RING_OUTER_R else V1_RING_OUTER_R
        val d = resources.displayMetrics.density

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (4 * d).toInt())
        }

        fun addRow(label: String, key: String, def: Float, minV: Float, maxV: Float, step: Float) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun fmt(v: Float) = "$label: ${Math.round(v * 1000) / 1000f}"
            val tv = TextView(this).apply {
                text = fmt(getAlignVal(isV2, key, def))
                textSize = 14f
                setTextColor(Color.WHITE)
            }
            fun nudge(delta: Float) {
                val cur = getAlignVal(isV2, key, def)
                val next = (cur + delta).coerceIn(minV, maxV)
                setAlignVal(isV2, key, next)
                tv.text = fmt(next)
                reloadCurrentReactor()
            }
            val btnMinus = Button(this).apply {
                text = "−"
                setOnClickListener { nudge(-step) }
            }
            val btnPlus = Button(this).apply {
                text = "+"
                setOnClickListener { nudge(step) }
            }
            row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(btnMinus, LinearLayout.LayoutParams((48 * d).toInt(), (40 * d).toInt()))
            row.addView(btnPlus, LinearLayout.LayoutParams((48 * d).toInt(), (40 * d).toInt()))
            box.addView(row)
        }

        addRow("Tâm ngang (CX)", "cx", defCx, 0.30f, 0.70f, 0.004f)
        addRow("Tâm dọc (CY)", "cy", defCy, 0.30f, 0.70f, 0.004f)
        addRow("Cỡ lõi (CORE)", "core_r", defCore, 0.15f, 0.45f, 0.004f)
        addRow("Viền ngoài (OUTER)", "outer_r", defOuter, 0.25f, 0.60f, 0.004f)

        val dlg = AlertDialog.Builder(this)
            .setTitle("Căn chỉnh viền ${if (isV2) "v2" else "v1"}")
            .setView(box)
            .setNeutralButton("Mặc định") { _, _ ->
                listOf("cx", "cy", "core_r", "outer_r").forEach {
                    prefs.edit().remove((if (isV2) "v2_" else "v1_") + it).apply()
                }
                reloadCurrentReactor()
                showAlignDialog()
            }
            .setPositiveButton("Xong") { _, _ -> if (autoChat) scheduleListen(500) }
            .setOnCancelListener { if (autoChat) scheduleListen(500) }
            .create()

        dlg.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.BOTTOM)
        }
        dlg.show()
    }
    private fun showApiDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 16) }
        val edits = apiFields.map { (k, label, _) ->
            box.addView(TextView(this).apply { text = label; setPadding(0, 12, 0, 4) })
            k to EditText(this).apply {
                setSingleLine(); setText(cfg(k))
                if (k == "groq") inputType = 129
                box.addView(this)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("API (Groq)")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit().apply { edits.forEach { putString(it.first, it.second.text.toString().trim()) } }.apply()
                say("Đã lưu cấu hình API Groq.")
                if (autoChat) scheduleListen(500)
            }
            .setNegativeButton("Hủy") { _, _ -> if (autoChat) scheduleListen(500) }
            .show()
    }

    private fun showMemoryDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 16) }
        box.addView(TextView(this).apply {
            text = "Thông tin JARVIS luôn ghi nhớ cố định (để trống và Lưu sẽ quay về mặc định trong code):"
            setPadding(0, 0, 0, 12)
        })
        val edit = EditText(this).apply {
            setText(getMemoryText())
            minLines = 5
            gravity = Gravity.TOP or Gravity.START
        }
        box.addView(edit)
        AlertDialog.Builder(this)
            .setTitle("Bộ nhớ lưu trữ cố định")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Lưu bộ nhớ") { _, _ ->
                prefs.edit().putString("permanent_memory", edit.text.toString().trim()).apply()
                say("Đã cập nhật bộ nhớ cố định.")
                if (autoChat) scheduleListen(500)
            }
            .setNeutralButton("Xóa lịch sử chat") { _, _ ->
                history.clear()
                prefs.edit().remove("chat_history").apply()
                say("Đã xóa lịch sử trò chuyện.")
                if (autoChat) scheduleListen(500)
            }
            .setNegativeButton("Hủy") { _, _ -> if (autoChat) scheduleListen(500) }
            .show()
    }

    private fun showColorDialog() {
        val names = themeColors.map { it.first }.toTypedArray()
        val currentHex = prefs.getString("theme_color", "#00E5FF")
        val checkedIdx = themeColors.indexOfFirst { it.second.equals(currentHex, true) }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Chọn màu giao diện")
            .setSingleChoiceItems(names, checkedIdx) { dialog, which ->
                prefs.edit().putString("theme_color", themeColors[which].second).apply()
                applyThemeColor()
                say("Đã đổi màu sang ${themeColors[which].first}.")
                dialog.dismiss()
                if (autoChat) scheduleListen(500)
            }
            .setNegativeButton("Hủy") { _, _ -> if (autoChat) scheduleListen(500) }
            .show()
    }
private fun showNewsDialog() {
        val autoText = if (JarvisNews.isAutoEnabled(this)) "BẬT" else "TẮT"
        val items = arrayOf(
            "Đọc bản tin 3–5 phút mới nhất",
            "Cập nhật tin ngay bây giờ",
            "Tự kiểm tra tin mới 6 giờ/lần: $autoText",
            "Xem trạng thái & nguồn lỗi"
        )
        AlertDialog.Builder(this)
            .setTitle("JARVIS NEWS SYSTEM")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> playFullNews()
                    1 -> refreshNewsNow(autoRead = true)
                    2 -> {
                        val next = !JarvisNews.isAutoEnabled(this)
                        JarvisNews.setAutoEnabled(this, next)
                        say("Đã ${if (next) "bật" else "tắt"} tự cập nhật tin 6 giờ/lần.")
                        if (autoChat) scheduleListen(600)
                    }
                    3 -> {
                        say(JarvisNews.formatStatus(this))
                        if (autoChat) scheduleListen(1000)
                    }
                }
            }
            .setNegativeButton("Đóng") { _, _ -> if (autoChat) scheduleListen(500) }
            .setOnCancelListener { if (autoChat) scheduleListen(500) }
            .show()
    }

    private fun playFullNews() {
        val cache = JarvisNews.loadCache(this)
        if (cache == null || cache.briefingText.isBlank()) {
            refreshNewsNow(autoRead = true)
            return
        }
        busy = true
        say("Đang đọc bản tin (${cache.verifiedClusterCount} sự kiện ≥2 nguồn)...")
        speakLong(cache.briefingText)
    }

    private fun refreshNewsNow(autoRead: Boolean) {
        busy = true
        say("Đang tổng hợp tin từ VnExpress, VTV, Tuổi Trẻ, Thanh Niên...")
        thread {
            val cache = JarvisNews.syncNow(this)
            runOnUiThread {
                if (cache == null) {
                    busy = false
                    val msg = "Chưa tải được bản tin mới, Ngài kiểm tra mạng nhé."
                    say(msg)
                    speak(msg)
                } else if (autoRead) {
                    say("Đã cập nhật (${cache.totalArticles} bài, ${cache.verifiedClusterCount} sự kiện ≥2 nguồn). Đang đọc bản tin...")
                    speakLong(cache.briefingText)
                } else {
                    val msg = "Đã cập nhật bản tin với ${cache.verifiedClusterCount} sự kiện đối chiếu từ hai nguồn trở lên."
                    say(msg)
                    speak(msg)
                }
            }
        }
    }
    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

  private fun startSpinning() {
        if (spinAnim == null) {
            spinAnim = ObjectAnimator.ofFloat(imgReactorRing, View.ROTATION, 0f, 360f).apply {
                duration = 9000
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
            }
        }
        if (spinAnim?.isRunning != true) spinAnim?.start()
    }

    private fun getAlignVal(isV2: Boolean, key: String, def: Float): Float {
        val prefix = if (isV2) "v2_" else "v1_"
        return prefs.getFloat(prefix + key, def)
    }

    private fun setAlignVal(isV2: Boolean, key: String, value: Float) {
        val prefix = if (isV2) "v2_" else "v1_"
        prefs.edit().putFloat(prefix + key, value).apply()
    }

    private fun reloadCurrentReactor() {
        val isV2 = getUiVersion() == "v2"
        imgReactorRing.setImageDrawable(null)
        imgReactorCore.setImageDrawable(null)
        if (isV2) {
            v2RingBmp?.recycle(); v2RingBmp = null
            v2CoreBmp?.recycle(); v2CoreBmp = null
        } else {
            v1RingBmp?.recycle(); v1RingBmp = null
            v1CoreBmp?.recycle(); v1CoreBmp = null
        }
        applyThemeColor()
    }

    private fun ensureReactorBitmaps(isV2: Boolean): Boolean {
        if (isV2 && v2RingBmp != null && v2CoreBmp != null) return true
        if (!isV2 && v1RingBmp != null && v1CoreBmp != null) return true
        val resName = if (isV2) "v2" else "bg_reactor"
        val resId = resources.getIdentifier(resName, "drawable", packageName)
        if (resId == 0) return false
        val opts = BitmapFactory.Options().apply { inScaled = false }
        val raw = BitmapFactory.decodeResource(resources, resId, opts) ?: return false
        val cxRatio = getAlignVal(isV2, "cx", if (isV2) V2_CX else V1_CX)
        val cyRatio = getAlignVal(isV2, "cy", if (isV2) V2_CY else V1_CY)
        val coreR = getAlignVal(isV2, "core_r", if (isV2) V2_CORE_R else V1_CORE_R)
        val outerR = getAlignVal(isV2, "outer_r", if (isV2) V2_RING_OUTER_R else V1_RING_OUTER_R)
        return try {
            val (ring, core) = buildLayers(raw, cxRatio, cyRatio, coreR, outerR)
            if (isV2) {
                v2RingBmp = ring
                v2CoreBmp = core
            } else {
                v1RingBmp = ring
                v1CoreBmp = core
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            raw.recycle()
        }
    }

    private fun buildLayers(
        src: Bitmap,
        cxRatio: Float,
        cyRatio: Float,
        coreRatioOfBase: Float,
        outerRatioOfBase: Float
    ): Pair<Bitmap, Bitmap> {
        val base = minOf(src.width, src.height).toFloat()
        val cx = src.width * cxRatio
        val cy = src.height * cyRatio
        val outerR = maxOf(base * outerRatioOfBase, 10f)
        val coreR = minOf(base * coreRatioOfBase, outerR * 0.99f)
        val outSize = 720
        val center = outSize / 2f
        val scale = outSize / (2f * outerR)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        // Dựng ảnh vuông đúng tâm (cx, cy), giữ nguyên tỷ lệ 1:1 dù sát mép
        val squareBmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(squareBmp).apply {
                drawBitmap(
                    src,
                    null,
                    RectF(
                        center - cx * scale,
                        center - cy * scale,
                        center + (src.width - cx) * scale,
                        center + (src.height - cy) * scale
                    ),
                    paint
                )
            }

            val coreRatio = (coreR / outerR).coerceIn(0.1f, 0.99f)
            val coreBmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
            Canvas(coreBmp).apply {
                paint.xfermode = null
                paint.color = Color.WHITE
                drawCircle(center, center, center * coreRatio, paint)
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
                drawBitmap(squareBmp, 0f, 0f, paint)
                paint.xfermode = null
            }

            val holeRatio = ((coreR - base * 0.004f) / outerR).coerceIn(0.05f, coreRatio)
            val ringBmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
            Canvas(ringBmp).apply {
                paint.xfermode = null
                paint.color = Color.WHITE
                drawCircle(center, center, center, paint)
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
                drawBitmap(squareBmp, 0f, 0f, paint)
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
                paint.color = Color.WHITE
                drawCircle(center, center, center * holeRatio, paint)
                paint.xfermode = null
            }
            ringBmp to coreBmp
        } finally {
            squareBmp.recycle()
        }
    }
    private fun makeTintFilter(color: Int): ColorMatrixColorFilter {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        val cm = ColorMatrix().apply {
            setSaturation(0f)
            postConcat(
                ColorMatrix(
                    floatArrayOf(
                        r, 0f, 0f, 0f, 0f,
                        0f, g, 0f, 0f, 0f,
                        0f, 0f, b, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        return ColorMatrixColorFilter(cm)
    }

    private fun say(s: String) { log.text = s }

    private fun initSpeech() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            say("Máy không hỗ trợ nhận diện giọng nói nền.")
            return
        }
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    say("Tôi đang nghe, thưa Ngài.")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { listening = false }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    listening = false
                    if (isActive && autoChat && !busy && !speaking) scheduleListen(800)
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                    if (!text.isNullOrEmpty() && !busy) {
                        ask(text)
                    } else if (isActive && autoChat && !busy) {
                        scheduleListen(600)
                    }
                }
            })
        }
    }

    private fun scheduleListen(delayMs: Long) {
        if (!isActive || !autoChat || busy || speaking) return
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.postDelayed(listenRunnable, delayMs)
    }

    private val listenRunnable = Runnable {
        if (isActive && autoChat && !busy && !speaking && !listening) startSilentListening()
    }

    private fun startSilentListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (busy || speaking || listening) return
        try {
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            speech?.startListening(i)
        } catch (_: Exception) {
            if (autoChat) scheduleListen(1000)
        }
    }

    private fun stopListening() {
        listening = false
        try { speech?.cancel() } catch (_: Exception) {}
    }

    private fun command(q: String): String? {
        val s = q.lowercase().trim().trimEnd('.', '!', '?')
        // Hỏi giờ / ngày / thứ trực tiếp từ đồng hồ máy (không gửi sang Groq)
        if (s.contains("mấy giờ") || s.contains("bây giờ là") || s.contains("giờ hiện tại")) {
            val fmt = java.text.SimpleDateFormat("HH 'giờ' mm 'phút'", java.util.Locale("vi", "VN")).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
            }
            return "Bây giờ là ${fmt.format(java.util.Date())}, thưa Ngài."
        }
        if (s.contains("hôm nay ngày") || s.contains("ngày mấy") || s.contains("thứ mấy") || s.contains("ngày bao nhiêu")) {
            val fmt = java.text.SimpleDateFormat("EEEE, 'ngày' dd 'tháng' MM 'năm' yyyy", java.util.Locale("vi", "VN")).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
            }
            return "Hôm nay là ${fmt.format(java.util.Date())}, thưa Ngài."
        }
                // Chế độ ngủ / thức ngay trong app (Cách 1)
        if (s.contains("ngủ đi") || s.contains("tạm nghỉ") || s == "chế độ chờ") {
            isActive = false
            return "Tôi chuyển sang chế độ chờ, khi cần Ngài cứ gọi Gia vít."
        }
        if (!isActive) {
            val wakeWords = listOf("jarvis", "gia vít", "gia vịt", "hey jarvis", "dậy đi")
            return if (wakeWords.any { s.contains(it) }) {
                isActive = true
                "Tôi đang nghe, thưa Ngài."
            } else {
                "" // đang ngủ -> bỏ qua các câu nói khác
            }
        }
        // Hỏi thời tiết (mặc định Thái Nguyên, có thể kèm tên tỉnh/thành)
        if (s.contains("thời tiết") || s.contains("trời có mưa") || s.contains("có mưa không") || s.contains("bao nhiêu độ")) {
            val city = when {
                s.contains(" ở ") -> s.substringAfter(" ở ")
                s.contains(" tại ") -> s.substringAfter(" tại ")
                else -> null
            }?.replace(Regex("(hôm nay|ngày mai|bây giờ|hiện tại|không|thế nào|như thế nào)"), "")
                ?.trim()
                ?.takeIf { it.length >= 2 }

            busy = true
            say("Đang kiểm tra thời tiết${if (city != null) " tại $city" else " tại Thái Nguyên"}...")
            thread {
                val res = fetchWeather(city)
                runOnUiThread {
                    say(res)
                    speak(res)
                }
            }
            return ""
        }
        // Tắt và khóa màn hình ngay bằng AccessibilityService
        if (s.contains("tắt màn hình") || s.contains("khóa màn hình") || s.contains("khóa máy")) {
            if (!LockService.isEnabled()) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {}
                return "Ngài chưa bật quyền Hỗ trợ. Tôi đã mở cài đặt, Ngài vào Ứng dụng đã cài đặt rồi bật Gia vít Khóa màn hình nhé."
            }
            stopListening()
            say("Đã khóa màn hình.")
            val ok = LockService.lockNow()
            return if (ok) "" else "Phiên bản Android trên máy này chưa hỗ trợ khóa màn hình tự động."
        }
        // Lệnh bản tin JARVIS (chạy trước needsVision)
        val sNews = s.replace("tin tức", "tin")
        if (sNews == "dừng đọc" || sNews == "dừng đọc tin" || sNews == "tắt bản tin" || sNews == "dừng tin") {
            stopVoice()
            return "Đã dừng đọc bản tin."
        }
        if (sNews.contains("cập nhật tin") || sNews.contains("làm mới tin") || sNews.contains("tải lại tin")) {
            refreshNewsNow(autoRead = false)
            return ""
        }
        val catMap = mapOf(
            "thời sự" to "Thời sự Việt Nam",
            "thế giới" to "Thế giới",
            "công nghệ" to "Công nghệ",
            "khoa học" to "Khoa học",
            "kinh tế" to "Kinh tế",
            "giáo dục" to "Giáo dục",
            "thể thao" to "Thể thao"
        )
        val isNewsIntent = listOf(
            "điểm tin", "bản tin", "đọc tin", "xem tin", "tóm tắt tin",
            "tổng hợp tin", "tin hôm nay", "tóm tắt hôm nay", "tin mới",
            "tin nóng", "có tin gì", "tin gì", "tin sáng", "tin trưa",
            "tin chiều", "tin tối", "tin 24h", "tin 24 giờ",
            "tin trong ngày", "báo hôm nay"
        ).any { sNews.contains(it) } || s.contains("tin tức") || sNews.contains("thời sự hôm nay")

        if (isNewsIntent) {
            val matchedCat = catMap.entries.firstOrNull { sNews.contains(it.key) }?.value
            if (matchedCat != null) {
                busy = true
                say("Đang tóm tắt chuyên mục $matchedCat...")
                thread {
                    val res = try {
                        JarvisNews.getCategoryBriefing(this, matchedCat)
                    } catch (e: Exception) {
                        "Không tóm tắt được chuyên mục $matchedCat: ${e.message}"
                    }
                    runOnUiThread {
                        say(res)
                        speakLong(res)
                    }
                }
                return ""
            }
            playFullNews()
            return ""
        }
        // Điều khiển đèn pin (ưu tiên CameraX khi đang giữ camera sau)
        if (s == "bật đèn pin" || s == "tắt đèn pin") {
            val enable = s.startsWith("bật")
            val cam = activeCamera
            return if (cam != null && cam.cameraInfo.hasFlashUnit()) {
                cam.cameraControl.enableTorch(enable)
                "Đã ${if (enable) "bật" else "tắt"} đèn pin."
            } else {
                val cm = getSystemService(CameraManager::class.java)
                val id = cm.cameraIdList.firstOrNull {
                    cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return "Máy không có đèn pin."
                cm.setTorchMode(id, enable)
                "Đã ${if (enable) "bật" else "tắt"} đèn pin."
            }
        }
        // Điều khiển camera bằng giọng nói
        when (s) {
            "tắt camera", "đóng camera" -> {
                cameraEnabled = false
                unbindCamera()
                updateCamBadge()
                return "Đã tắt camera."
            }
            "bật camera", "mở camera" -> {
                cameraEnabled = true
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), 101)
                    updateCamBadge()
                    return "Cần cấp quyền camera trước."
                }
                startCameraAnalysis()
                return "Đã bật camera."
            }
            "camera trước", "bật camera trước", "mở camera trước", "chuyển camera trước", "đổi sang camera trước" -> {
                cameraEnabled = true
                cameraLens = CameraSelector.LENS_FACING_FRONT
                startCameraAnalysis()
                return "Đã chuyển sang camera trước."
            }
            "camera sau", "bật camera sau", "mở camera sau", "chuyển camera sau", "đổi sang camera sau" -> {
                cameraEnabled = true
                cameraLens = CameraSelector.LENS_FACING_BACK
                startCameraAnalysis()
                return "Đã chuyển sang camera sau."
            }
            "đổi camera", "chuyển camera", "lật camera" -> {
                cameraEnabled = true
                cameraLens = if (cameraLens == CameraSelector.LENS_FACING_BACK) {
                    CameraSelector.LENS_FACING_FRONT
                } else {
                    CameraSelector.LENS_FACING_BACK
                }
                startCameraAnalysis()
                return if (cameraLens == CameraSelector.LENS_FACING_FRONT) "Đã chuyển sang camera trước." else "Đã chuyển sang camera sau."
            }
        }
        Regex("^đặt báo thức (?:lúc )?(\\d{1,2})(?: ?giờ|:|h) ?(\\d{1,2})?(?: phút)?$").find(s)?.let {
            val h = it.groupValues[1].toInt(); val m = it.groupValues[2].toIntOrNull() ?: 0
            if (h > 23 || m > 59) return "Giờ không hợp lệ."
            startActivity(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m))
            return "Đang đặt báo thức lúc $h giờ $m phút."
        }
        if (s.startsWith("mở ")) {
            val name = s.removePrefix("mở ").removePrefix("ứng dụng ").trim()
            val apps = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            val app = apps.firstOrNull { it.loadLabel(packageManager).toString().lowercase() == name } ?: return null
            startActivity(packageManager.getLaunchIntentForPackage(app.activityInfo.packageName))
            return "Đang mở $name."
        }
        return null
    }

    private fun needsVision(q: String): Boolean {
        val s = q.lowercase()
        val keywords = listOf(
            "nhìn", "xem đây", "xem giúp", "xem hộ", "đây là gì", "cái gì đây",
            "trước mặt", "phía trước", "đọc giúp", "chữ gì", "màu gì",
            "trên tay", "trong hình", "mô tả cảnh", "vật gì", "ai đây", "cầm gì", "quan sát"
        )
        return keywords.any { s.contains(it) }
    }

    private fun ask(q: String) {
        stopListening()
        say("Đang xử lý: \"$q\"")
        val done = try { command(q) } catch (e: Exception) { "Không làm được: ${e.message}" }
        if (done != null) {
            if (done.isNotEmpty()) {
                say(done)
                speak(done)
            }
            return
        }
        busy = true
        if (needsVision(q)) {
            if (!cameraEnabled || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                val msg = "Camera đang tắt hoặc chưa được cấp quyền. Ngài chạm nút CAM hoặc nói bật camera nhé."
                say(msg)
                speak(msg)
                return
            }
            say("Đang quan sát qua camera...")
            captureFrame { frameB64 ->
                if (frameB64 == null) {
                    val msg = "Chưa lấy được khung hình từ camera, Ngài thử lại nhé."
                    say(msg)
                    speak(msg)
                } else {
                    sendToGroq(q, frameB64)
                }
            }
        } else {
            sendToGroq(q, null)
        }
    }

    private fun sendToGroq(q: String, frameB64: String?) {
        val mem = getMemoryText()
        val nowStr = java.text.SimpleDateFormat("HH:mm, EEEE dd/MM/yyyy", java.util.Locale("vi", "VN")).apply {
            timeZone = java.util.TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }.format(java.util.Date())
        val sysPrompt = "Bạn là JARVIS, trợ lý giọng nói có thể nhìn qua camera. Luôn trả lời bằng tiếng Việt, ngắn gọn, tự nhiên, không dùng markdown hay emoji." +
            "\nThời gian hiện tại ở Thái Nguyên, Việt Nam: $nowStr." +
            if (mem.isNotEmpty()) "\nBộ nhớ cố định về người dùng (luôn tuân theo): $mem" else ""

        val useVision = !frameB64.isNullOrEmpty()
        val targetModel = if (useVision) cfg("vision_model") else cfg("model")

        val userContent: Any = if (useVision) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", q))
                .put(
                    JSONObject().put("type", "image_url").put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$frameB64")
                    )
                )
        } else {
            q
        }

        val userMsgForApi = JSONObject().put("role", "user").put("content", userContent)
        val userMsgForHistory = JSONObject().put("role", "user").put("content", q)
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", sysPrompt))
        history.forEach { msgs.put(it) }
        msgs.put(userMsgForApi)

        thread {
            try {
                val body = JSONObject().put("model", targetModel).put("messages", msgs)
                val res = post("https://api.groq.com/openai/v1/chat/completions", cfg("groq"), body)
                val a = JSONObject(String(res)).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
                runOnUiThread {
                    history.add(userMsgForHistory)
                    history.add(JSONObject().put("role", "assistant").put("content", a))
                    while (history.size > 16) history.removeAt(0)
                    saveHistory()
                    say(a)
                    speak(a)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    say("Lỗi Groq: ${e.message}")
                    if (autoChat) scheduleListen(1200)
                }
            }
        }
    }
    private fun fixPronunciation(text: String): String {
        return text
            .replace(Regex("(?i)\\bj\\.a\\.r\\.v\\.i\\.s\\.?\\b"), "Gia vít")
            .replace(Regex("(?i)\\bjarvis\\b"), "Gia vít")
            .replace(Regex("(?i)\\biron\\s*man\\b"), "Ai rừn men")
            .replace(Regex("(?i)\\btony\\s*stark\\b"), "Tô ni Sờ tác")
    }
    private fun speak(text: String) {
        if (!ttsReady || tts == null) {
            busy = false
            if (autoChat) scheduleListen(800)
            return
        }
        speaking = true
       tts?.speak(fixPronunciation(text), TextToSpeech.QUEUE_FLUSH, null, "jarvis_utt_${System.currentTimeMillis()}")
    }
private fun speakLong(text: String) {
        if (!ttsReady || tts == null) {
            busy = false
            if (autoChat) scheduleListen(800)
            return
        }
        val chunks = JarvisNews.splitForTts(fixPronunciation(text))
        if (chunks.isEmpty()) {
            busy = false
            if (autoChat) scheduleListen(800)
            return
        }
        speaking = true
        chunks.forEachIndexed { idx, part ->
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val uid = if (idx == chunks.lastIndex) "jarvis_utt_${System.currentTimeMillis()}" else "jarvis_chunk_$idx"
            tts?.speak(part, mode, null, uid)
        }
    }
private fun fetchWeather(place: String?): String {
        return try {
            var lat = 21.5942
            var lon = 105.8482
            var label = "Thái Nguyên"

            if (!place.isNullOrBlank()) {
                val qEnc = java.net.URLEncoder.encode(place.trim(), "UTF-8")
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$qEnc&count=1&language=vi&format=json"
                val gc = java.net.URL(geoUrl).openConnection() as java.net.HttpURLConnection
                gc.connectTimeout = 8000
                gc.readTimeout = 8000
                if (gc.responseCode in 200..299) {
                    val gRes = gc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val arr = JSONObject(gRes).optJSONArray("results")
                    if (arr != null && arr.length() > 0) {
                        val first = arr.getJSONObject(0)
                        lat = first.getDouble("latitude")
                        lon = first.getDouble("longitude")
                        label = first.optString("name", place)
                    }
                }
            }

            val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
                "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&timezone=Asia%2FBangkok&forecast_days=1"
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            if (c.responseCode !in 200..299) return "Chưa lấy được dữ liệu thời tiết lúc này, thưa Ngài."

            val root = JSONObject(c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val cur = root.getJSONObject("current")
            val temp = Math.round(cur.getDouble("temperature_2m"))
            val feel = Math.round(cur.getDouble("apparent_temperature"))
            val hum = cur.getInt("relative_humidity_2m")
            val wind = Math.round(cur.getDouble("wind_speed_10m"))
            val code = cur.getInt("weather_code")

            val daily = root.getJSONObject("daily")
            val tMax = Math.round(daily.getJSONArray("temperature_2m_max").getDouble(0))
            val tMin = Math.round(daily.getJSONArray("temperature_2m_min").getDouble(0))
            val rainProb = daily.getJSONArray("precipitation_probability_max").optInt(0, 0)

            val desc = when (code) {
                0 -> "trời quang"
                1, 2 -> "ít mây"
                3 -> "nhiều mây"
                45, 48 -> "có sương mù"
                51, 53, 55, 56, 57 -> "có mưa phùn"
                61, 63, 65, 66, 67 -> "có mưa"
                71, 73, 75, 77 -> "có tuyết"
                80, 81, 82 -> "có mưa rào"
                95, 96, 99 -> "có dông"
                else -> "thời tiết ổn định"
            }

            "Thời tiết tại $label hiện tại $desc, nhiệt độ $temp độ C, cảm giác như $feel độ, " +
                "độ ẩm $hum phần trăm, gió $wind ki lô mét một giờ. " +
                "Hôm nay dao động từ $tMin đến $tMax độ, khả năng mưa cao nhất $rainProb phần trăm."
        } catch (_: Exception) {
            "Không kết nối được máy chủ thời tiết, Ngài kiểm tra mạng giúp tôi nhé."
        }
    }
    private fun post(url: String, key: String, body: JSONObject): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 60000
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode} ${c.errorStream?.bufferedReader()?.readText()?.take(200)}")
        return c.inputStream.use { it.readBytes() }
    }

    private fun stopVoice() {
        try { tts?.stop() } catch (_: Exception) {}
        speaking = false
        busy = false
    }

        override fun onResume() {
        super.onResume()
        // Đang mở app -> dừng WakeService để giải phóng mic
        stopService(Intent(this, WakeService::class.java))
        isActive = true
        hideSystemBars()
        startSpinning()
        if (intent?.getBooleanExtra("woken_by_service", false) == true) {
            intent?.removeExtra("woken_by_service")
            val msg = "Tôi đang nghe, thưa Ngài."
            say(msg)
            speak(msg)
        }
        if (cameraEnabled && activeCamera == null &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameraAnalysis()
        }
        updateCamBadge()
        if (autoChat) scheduleListen(600)
    }

        override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("woken_by_service", false)) {
            intent.removeExtra("woken_by_service")
            isActive = true
            val msg = "Tôi đang nghe, thưa Ngài."
            say(msg)
            speak(msg)
        }
    }

    override fun onPause() {
        isActive = false
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(captureTimeoutRunnable)
        synchronized(captureLock) {
            if (pendingCapture != null) {
                pendingCapture = null
                busy = false
            }
        }
        stopListening()
        // Thoát app -> bật WakeService nếu đã bật tính năng và đã cấp quyền mic
        if (bgWakeEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            val svc = Intent(this, WakeService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        isActive = false
        mainHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        unbindCamera()
        cameraExecutor.shutdown()
        spinAnim?.cancel()
        stopVoice()
        tts?.shutdown()
        speech?.destroy()
        imgReactorRing.setImageDrawable(null)
        imgReactorCore.setImageDrawable(null)
       v1RingBmp?.recycle(); v1RingBmp = null
        v1CoreBmp?.recycle(); v1CoreBmp = null
        super.onDestroy()
    }
}
