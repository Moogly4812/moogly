package com.melon.watchdog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class MelonWatchdogService : Service() {

    companion object {
        const val MODE_PLAYER = "player"
        const val MODE_MUSIC_WAVE = "music_wave"

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_MIN_DELAY_SEC = "extra_min_delay_sec"
        const val EXTRA_MAX_DELAY_SEC = "extra_max_delay_sec"
        const val EXTRA_INTERVAL_SEC = "extra_interval_sec"
        const val EXTRA_FALLBACK_X = "extra_fallback_x"
        const val EXTRA_FALLBACK_Y = "extra_fallback_y"

        const val PREFS_NAME = "watchdog_v4_prefs"
        const val KEY_GEMINI_API_KEY = "gemini_api_key"

        private const val CHANNEL_ID = "melon_watchdog_channel"
        private const val NOTIF_ID = 1001
        private const val EWMA_PREFS = "watchdog_ewma_log"
        private const val LOG_PREFS = "watchdog_runtime_logs"
        private const val MAX_LOG_LINES = 60

        // 곡 전환·버퍼링 오탐지 방지: 연속 2회 무음 확인 시에만 멈춤 판정
        private const val REQUIRED_CONSECUTIVE_SILENCE_TICKS = 2

        // EWMA 동적 간격 판정 파라미터
        private const val EWMA_ALPHA = 0.30
        private const val EWMA_DROP_RATIO = 0.70
        private const val PREV_ACCEL_RATIO = 0.75
        private const val MAX_VALID_ACCEL_MS = 60 * 60 * 1000L
        private const val MAX_SESSION_GAP_MS = 6 * 60 * 60 * 1000L
        private const val MIN_VALID_GAP_MS = 30 * 1000L

        // 단계별 1칸 하향(Step-Down) 연속 정상 재생 시간
        private const val STEP_DOWN_L3_TO_L2_MS = 10 * 60 * 1000L
        private const val STEP_DOWN_L2_TO_L1_MS = 30 * 60 * 1000L
        private const val STEP_DOWN_L1_TO_L0_MS = 20 * 60 * 1000L

        private const val RECOVERY_VERIFY_DELAY_MS = 8000L
        private const val MAX_CONSECUTIVE_FAILURES = 3

        private val logLock = Any()

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var activeMode: String = MODE_MUSIC_WAVE
            private set

        @Volatile
        var lastStatusText: String = "대기 중"
            private set

        @Volatile
        var ewmaSummaryText: String = "학습 데이터 대기 중"
            private set

        fun modeLabel(mode: String): String {
            return if (mode == MODE_MUSIC_WAVE) "뮤직웨이브" else "플레이어"
        }

        fun getGeminiApiKey(context: Context): String {
            val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return sp.getString(KEY_GEMINI_API_KEY, "").orEmpty().trim()
        }

        fun saveGeminiApiKey(context: Context, key: String) {
            val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            sp.edit().putString(KEY_GEMINI_API_KEY, key.trim()).apply()
        }

        fun resetEwma(context: Context) {
            val sp = context.applicationContext.getSharedPreferences(EWMA_PREFS, Context.MODE_PRIVATE)
            sp.edit().clear().apply()
            ewmaSummaryText = "학습 데이터 초기화됨 (L0)"
            appendLog(context, "EWMA 간격 학습 데이터 초기화 완료")
        }

        fun appendLog(context: Context, message: String) {
            synchronized(logLock) {
                val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val entry = "[$timeStr] $message"
                val sp = context.applicationContext.getSharedPreferences(LOG_PREFS, Context.MODE_PRIVATE)
                val existing = sp.getString("lines", "").orEmpty()
                val lines = existing.split("\n").filter { it.isNotBlank() }.toMutableList()
                lines.add(0, entry)
                while (lines.size > MAX_LOG_LINES) {
                    lines.removeAt(lines.lastIndex)
                }
                sp.edit().putString("lines", lines.joinToString("\n")).apply()
            }
        }

        fun getLogs(context: Context): String {
            synchronized(logLock) {
                val sp = context.applicationContext.getSharedPreferences(LOG_PREFS, Context.MODE_PRIVATE)
                val raw = sp.getString("lines", "").orEmpty()
                return if (raw.isBlank()) "기록된 로그가 없습니다." else raw
            }
        }

        fun clearLogs(context: Context) {
            synchronized(logLock) {
                val sp = context.applicationContext.getSharedPreferences(LOG_PREFS, Context.MODE_PRIVATE)
                sp.edit().remove("lines").apply()
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var currentMode = MODE_MUSIC_WAVE
    private var minDelaySec = 15
    private var maxDelaySec = 45
    private var intervalSec = 10
    private var fallbackX = 0
    private var fallbackY = 0

    private var riskLevel = 0
    private var consecutiveFailures = 0
    private var consecutiveSilentTicks = 0
    private var stoppedSinceMs = 0L
    private var currentRandomTargetMs = 0L
    private var continuousPlayStartMs = 0L
    private var actionInProgress = false

    private var lastStopTimestampMs = 0L
    private var prevIntervalMs = 0L
    private var ewmaIntervalMs = 0L

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return

            if (!actionInProgress) {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val now = System.currentTimeMillis()

                if (audioManager.isMusicActive) {
                    handleNormalPlaybackTick(now)
                } else {
                    handleStoppedPlaybackTick(now)
                }
            }

            val jitterMs = Random.nextLong(0L, 1200L)
            handler.postDelayed(this, intervalSec * 1000L + jitterMs)
        }
    }

    private fun loadEwmaState() {
        val sp = getSharedPreferences(EWMA_PREFS, Context.MODE_PRIVATE)
        lastStopTimestampMs = sp.getLong("last_stop_ms", 0L)
        prevIntervalMs = sp.getLong("prev_interval_ms", 0L)
        ewmaIntervalMs = sp.getLong("ewma_interval_ms", 0L)
        refreshEwmaSummary()
    }

    private fun saveEwmaState(newGapMs: Long?) {
        val sp = getSharedPreferences(EWMA_PREFS, Context.MODE_PRIVATE)
        val history = sp.getString("gap_history_min", "").orEmpty()
        val updatedHistory = if (newGapMs != null) {
            val gapMin = String.format(Locale.US, "%.1f", newGapMs / 60000.0)
            val list = history.split(",").filter { it.isNotBlank() }.toMutableList()
            list.add(gapMin)
            while (list.size > 20) list.removeAt(0)
            list.joinToString(",")
        } else {
            history
        }

        sp.edit()
            .putLong("last_stop_ms", lastStopTimestampMs)
            .putLong("prev_interval_ms", prevIntervalMs)
            .putLong("ewma_interval_ms", ewmaIntervalMs)
            .putString("gap_history_min", updatedHistory)
            .apply()

        refreshEwmaSummary()
    }

    private fun refreshEwmaSummary() {
        ewmaSummaryText = if (ewmaIntervalMs > 0L) {
            val avgMin = String.format(Locale.US, "%.1f", ewmaIntervalMs / 60000.0)
            val lastMin = if (prevIntervalMs > 0L) String.format(Locale.US, "%.1f", prevIntervalMs / 60000.0) else "-"
            "평균 간격 ${avgMin}분 / 최근 간격 ${lastMin}분 (L$riskLevel)"
        } else {
            "학습 데이터 수집 중 (L$riskLevel)"
        }
    }

    private fun handleNormalPlaybackTick(now: Long) {
        consecutiveSilentTicks = 0
        stoppedSinceMs = 0L
        currentRandomTargetMs = 0L

        if (continuousPlayStartMs == 0L) {
            continuousPlayStartMs = now
        }

        val playDurationMs = now - continuousPlayStartMs

        when (riskLevel) {
            3 -> {
                if (playDurationMs >= STEP_DOWN_L3_TO_L2_MS) {
                    riskLevel = 2
                    consecutiveFailures = 0
                    continuousPlayStartMs = now
                    val msg = "[L2 하향] 10분 수동 재생 확인 → 서킷 브레이커 해제"
                    lastStatusText = msg
                    appendLog(this, msg)
                    refreshEwmaSummary()
                    updateNotification(msg)
                    return
                }
                val remainMin = ((STEP_DOWN_L3_TO_L2_MS - playDurationMs) / 60000L).coerceAtLeast(1L)
                lastStatusText = "[L3 서킷브레이커] 정상 재생 감지 (약 ${remainMin}분 후 L2 하향)"
            }
            2 -> {
                if (playDurationMs >= STEP_DOWN_L2_TO_L1_MS) {
                    riskLevel = 1
                    continuousPlayStartMs = now
                    val msg = "[L1 하향] 30분 무중단 재생 → 경계 단계 완화"
                    lastStatusText = msg
                    appendLog(this, msg)
                    refreshEwmaSummary()
                    updateNotification(msg)
                    return
                }
                val remainMin = ((STEP_DOWN_L2_TO_L1_MS - playDurationMs) / 60000L).coerceAtLeast(1L)
                lastStatusText = "[L2 고위험] 정상 재생 중 (약 ${remainMin}분 후 L1 하향)"
            }
            1 -> {
                if (playDurationMs >= STEP_DOWN_L1_TO_L0_MS) {
                    riskLevel = 0
                    continuousPlayStartMs = now
                    val msg = "[L0 정상 복귀] 20분 무중단 재생 → 기본 지연 복원"
                    lastStatusText = msg
                    appendLog(this, msg)
                    refreshEwmaSummary()
                    updateNotification(msg)
                    return
                }
                val remainMin = ((STEP_DOWN_L1_TO_L0_MS - playDurationMs) / 60000L).coerceAtLeast(1L)
                lastStatusText = "[L1 경계] 정상 재생 중 (약 ${remainMin}분 후 L0 복귀)"
            }
            else -> {
                lastStatusText = "[L0 정상 · ${modeLabel(currentMode)}] 재생 중"
            }
        }
    }

    private fun handleStoppedPlaybackTick(now: Long) {
        if (riskLevel >= 3) {
            lastStatusText = "[L3 서킷브레이커] 자동 중단됨 (수동 확인 필요)"
            return
        }

        if (stoppedSinceMs == 0L) {
            consecutiveSilentTicks++
            if (consecutiveSilentTicks < REQUIRED_CONSECUTIVE_SILENCE_TICKS) {
                lastStatusText = "[L$riskLevel · ${modeLabel(currentMode)}] 무음 확인 중 (${consecutiveSilentTicks}/${REQUIRED_CONSECUTIVE_SILENCE_TICKS})"
                return
            }

            continuousPlayStartMs = 0L
            stoppedSinceMs = now
            evaluateStopIntervalWithEwma(now)

            val (minSec, maxSec) = getDelayRangeForLevel(riskLevel)
            val pickedSec = if (maxSec > minSec) {
                Random.nextInt(minSec, maxSec + 1)
            } else {
                minSec
            }
            currentRandomTargetMs = pickedSec * 1000L
            val detectMsg = "[L$riskLevel · ${modeLabel(currentMode)}] 멈춤 확정 (랜덤 ${pickedSec}초 대기)"
            lastStatusText = detectMsg
            appendLog(this, detectMsg)
        }

        val elapsed = now - stoppedSinceMs
        if (elapsed >= currentRandomTargetMs) {
            val acc = MelonAccessibilityService.instance
            if (acc == null) {
                lastStatusText = "[L$riskLevel] 접근성 권한 꺼짐"
                appendLog(this, "복구 중단: 접근성 권한 미허용")
                consecutiveSilentTicks = 0
                stoppedSinceMs = 0L
                currentRandomTargetMs = 0L
                return
            }

            actionInProgress = true
            lastStatusText = "[L$riskLevel · ${modeLabel(currentMode)}] 복구 동작 실행 중..."
            acc.launchMelonAndClickBottomPlay(currentMode, fallbackX, fallbackY) { resultMsg ->
                verifyRecoveryOutcome(resultMsg)
            }
        } else {
            val remainSec = ((currentRandomTargetMs - elapsed) / 1000L).coerceAtLeast(1L)
            lastStatusText = "[L$riskLevel · ${modeLabel(currentMode)}] 대기 중 (약 ${remainSec}초 후 실행)"
        }
    }

    private fun evaluateStopIntervalWithEwma(now: Long) {
        var recordedGap: Long? = null

        if (lastStopTimestampMs > 0L) {
            val currentGapMs = now - lastStopTimestampMs
            if (currentGapMs in MIN_VALID_GAP_MS..MAX_SESSION_GAP_MS) {
                recordedGap = currentGapMs

                val droppedBelowEwma = ewmaIntervalMs > 0L &&
                    currentGapMs <= (ewmaIntervalMs * EWMA_DROP_RATIO).toLong()

                val acceleratedVsPrev = prevIntervalMs > 0L &&
                    currentGapMs <= (prevIntervalMs * PREV_ACCEL_RATIO).toLong() &&
                    currentGapMs <= MAX_VALID_ACCEL_MS

                val isAnomaly = droppedBelowEwma || acceleratedVsPrev

                if (isAnomaly && riskLevel < 2) {
                    riskLevel++
                    val gapMin = String.format(Locale.US, "%.1f", currentGapMs / 60000.0)
                    val msg = "[L$riskLevel 격상] 멈춤 간격 급감 감지 (${gapMin}분)"
                    appendLog(this, msg)
                    updateNotification(msg)
                } else if (riskLevel == 0 && !isAnomaly) {
                    ewmaIntervalMs = if (ewmaIntervalMs == 0L) {
                        currentGapMs
                    } else {
                        (EWMA_ALPHA * currentGapMs + (1.0 - EWMA_ALPHA) * ewmaIntervalMs).toLong()
                    }
                }

                prevIntervalMs = currentGapMs
            }
        }

        lastStopTimestampMs = now
        saveEwmaState(recordedGap)
    }

    private fun verifyRecoveryOutcome(resultMsg: String) {
        val isCaptcha = resultMsg.contains("보안문자") || resultMsg.contains("Gemini")
        val hasErrorWord = resultMsg.contains("실패") ||
            resultMsg.contains("오류") ||
            resultMsg.contains("보류") ||
            resultMsg.contains("찾지 못함") ||
            resultMsg.contains("미탐색")

        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val playingNow = audioManager.isMusicActive

            if (playingNow) {
                consecutiveFailures = 0
                continuousPlayStartMs = System.currentTimeMillis()
                if (isCaptcha && riskLevel < 2) {
                    riskLevel++
                    val upMsg = "[L$riskLevel 격상] 보안문자 발생 후 복구됨"
                    appendLog(this, upMsg)
                    updateNotification(upMsg)
                }
                val okMsg = "[L$riskLevel] $resultMsg"
                lastStatusText = okMsg
                appendLog(this, okMsg)
            } else {
                // 실패 세부 원인을 로그에 먼저 기록
                appendLog(this, "[복구 미완료] $resultMsg")
                consecutiveFailures++
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES || riskLevel >= 2) {
                    riskLevel = 3
                    val breakerMsg = "[L3 서킷브레이커] 복구 실패 누적(${consecutiveFailures}회) → 자동 조작 중단"
                    lastStatusText = breakerMsg
                    appendLog(this, breakerMsg)
                    updateNotification(breakerMsg)
                } else {
                    riskLevel = (riskLevel + 1).coerceAtMost(2)
                    val reason = if (hasErrorWord) resultMsg else "복구 후 미재생"
                    val warnMsg = "[L$riskLevel 격상] $reason (실패 ${consecutiveFailures}회)"
                    lastStatusText = warnMsg
                    appendLog(this, warnMsg)
                    updateNotification(warnMsg)
                }
            }

            refreshEwmaSummary()
            consecutiveSilentTicks = 0
            stoppedSinceMs = 0L
            currentRandomTargetMs = 0L
            actionInProgress = false
        }, RECOVERY_VERIFY_DELAY_MS)
    }

    private fun getDelayRangeForLevel(level: Int): Pair<Int, Int> {
        return when (level) {
            0 -> Pair(minDelaySec, maxDelaySec)
            1 -> {
                val l1Min = maxOf(minDelaySec * 2, 60)
                val l1Max = maxOf(maxDelaySec * 3, 180).coerceAtLeast(l1Min)
                Pair(l1Min, l1Max)
            }
            else -> Pair(180, 480)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        currentMode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_MUSIC_WAVE
        minDelaySec = (intent?.getIntExtra(EXTRA_MIN_DELAY_SEC, 15) ?: 15).coerceAtLeast(5)
        maxDelaySec = (intent?.getIntExtra(EXTRA_MAX_DELAY_SEC, 45) ?: 45).coerceAtLeast(minDelaySec)
        intervalSec = (intent?.getIntExtra(EXTRA_INTERVAL_SEC, 10) ?: 10).coerceAtLeast(2)
        fallbackX = (intent?.getIntExtra(EXTRA_FALLBACK_X, 0) ?: 0).coerceAtLeast(0)
        fallbackY = (intent?.getIntExtra(EXTRA_FALLBACK_Y, 0) ?: 0).coerceAtLeast(0)

        activeMode = currentMode
        riskLevel = 0
        consecutiveFailures = 0
        consecutiveSilentTicks = 0
        stoppedSinceMs = 0L
        currentRandomTargetMs = 0L
        continuousPlayStartMs = 0L
        actionInProgress = false

        loadEwmaState()

        val startMsg = "[${modeLabel(currentMode)}] 감시 시작 (${minDelaySec}~${maxDelaySec}초, 주기 ${intervalSec}초, 2회 연속 무음 판정)"
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification(startMsg))

        isRunning = true
        lastStatusText = startMsg
        appendLog(this, startMsg)

        handler.removeCallbacks(checkRunnable)
        handler.post(checkRunnable)

        return START_STICKY
    }

    override fun onDestroy() {
        if (isRunning) {
            appendLog(this, "[${modeLabel(currentMode)}] 감시 중지")
        }
        isRunning = false
        lastStatusText = "중지됨"
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Melon Watchdog 상태",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(content: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(content))
    }

    private fun buildNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Melon Watchdog v4.1")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }
}
