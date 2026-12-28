package vn.jarvis

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.*
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.media.MediaPlayer
import android.os.Bundle
import android.provider.AlarmClock
import android.speech.RecognizerIntent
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
    private lateinit var imgJarvis: ImageView
    private var spinAnim: ObjectAnimator? = null
    private var player: MediaPlayer? = null
    private val history = mutableListOf<JSONObject>()
    private var busy = false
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

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)

        // Ẩn thanh tiêu đề và chuyển toàn bộ màn hình sang đen tuyền
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }

        // 1. Hình duy nhất ở chính giữa màn hình (bấm vào hình để NÓI)
        imgJarvis = ImageView(this).apply {
            val resId = resources.getIdentifier("bg_reactor", "drawable", packageName)
            if (resId != 0) setImageResource(resId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { listen() }
        }
        val imgSize = (280 * resources.displayMetrics.density).toInt()
        root.addView(imgJarvis, FrameLayout.LayoutParams(imgSize, imgSize, Gravity.CENTER))

        // 2. Thanh nút mờ gọn nhẹ góc trên (X thoát bên trái, ⚙ cài đặt bên phải)
        val topBar = RelativeLayout(this).apply {
            setPadding(32, 32, 32, 0)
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
            val size = (42 * resources.displayMetrics.density).toInt()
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

        // 3. Khung hiển thị chữ trạng thái & nhập liệu gọn ở dưới cùng
        val bottomBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 16, 36, 28)
        }

        log = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#99E0FFFF"))
            text = "Chạm vào hình để nói..."
        }
        val scroll = ScrollView(this).apply {
            addView(log)
            isVerticalScrollBarEnabled = false
        }
        val scrollHeight = (110 * resources.displayMetrics.density).toInt()
        bottomBox.addView(scroll, LinearLayout.LayoutParams(-1, scrollHeight))

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 12, 0, 0)
        }
        input = EditText(this).apply {
            hint = "Nhập câu hỏi..."
            setHintTextColor(Color.parseColor("#55FFFFFF"))
            setTextColor(Color.WHITE)
            textSize = 14f
            background = GradientDrawable().apply {
                cornerRadius = 40f
                setColor(Color.parseColor("#1AFFFFFF"))
                setStroke(1, Color.parseColor("#33FFFFFF"))
            }
            setPadding(32, 18, 32, 18)
        }
        val btnSend = TextView(this).apply {
            text = "Gửi"
            textSize = 14f
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(28, 18, 16, 18)
            setOnClickListener {
                val q = input.text.toString().trim()
                if (q.isNotEmpty() && !busy) { input.setText(""); ask(q) }
            }
        }
        val btnStop = TextView(this).apply {
            text = "■"
            textSize = 16f
            setTextColor(Color.parseColor("#FF5252"))
            setPadding(16, 18, 8, 18)
            setOnClickListener { stopVoice() }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        inputRow.addView(btnSend)
        inputRow.addView(btnStop)
        bottomBox.addView(inputRow)

        root.addView(bottomBox, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun setSpinning(on: Boolean) {
        if (on) {
            if (spinAnim == null) {
                spinAnim = ObjectAnimator.ofFloat(imgJarvis, View.ROTATION, 0f, 360f).apply {
                    duration = 8000
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                }
            }
            spinAnim?.start()
        } else {
            spinAnim?.cancel()
            imgJarvis.rotation = 0f
        }
    }

    private fun say(s: String) {
        log.append("\n$s\n")
        (log.parent as ScrollView).post { (log.parent as ScrollView).fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun settings() {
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
            }.setNegativeButton("Hủy", null).show()
    }

    private fun listen() {
        stopVoice()
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
        try { startActivityForResult(i, 1) } catch (e: Exception) { say("Máy chưa có dịch vụ nhận giọng nói.") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val q = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (req == 1 && q != null && !busy) ask(q)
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
        say("Bạn: $q")
        val done = try { command(q) } catch (e: Exception) { "Không làm được: ${e.message}" }
        if (done != null) { say("JARVIS: $done"); thread { speak(done) }; return }
        busy = true
        setSpinning(true)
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
                    say("JARVIS: $a")
                }
                speak(a)
            } catch (e: Exception) {
                runOnUiThread {
                    setSpinning(false)
                    say("Lỗi Groq: ${e.message}")
                }
            } finally { runOnUiThread { busy = false } }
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
                    setSpinning(true)
                    player = MediaPlayer().apply {
                        setDataSource(file.path)
                        prepare()
                        setOnCompletionListener { setSpinning(false) }
                        start()
                    }
                } catch (e: Exception) {
                    setSpinning(false)
                    say("Không phát được âm thanh.")
                }
            }
        } catch (e: Exception) {
            runOnUiThread {
                setSpinning(false)
                say("Lỗi giọng nói: ${e.message}")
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
        setSpinning(false)
    }

    override fun onDestroy() { stopVoice(); super.onDestroy() }
}
