package vn.jarvis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import kotlin.concurrent.thread
import kotlin.math.abs

class WakeService : Service() {

    @Volatile private var running = false
    private var worker: Thread? = null

    // Ngưỡng lọc 2 tầng (chỉnh nhẹ nếu máy nhạy quá hoặc điếc quá)
    private val clapThreshold = 11500        // biên độ đỉnh tiếng vỗ tay/búng tay
    private val minGapMs = 180L              // khoảng cách tối thiểu giữa 2 tiếng vỗ
    private val maxGapMs = 950L              // khoảng cách tối đa giữa 2 tiếng vỗ
    private var lastClapTime = 0L
    private var lastWakeTime = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        startListeningLoop()
        return START_STICKY
    }

    private fun startAsForeground() {
        val channelId = "jarvis_wake_channel"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "JARVIS Wake Listener",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Chờ vỗ tay 2 cái để đánh thức JARVIS"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }

        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = builder
            .setContentTitle("JARVIS đang chờ lệnh")
            .setContentText("Vỗ tay 2 cái để đánh thức")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPi)
            .setOngoing(true)
            .build()

        startForeground(1001, notif)
    }

    private fun startListeningLoop() {
        if (running) return
        running = true
        worker = thread(name = "JarvisWakeThread") {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@thread
            val buf = ShortArray(minBuf / 2)

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) return@thread
                recorder.startRecording()

                while (running) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read <= 0) continue

                    // Tầng 1: chỉ tính đỉnh biên độ (RMS nhẹ), bỏ qua khi phòng yên tĩnh
                    var peak = 0
                    for (i in 0 until read) {
                        val v = abs(buf[i].toInt())
                        if (v > peak) peak = v
                    }

                    // Tầng 2: kiểm tra nhịp 2 tiếng vỗ tay liên tiếp
                    if (peak >= clapThreshold) {
                        val now = System.currentTimeMillis()
                        val gap = now - lastClapTime
                        if (gap in minGapMs..maxGapMs && now - lastWakeTime > 4000L) {
                            lastWakeTime = now
                            lastClapTime = 0L
                            wakeMainActivity()
                            break
                        } else if (gap > maxGapMs) {
                            lastClapTime = now
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                running = false
                try {
                    recorder?.stop()
                    recorder?.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun wakeMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("woken_by_service", true)
        }
        startActivity(intent)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        try {
            worker?.interrupt()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
