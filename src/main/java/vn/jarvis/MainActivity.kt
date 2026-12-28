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
import android.media.MediaPlayer
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.*
import org.json.*
import java.io.File
import java.net.*
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var log: TextView
    private lateinit var input: EditText
    private lateinit var imgReactor: ImageView
    private lateinit var tvPowerPct: TextView
    private lateinit var tvPowerState: TextView
    private var spinAnim: ObjectAnimator? = null
    private var player: MediaPlayer? = null
    private var speech: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val history = mutableListOf<JSONObject>()
    private var busy = false
    private var listening = false
    private var autoChat = true
    private var isActive = true

    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
    private val fields = listOf(
        Triple("groq", "Khóa API Groq", ""),
        Triple("model", "Mô hình Groq", "openai/gpt-oss-120b"),
        Triple("lar", "Khóa API LaRouter", ""),
        Triple("voice", "Mã giọng nói (voice ID)", ""),
        Triple("tts", "Mô hình giọng: larouter-tts hoặc larouter-tts-hd", "larouter-tts")
    )

    private fun cfg(k: String) = prefs.getString(k, null)?.takeIf { it.isNotBlank() }
        ?: fields.first { it.first == k }.third

    // Cập nhật % pin thực tế vào ô vuông POWER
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

        val d = resources.displayMetrics.density
        val cyan = Color.parseColor("#00E5FF")

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. LOGO ARC REACTOR (bg_reactor.png) Ở CHÍNH GIỮA — XOAY TRÒN LIÊN TỤC
        imgReactor = ImageView(this).apply {
            val resId = resources.getIdentifier("bg_reactor", "drawable", packageName)
            if (resId != 0) setImageResource(resId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                if (player?.isPlaying == true) {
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
        val reactorSize = (260 * d).toInt()
        root.addView(imgReactor, FrameLayout.LayoutParams(reactorSize, reactorSize, Gravity.CENTER))

        // Bắt đầu xoay logo liên tục ngay khi mở app
        startSpinning()

        // 2. Ô VUÔNG GHI POWER (HIỂN THỊ % PIN THIẾT BỊ) GIỮ NGUYÊN BÊN PHẢI
        val powerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 6 * d
                setColor(Color.parseColor("#CC051318"))
                setStroke((1.5f * d).toInt(), cyan)
            }
        }
        powerBox.addView(TextView(this).apply {
            text = "POWER"
            setTextColor(cyan)
            textSize = 9f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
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
            setTextColor(Color.parseColor("#00FFCC"))
            textSize = 8f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        powerBox.addView(tvPowerPct)
        powerBox.addView(tvPowerState)
        root.addView(powerBox, FrameLayout.LayoutParams((74 * d).toInt(), -2, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = (14 * d).toInt()
        })

        // 3. NÚT MỜ GÓC TRÊN: ✕ THOÁT & ⚙ CÀI ĐẶT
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
        val btnSettings = circleBtn("⚙") { settings() }.apply {
            (layoutParams as RelativeLayout.LayoutParams).addRule(RelativeLayout.ALIGN_PARENT_END)
        }
        topBar.addView(btnClose)
        topBar.addView(btnSettings)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // 4. KHUNG CHỮ & Ô NHẬP LỆNH GỌN Ở DƯỚI CÙNG
        val bottomBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * d).toInt(), (8 * d).toInt(), (18 * d).toInt(), (20 * d).toInt())
        }
        log = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CC00E5FF"))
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
        val btnSend = TextView(this).apply {
            text = "Gửi"
            textSize = 14f
            setTextColor(cyan)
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

        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        initSpeech()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 100)
        } else {
            scheduleListen(600)
        }
    }

    // Ẩn thanh trạng thái & thanh điều hướng để app Full màn hình 100%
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
            spinAnim = ObjectAnimator.ofFloat(imgReactor, View.ROTATION, 0f, 360f).apply {
                duration = 9000
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
            }
        }
        if (spinAnim?.isRunning != true) spinAnim?.start()
    }

    private fun say(s: String) {
        log.text = s
    }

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
                    if (isActive && autoChat && !busy && player?.isPlaying != true) {
                        scheduleListen(800)
                    }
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
        if (!isActive || !autoChat || busy || player?.isPlaying == true) return
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.postDelayed(listenRunnable, delayMs)
    }

    private val listenRunnable = Runnable {
        if (isActive && autoChat && !busy && player?.isPlaying != true && !listening) {
            startSilentListening()
        }
    }

    private fun startSilentListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 100)
            return
        }
        if (busy || player?.isPlaying == true || listening) return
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

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        if (req == 100 && res.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scheduleListen(400)
        } else {
            say("Chưa cấp quyền micro.")
        }
    }

    private fun settings() {
        stopListening()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 16) }
        val edits = fields.map { (k, label, _) ->
            box.addView(TextView(this).apply { text = label })
            k to EditText(this).apply {
                setSingleLine(); setText(cfg(k))
                if (k == "groq" || k == "lar") inputType = 129
                box.addView(this)
            }
        }
        AlertDialog.Builder(this).setTitle("Cài đặt").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit().apply { edits.forEach { putString(it.first, it.second.text.toString().trim()) } }.apply()
                if (autoChat) scheduleListen(500)
            }
            .setNegativeButton("Hủy") { _, _ -> if (autoChat) scheduleListen(500) }
            .setOnCancelListener { if (autoChat) scheduleListen(500) }
            .show()
    }

    private fun command(q: String): String? {
        val s = q.lowercase().trim().trimEnd('.', '!')
        if (s == "bật đèn pin" || s == "tắt đèn pin") {
            val cm = getSystemService(CameraManager::class.java)
            val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return "Máy không có đèn pin."
            cm.setTorchMode(id, s.startsWith("bật"))
            return "Đã ${s.substringBefore(' ')} đèn pin."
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

    private fun ask(q: String) {
        stopListening()
        say("Đang xử lý: \"$q\"")
        val done = try { command(q) } catch (e: Exception) { "Không làm được: ${e.message}" }
        if (done != null) { say(done); thread { speak(done) }; return }
        busy = true
        val user = JSONObject().put("role", "user").put("content", q)
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content",
            "Bạn là JARVIS, trợ lý giọng nói. Luôn trả lời bằng tiếng Việt, ngắn gọn, tự nhiên, không dùng markdown hay emoji. Bạn không tự điều khiển được điện thoại, đừng nói là đã làm."))
        history.forEach { msgs.put(it) }
        msgs.put(user)
        val model = cfg("model")
        thread {
            try {
                val body = JSONObject().put("model", model).put("messages", msgs)
                val res = post("https://api.groq.com/openai/v1/chat/completions", cfg("groq"), body)
                val a = JSONObject(String(res)).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
                runOnUiThread {
                    history.add(user); history.add(JSONObject().put("role", "assistant").put("content", a))
                    while (history.size > 12) history.removeAt(0)
                    say(a)
                }
                speak(a)
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    say("Lỗi Groq: ${e.message}")
                    if (autoChat) scheduleListen(1200)
                }
            }
        }
    }

    private fun speak(text: String) {
        try {
            if (cfg("lar").isEmpty() || cfg("voice").isEmpty()) throw Exception("chưa nhập khóa hoặc mã giọng trong Cài đặt")
            val body = JSONObject().put("model", cfg("tts")).put("voice", cfg("voice")).put("input", text).put("response_format", "mp3")
            val file = File(cacheDir, "say.mp3")
            file.writeBytes(post("https://i-larouter.lapage.vn/v1/audio/speech", cfg("lar"), body))
            runOnUiThread {
                stopVoice()
                try {
                    say(text)
                    player = MediaPlayer().apply {
                        setDataSource(file.path)
                        prepare()
                        setOnCompletionListener {
                            busy = false
                            if (autoChat) scheduleListen(500)
                        }
                        start()
                    }
                } catch (_: Exception) {
                    busy = false
                    say("Không phát được âm thanh.")
                    if (autoChat) scheduleListen(800)
                }
            }
        } catch (e: Exception) {
            runOnUiThread {
                busy = false
                say("Lỗi giọng nói: ${e.message}")
                if (autoChat) scheduleListen(1000)
            }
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
        player?.release()
        player = null
        busy = false
    }

    override fun onResume() {
        super.onResume()
        isActive = true
        hideSystemBars()
        startSpinning()
        if (autoChat) scheduleListen(600)
    }

    override fun onPause() {
        isActive = false
        mainHandler.removeCallbacks(listenRunnable)
        stopListening()
        super.onPause()
    }

    override fun onDestroy() {
        isActive = false
        mainHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        spinAnim?.cancel()
        stopVoice()
        speech?.destroy()
        super.onDestroy()
    }
}
