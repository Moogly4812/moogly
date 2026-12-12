package com.melon.watchdog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat

class MelonWatchdogService : Service() {

    companion object {
        const val EXTRA_DELAY_SEC = "extra_delay_sec"
        const val EXTRA_INTERVAL_SEC = "extra_interval_sec"
        const val EXTRA_FALLBACK_X = "extra_fallback_x"
        const val EXTRA_FALLBACK_Y = "extra_fallback_y"
        private const val CHANNEL_ID = "melon_watchdog_v2_channel"
        private const val NOTIF_ID = 2001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastStatusText: String = "대기 중"
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var delayMs: Long = 30_000L
    private var intervalMs: Long = 5_000L
    private var fallbackX: Int = 0
    private var fallbackY: Int = 0

    private var stoppedSinceMs: Long? = null

    private val checkRunnable = object : Runnable {
        override fun run() {
            checkAudioAndRecover()
            handler.postDelayed(this, intervalMs)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val delaySec = intent?.getIntExtra(EXTRA_DELAY_SEC, 30)?.coerceAtLeast(5) ?: 30
        val intervalSec = intent?.getIntExtra(EXTRA_INTERVAL_SEC, 5)?.coerceAtLeast(2) ?: 5
        fallbackX = intent?.getIntExtra(EXTRA_FALLBACK_X, 0) ?: 0
        fallbackY = intent?.getIntExtra(EXTRA_FALLBACK_Y, 0) ?: 0

        delayMs = delaySec * 1000L
        intervalMs = intervalSec * 1000L

        createNotificationChannel()
        val initMsg = "감시 시작 (대기 ${delaySec}초 / 주기 ${intervalSec}초)"
        lastStatusText = initMsg
        val notif = buildNotification(initMsg)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        isRunning = true
        stoppedSinceMs = null
        handler.removeCallbacks(checkRunnable)
        handler.post(checkRunnable)
        return START_STICKY
    }

    private fun checkAudioAndRecover() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audioManager.isMusicActive) {
            stoppedSinceMs = null
            updateNotification("음악 정상 재생 중")
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (stoppedSinceMs == null) {
            stoppedSinceMs = now
        }

        val elapsedSec = (now - stoppedSinceMs!!) / 1000L
        val targetSec = delayMs / 1000L
        updateNotification("재생 멈춤 감지 (${elapsedSec}초 / 목표 ${targetSec}초)")

        if (now - stoppedSinceMs!! >= delayMs) {
            val accService = MelonAccessibilityService.instance
            if (accService == null) {
                updateNotification("오류: 접근성 서비스가 꺼져 있습니다.")
            } else {
                updateNotification("멜론 실행 및 하단 재생 버튼 클릭 시도 중...")
                accService.launchMelonAndClickBottomPlay(fallbackX, fallbackY) { resultMsg ->
                    updateNotification(resultMsg)
                }
            }
            // 연속 실행 방지용 타이머 초기화
            stoppedSinceMs = SystemClock.elapsedRealtime()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Melon Watchdog v2",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Melon Watchdog v2")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        lastStatusText = text
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS 미허용 시 무시
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        isRunning = false
        lastStatusText = "중지됨"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
