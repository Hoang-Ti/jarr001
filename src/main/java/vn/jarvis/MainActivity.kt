package vn.jarvis

import android.app.*
import android.content.Intent
import android.hardware.camera2.*
import android.media.MediaPlayer
import android.os.Bundle
import android.provider.AlarmClock
import android.speech.RecognizerIntent
import android.widget.*
import org.json.*
import java.io.File
import java.net.*
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var log: TextView
    private lateinit var input: EditText
    private var player: MediaPlayer? = null
    private val history = mutableListOf<JSONObject>()
    private var busy = false
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
    private val fields = listOf(
        Triple("groq", "Khóa API Groq", ""),
        Triple("model", "Mô hình Groq", "openai/gpt-oss-120b"),
        Triple("lar", "Khóa API LaRouter", ""),
        Triple("voice", "Mã giọng nói (voice ID)", ""),
        Triple("tts", "Mô hình giọng: larouter-tts hoặc larouter-tts-hd", "larouter-tts"))

    private fun cfg(k: String) = prefs.getString(k, null)?.takeIf { it.isNotBlank() }
        ?: fields.first { it.first == k }.third

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setPadding(32, 32, 32, 32) }
        fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() }; root.addView(this) }
        button("⚙ Cài đặt") { settings() }
        log = TextView(this).apply { textSize = 17f; text = "JARVIS sẵn sàng.\n" }
        val scroll = ScrollView(this).apply { addView(log) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        input = EditText(this).apply { hint = "Nhập câu hỏi…" }
        root.addView(input)
        button("Gửi") { val q = input.text.toString().trim(); if (q.isNotEmpty() && !busy) { input.setText(""); ask(q) } }
        button("🎤 Nói") { listen() }
        button("■ Dừng đọc") { stopVoice() }
        setContentView(root)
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
            } catch (e: Exception) { runOnUiThread { say("Lỗi Groq: ${e.message}") } }
            finally { runOnUiThread { busy = false } }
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
                try { player = MediaPlayer().apply { setDataSource(file.path); prepare(); start() } }
                catch (e: Exception) { say("Không phát được âm thanh.") }
            }
        } catch (e: Exception) { runOnUiThread { say("Lỗi giọng nói: ${e.message}") } }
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

    private fun stopVoice() { player?.release(); player = null }
    override fun onDestroy() { stopVoice(); super.onDestroy() }
}
