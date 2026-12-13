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
import kotlin.random.Random

class MelonWatchdogService : Service() {

    companion object {
        const val EXTRA_MIN_DELAY_SEC = "extra_min_delay_sec"
        const val EXTRA_MAX_DELAY_SEC = "extra_max_delay_sec"
        const val EXTRA_INTERVAL_SEC = "extra_interval_sec"
        const val EXTRA_FALLBACK_X = "extra_fallback_x"
        const val EXTRA_FALLBACK_Y = "extra_fallback_y"

        private const val CHANNEL_ID = "melon_watchdog_channel"
        private const val NOTIF_ID = 1001
        private const val EWMA_PREFS = "watchdog_ewma_log"

        // EWMA 동적 간격 판정 파라미터 (고정 15분 제거)
        private const val EWMA_ALPHA = 0.30
        private const val EWMA_DROP_RATIO = 0.70       // 평소 이동평균 대비 70% 이하로 급감 시 격상
        private const val PREV_ACCEL_RATIO = 0.75      // 직전 간격 대비 25% 이상 단축 시 격상
        private const val MAX_VALID_ACCEL_MS = 60 * 60 * 1000L   // 60분 초과는 장주기 단축 오탐 방지
        private const val MAX_SESSION_GAP_MS = 6 * 60 * 60 * 1000L // 6시간 초과는 별도 세션으로 처리
        private const val MIN_VALID_GAP_MS = 10 * 1000L

        // 단계별 1칸 하향(Step-Down) 연속 정상 재생 시간
        private const val STEP_DOWN_L3_TO_L2_MS = 10 * 60 * 1000L // 10분
        private const val STEP_DOWN_L2_TO_L1_MS = 30 * 60 * 1000L // 30분
        private const val STEP_DOWN_L1_TO_L0_MS = 20 * 60 * 1000L // 20분

        private const val RECOVERY_VERIFY_DELAY_MS = 8000L
        private const val MAX_CONSECUTIVE_FAILURES = 3

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastStatusText: String = "대기 중"
            private set

        @Volatile
        var ewmaSummaryText: String = "학습 데이터 대기 중"
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var minDelaySec = 15
    private var maxDelaySec = 45
    private var intervalSec = 5
    private var fallbackX = 0
    private var fallbackY = 0

    // 4단계 적응형 상태 (0: 정상, 1: 경계, 2: 고위험 3~8분, 3: 서킷 브레이커)
    private var riskLevel = 0
    private var consecutiveFailures = 0
    private var stoppedSinceMs = 0L
    private var currentRandomTargetMs = 0L
    private var continuousPlayStartMs = 0L
    private var actionInProgress = false

    // 영구 저장되는 EWMA 로그 상태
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
            val gapMin = String.format("%.1f", newGapMs / 60000.0)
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
            val avgMin = String.format("%.1f", ewmaIntervalMs / 60000.0)
            val lastMin = if (prevIntervalMs > 0L) String.format("%.1f", prevIntervalMs / 60000.0) else "-"
            "평균 간격 ${avgMin}분 / 최근 간격 ${lastMin}분 (L$riskLevel)"
        } else {
            "학습 데이터 수집 중 (L$riskLevel)"
        }
    }

    private fun handleNormalPlaybackTick(now: Long) {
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
                    refreshEwmaSummary()
                    updateNotification(msg)
                    return
                }
                val remainMin = ((STEP_DOWN_L1_TO_L0_MS - playDurationMs) / 60000L).coerceAtLeast(1L)
                lastStatusText = "[L1 경계] 정상 재생 중 (약 ${remainMin}분 후 L0 복귀)"
            }
            else -> {
                lastStatusText = "[L0 정상] 재생 중"
            }
        }
    }

    private fun handleStoppedPlaybackTick(now: Long) {
        continuousPlayStartMs = 0L

        if (riskLevel >= 3) {
            lastStatusText = "[L3 서킷브레이커] 자동 중단됨 (수동 확인 필요)"
            return
        }

        if (stoppedSinceMs == 0L) {
            stoppedSinceMs = now
            evaluateStopIntervalWithEwma(now)

            val (minSec, maxSec) = getDelayRangeForLevel(riskLevel)
            val pickedSec = if (maxSec > minSec) {
                Random.nextInt(minSec, maxSec + 1)
            } else {
                minSec
            }
            currentRandomTargetMs = pickedSec * 1000L
            lastStatusText = "[L$riskLevel] 멈춤 감지 (랜덤 ${pickedSec}초 대기)"
        }

        val elapsed = now - stoppedSinceMs
        if (elapsed >= currentRandomTargetMs) {
            val acc = MelonAccessibilityService.instance
            if (acc == null) {
                lastStatusText = "[L$riskLevel] 접근성 권한 꺼짐"
                stoppedSinceMs = 0L
                currentRandomTargetMs = 0L
                return
            }

            actionInProgress = true
            lastStatusText = "[L$riskLevel] 복구 동작 실행 중..."
            acc.launchMelonAndClickBottomPlay(fallbackX, fallbackY) { resultMsg ->
                verifyRecoveryOutcome(resultMsg)
            }
        } else {
            val remainSec = ((currentRandomTargetMs - elapsed) / 1000L).coerceAtLeast(1L)
            lastStatusText = "[L$riskLevel] 멈춤 대기 중 (약 ${remainSec}초 후 실행)"
        }
    }

    /**
     * 고정 15분 대신 영구 타임스탬프 로그 기반 EWMA 평균 및 직전 간격 단축 추세 판정
     * (L1 이상 경계 상태에서 발생한 이상 간격은 EWMA 평균 학습에서 제외하여 기준선 오염 방지)
     */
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
                    val gapMin = String.format("%.1f", currentGapMs / 60000.0)
                    updateNotification("[L$riskLevel 격상] 멈춤 간격 급감 감지 (${gapMin}분)")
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
        val isCaptcha = resultMsg.contains("보안문자")
        val hasErrorWord = resultMsg.contains("실패") ||
            resultMsg.contains("오류") ||
            resultMsg.contains("찾지 못함")

        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val playingNow = audioManager.isMusicActive

            if (playingNow) {
                consecutiveFailures = 0
                continuousPlayStartMs = System.currentTimeMillis()
                if (isCaptcha && riskLevel < 2) {
                    riskLevel++
                    updateNotification("[L$riskLevel 격상] 보안문자 발생 후 복구됨")
                }
                lastStatusText = "[L$riskLevel] $resultMsg"
            } else {
                consecutiveFailures++
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES || riskLevel >= 2) {
                    riskLevel = 3
                    val breakerMsg = "[L3 서킷브레이커] 복구 실패 누적(${consecutiveFailures}회) → 자동 조작 중단"
                    lastStatusText = breakerMsg
                    updateNotification(breakerMsg)
                } else {
                    riskLevel = (riskLevel + 1).coerceAtMost(2)
                    val reason = if (hasErrorWord) resultMsg else "복구 후 미재생"
                    val warnMsg = "[L$riskLevel 격상] $reason (실패 ${consecutiveFailures}회)"
                    lastStatusText = warnMsg
                    updateNotification(warnMsg)
                }
            }

            refreshEwmaSummary()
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
            else -> Pair(180, 480) // L2: 균형형 3~8분 랜덤 지연
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        minDelaySec = (intent?.getIntExtra(EXTRA_MIN_DELAY_SEC, 15) ?: 15).coerceAtLeast(5)
        maxDelaySec = (intent?.getIntExtra(EXTRA_MAX_DELAY_SEC, 45) ?: 45).coerceAtLeast(minDelaySec)
        intervalSec = (intent?.getIntExtra(EXTRA_INTERVAL_SEC, 5) ?: 5).coerceAtLeast(2)
        fallbackX = (intent?.getIntExtra(EXTRA_FALLBACK_X, 0) ?: 0).coerceAtLeast(0)
        fallbackY = (intent?.getIntExtra(EXTRA_FALLBACK_Y, 0) ?: 0).coerceAtLeast(0)

        riskLevel = 0
        consecutiveFailures = 0
        stoppedSinceMs = 0L
        currentRandomTargetMs = 0L
        continuousPlayStartMs = 0L
        actionInProgress = false

        loadEwmaState()

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("[L0 정상] 감시 중 (${minDelaySec}~${maxDelaySec}초 랜덤)"))

        isRunning = true
        lastStatusText = "[L0 정상] 감시 시작 (${minDelaySec}~${maxDelaySec}초 랜덤)"

        handler.removeCallbacks(checkRunnable)
        handler.post(checkRunnable)

        return START_STICKY
    }

    override fun onDestroy() {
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
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(content: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification(content))
    }

    private fun buildNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Melon Watchdog v3.3 (적응형)")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }
}
