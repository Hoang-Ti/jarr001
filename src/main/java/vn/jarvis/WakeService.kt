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
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlin.concurrent.thread
import kotlin.math.abs

class WakeService : Service() {

    @Volatile private var running = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val clapThreshold = 18000        // tăng từ 10000 để giảm độ nhạy (tối đa 32767)
    private val minGapMs = 180L
    private val maxGapMs = 950L
    @Volatile private var lastClapTime = 0L
    private var lastWakeTime = 0L
    @Volatile private var clapCount = 0
    private var lastClapTime = 0L
    private var lastWakeTime = 0L
    private var clapCount = 0
    @Volatile private var pauseListenUntil = 0L
    @Volatile private var musicGuard = false
    private val notifId = 1001
    private val channelId = "jarvis_wake_channel"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val delayMs = intent?.getLongExtra("start_delay_ms", 500L) ?: 500L
            musicGuard = intent?.getBooleanExtra("music_guard", false) ?: false
            pauseListenUntil = System.currentTimeMillis() + delayMs
            lastClapTime = 0L
            clapCount = 0
            startAsForeground(
    if (musicGuard) "Đang chờ gọi dậy (chống nhiễu nhạc)" else "Vỗ tay 2 cái để đánh thức"
)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        startListeningLoop()
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(channelId) == null) {
            val ch = NotificationChannel(
                channelId,
                "JARVIS Wake Listener",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Chờ vỗ tay hoặc búng tay 2 cái để đánh thức JARVIS"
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

        return builder
            .setContentTitle("JARVIS đang chờ lệnh")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPi)
            .setOngoing(true)
            .build()
    }

    private fun startAsForeground(text: String) {
        startForeground(notifId, buildNotification(text))
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(notifId, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:wake_lock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(10 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun safeSleep(ms: Long): Boolean {
        return try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }
    }

  private fun startListeningLoop() {
        if (running && worker?.isAlive == true) return
        running = true
        worker = thread(name = "JarvisWakeThread") {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                updateNotification("Lỗi cấu hình micro")
                running = false
                return@thread
            }
            val buf = ShortArray(minBuf / 2)

            // Chờ SpeechRecognizer ở MainActivity nhả hẳn micro
            if (!safeSleep(500L)) {
                running = false
                return@thread
            }

            var lastLockRenew = 0L
            val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager

            while (running) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    updateNotification("Thiếu quyền micro")
                    stopSelf()
                    break
                }

                acquireWakeLock()
                lastLockRenew = System.currentTimeMillis()

                var recorder: AudioRecord? = null
                var wokeUp = false

                try {
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2
                    )
                    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                        updateNotification("Micro đang bận, tự thử lại...")
                        if (!safeSleep(2000L)) break
                        continue
                    }

                    recorder.startRecording()
                    if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        updateNotification("Chưa ghi được âm, tự thử lại...")
                        if (!safeSleep(2000L)) break
                        continue
                    }

                    updateNotification(
                        if (musicGuard) "Đang phát nhạc — vỗ 3 cái mạnh để gọi" else "Vỗ tay 2 cái để đánh thức"
                    )
                    var readErrors = 0

                    while (running) {
                        val nowLoop = System.currentTimeMillis()
                        if (nowLoop - lastLockRenew > 5 * 60 * 1000L) {
                            acquireWakeLock()
                            lastLockRenew = nowLoop
                        }

                        val read = recorder.read(buf, 0, buf.size)
                        if (read < 0) {
                            readErrors++
                            if (readErrors >= 5) {
                                updateNotification("Micro bị ngắt, đang khởi động lại...")
                                break
                            }
                            if (!safeSleep(100L)) break
                            continue
                        }
                        if (read == 0) {
                            if (!safeSleep(30L)) break
                            continue
                        }
                        readErrors = 0

                        if (nowLoop < pauseListenUntil) continue
                        val musicPlaying = audioManager?.isMusicActive == true
                        val effThreshold = if (musicPlaying) maxOf(clapThreshold, 24000) else clapThreshold
                        val effRatio = if (musicPlaying) 4 else 3
                        val neededClaps = if (musicPlaying) 3 else 2

                        var peak = 0
                        var sumAbs = 0L
                        for (i in 0 until read) {
                            val v = abs(buf[i].toInt())
                            if (v > peak) peak = v
                            sumAbs += v
                        }
                        val avg = if (read > 0) sumAbs / read else 0L
                        val isSharpSound = peak >= effThreshold && (avg == 0L || peak >= avg * effRatio)

                        if (isSharpSound) {
                            val now = System.currentTimeMillis()
                            if (now - lastWakeTime <= 5000L) continue
                            val gap = now - lastClapTime
                            if (gap in minGapMs..maxGapMs) {
                                clapCount++
                                lastClapTime = now
                                if (clapCount >= neededClaps) {
                                    clapCount = 0
                                    lastClapTime = 0L
                                    lastWakeTime = now
                                    wokeUp = true
                                    break
                                }
                            } else if (gap > maxGapMs) {
                                clapCount = 1
                                lastClapTime = now
                            }
                        }
                    }
                } catch (_: Exception) {
                    updateNotification("Lỗi nghe nền, tự thử lại...")
                    if (!safeSleep(2000L)) break
                } finally {
                    try {
                        if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            recorder?.stop()
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        recorder?.release()
                    } catch (_: Exception) {
                    }
                }

                if (wokeUp && running) {
                    wakeMainActivity()
                    if (!safeSleep(2500L)) break
                } else if (running) {
                    if (!safeSleep(1500L)) break
                }
            }

            running = false
            releaseWakeLock()
        }
    }
    private fun wakeMainActivity() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra("woken_by_service", true)
            }
            startActivity(intent)
        } catch (_: Exception) {
            updateNotification("Không mở được màn hình, đang chờ thử lại...")
        }
    }

    override fun onDestroy() {
        running = false
        try {
            worker?.interrupt()
        } catch (_: Exception) {
        }
        worker = null
        releaseWakeLock()
        super.onDestroy()
    }
}
