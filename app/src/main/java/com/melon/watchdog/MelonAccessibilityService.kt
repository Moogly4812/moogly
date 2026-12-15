package com.melon.watchdog

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

class MelonAccessibilityService : AccessibilityService() {

    companion object {
        private const val MELON_PKG = "com.iloen.melon"
        private const val MAX_NODES = 1500
        private const val MAX_SCAN_MS = 250L
        private const val MAX_BUTTON_TEXT_LEN = 12
        private const val GEMINI_MODEL = "gemini-3.5-flash-lite"
        private const val MAX_POST_POPUP_POLL_ATTEMPTS = 4

        private val CAPTCHA_KEYWORDS = listOf(
            "보안문자",
            "자동입력",
            "기계적인",
            "인증문자",
            "문자입력",
            "캡차",
            "captcha",
            "로봇여부",
            "활성화상태확인"
        )

        private val STRICT_CAPTCHA_KEYWORDS = listOf(
            "보안문자",
            "자동입력",
            "인증문자",
            "문자입력",
            "캡차",
            "captcha",
            "활성화상태확인"
        )

        private val MECHANICAL_WARNING_KEYWORDS = listOf(
            "기계적인",
            "스트리밍패턴",
            "비정상적인"
        )

        private val POPUP_CONTEXT_KEYWORDS = listOf(
            "계속들으시겠",
            "듣고계신",
            "계속듣고",
            "계속재생",
            "재생하시겠",
            "청취하고계신",
            "장시간",
            "재생이중단",
            "기계적인",
            "스트리밍패턴",
            "비정상적인"
        )

        private val CONFIRM_EXACT_LABELS = setOf(
            "확인",
            "예",
            "네",
            "계속",
            "인증",
            "제출",
            "ok"
        )

        private val CONFIRM_PARTIAL_LABELS = listOf(
            "계속듣",
            "계속재생",
            "계속하",
            "듣고있",
            "입력완료",
            "인증하기",
            "확인"
        )

        private val CAPTCHA_SUBMIT_EXACT = setOf(
            "입력완료",
            "인증하기",
            "인증완료",
            "인증",
            "제출",
            "확인",
            "ok"
        )

        private val EXCLUDE_BUTTON_KEYWORDS = listOf(
            "취소",
            "아니",
            "종료",
            "닫기",
            "중지",
            "나가기",
            "거절",
            "안함",
            "그만",
            "새로고침",
            "음성",
            "활성화상태"
        )

        @Volatile
        var instance: MelonAccessibilityService? = null
            private set
    }

    private data class CaptchaTarget(
        val editNode: AccessibilityNodeInfo?,
        val imageRect: Rect?,
        val confirmNode: AccessibilityNodeInfo?
    )

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun randomDelay(minMs: Long, maxMs: Long): Long {
        return Random.nextLong(minMs, maxMs + 1)
    }

    fun launchMelonAndClickBottomPlay(
        mode: String,
        fallbackX: Int,
        fallbackY: Int,
        onResult: (String) -> Unit
    ) {
        val launchIntent = packageManager.getLaunchIntentForPackage(MELON_PKG)
        if (launchIntent == null) {
            onResult("오류: 멜론 앱(com.iloen.melon)을 찾을 수 없습니다.")
            return
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            startActivity(launchIntent)
        } catch (_: Exception) {
            onResult("오류: 멜론 실행 실패 (다른 앱 위에 표시 권한 확인)")
            return
        }

        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audioManager.isMusicActive) {
                onResult("이미 재생 중이므로 동작 생략")
                return@postDelayed
            }

            // 1순위: 입력란까지 열린 보안문자 화면이면 바로 AI 인식 및 입력 실행
            val captcha = findCaptchaTarget()
            if (captcha != null && captcha.editNode != null) {
                handleCaptchaWithVision(mode, captcha, fallbackX, fallbackY, onResult)
                return@postDelayed
            }

            // 2순위: 사전 경고 팝업("기계적인 스트리밍...") 또는 계속 듣기 안내 팝업의 '확인' 클릭
            val wasMechanicalWarning = hasMechanicalWarningOnScreen()
            val popupClicked = dismissStillListeningPopupIfPresent() ||
                (captcha?.confirmNode != null && clickNodeHumanLike(captcha.confirmNode))

            if (popupClicked) {
                waitForPostPopupTransition(
                    mode = mode,
                    fallbackX = fallbackX,
                    fallbackY = fallbackY,
                    wasMechanicalWarning = wasMechanicalWarning,
                    attempt = 1,
                    maxAttempts = MAX_POST_POPUP_POLL_ATTEMPTS,
                    onResult = onResult
                )
            } else if (captcha != null) {
                onResult("보안문자 화면 감지됨, 입력란 미탐색 (웹뷰/구조 확인 필요)")
            } else {
                // 3순위: 선택된 탭 모드에 맞춰 재생 복구
                resumeBySelectedMode(mode, fallbackX, fallbackY, "", onResult)
            }
        }, randomDelay(2800L, 4800L))
    }

    /**
     * 안내 팝업 '확인' 클릭 후 최대 4회(약 6~7초) 동안 화면 전환을 추적:
     * - 자동 재생되면 즉시 완료
     * - 보안문자 입력란이 늦게 뜨면 포착 즉시 Gemini 인식 실행
     * - 끝까지 보안문자 입력란이 안 뜨면(단순 안내 팝업) 바로 재생 복구 실행
     */
    private fun waitForPostPopupTransition(
        mode: String,
        fallbackX: Int,
        fallbackY: Int,
        wasMechanicalWarning: Boolean,
        attempt: Int,
        maxAttempts: Int,
        onResult: (String) -> Unit
    ) {
        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audioManager.isMusicActive) {
                val msg = if (wasMechanicalWarning) {
                    "기계적 스트리밍 안내 '확인' 후 자동 재생 복구 완료"
                } else {
                    "팝업 '확인' 클릭 후 자동 재생 복구 완료"
                }
                onResult(msg)
                return@postDelayed
            }

            val nextCaptcha = findCaptchaTarget()
            if (nextCaptcha != null && nextCaptcha.editNode != null) {
                handleCaptchaWithVision(mode, nextCaptcha, fallbackX, fallbackY, onResult)
                return@postDelayed
            }

            if (attempt < maxAttempts) {
                waitForPostPopupTransition(
                    mode = mode,
                    fallbackX = fallbackX,
                    fallbackY = fallbackY,
                    wasMechanicalWarning = wasMechanicalWarning,
                    attempt = attempt + 1,
                    maxAttempts = maxAttempts,
                    onResult = onResult
                )
                return@postDelayed
            }

            // 최대 대기 후에도 보안문자 입력란이 없는 경우 판별
            if (nextCaptcha != null && (nextCaptcha.imageRect != null || hasStrictCaptchaScreenOnScreen())) {
                onResult("보안문자 화면 감지됨, 입력란 미탐색 (웹뷰/구조 확인 필요)")
            } else {
                val prefix = if (wasMechanicalWarning) {
                    "기계적 스트리밍 안내 '확인' 후(인증창 없음) "
                } else {
                    "팝업 '확인' 후 "
                }
                resumeBySelectedMode(mode, fallbackX, fallbackY, prefix, onResult)
            }
        }, randomDelay(1400L, 1800L))
    }

    private fun hasMechanicalWarningOnScreen(): Boolean {
        return screenContainsAnyKeyword(MECHANICAL_WARNING_KEYWORDS)
    }

    private fun hasStrictCaptchaScreenOnScreen(): Boolean {
        return screenContainsAnyKeyword(STRICT_CAPTCHA_KEYWORDS)
    }

    private fun screenContainsAnyKeyword(keywords: List<String>): Boolean {
        for (root in getMelonRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val startMs = SystemClock.elapsedRealtime()
            var visited = 0

            while (queue.isNotEmpty() && visited < MAX_NODES) {
                if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
                val node = queue.removeFirst()
                visited++

                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                if (rawText.isNotEmpty() || rawDesc.isNotEmpty()) {
                    val norm = normalizeText("$rawText $rawDesc")
                    if (keywords.any { norm.contains(it) }) {
                        return true
                    }
                }

                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return false
    }

    private fun resumeBySelectedMode(
        mode: String,
        fallbackX: Int,
        fallbackY: Int,
        prefix: String,
        onResult: (String) -> Unit
    ) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audioManager.isMusicActive) {
            onResult("${prefix}이미 재생 중이므로 버튼 클릭 생략")
            return
        }

        if (mode == MelonWatchdogService.MODE_MUSIC_WAVE) {
            resumeMusicWave(fallbackX, fallbackY, prefix, onResult)
        } else {
            resumeLegacyMusicPlayer(fallbackX, fallbackY, prefix, onResult)
        }
    }

    private fun resumeLegacyMusicPlayer(
        fallbackX: Int,
        fallbackY: Int,
        prefix: String,
        onResult: (String) -> Unit
    ) {
        val root = rootInActiveWindow
        val screenHeight = resources.displayMetrics.heightPixels

        if (root != null) {
            val playNode = findLegacyBottomPlayButton(root, screenHeight)
            if (playNode != null && clickNodeHumanLike(playNode)) {
                onResult("${prefix}[플레이어] 하단 '재생' 버튼 랜덤 터치 완료")
                return
            }
        }

        if (fallbackX > 0 && fallbackY > 0) {
            val jx = (fallbackX + Random.nextInt(-6, 7)).coerceAtLeast(1).toFloat()
            val jy = (fallbackY + Random.nextInt(-6, 7)).coerceAtLeast(1).toFloat()
            tapCoordinatesHumanLike(jx, jy)
            onResult("${prefix}[플레이어] 보조 좌표(${jx.toInt()}, ${jy.toInt()}) 랜덤 터치 완료")
        } else {
            onResult("${prefix}[플레이어] 하단 재생 버튼을 찾지 못함")
        }
    }

    private fun resumeMusicWave(
        fallbackX: Int,
        fallbackY: Int,
        prefix: String,
        onResult: (String) -> Unit
    ) {
        sendMediaPlayKey()
        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audioManager.isMusicActive) {
                onResult("${prefix}[뮤직웨이브] 미디어 키로 재생 복구 완료")
                return@postDelayed
            }

            val root = rootInActiveWindow
            val dm = resources.displayMetrics

            if (root != null) {
                val wavePlayNode = findMusicWavePlayButton(root, dm.widthPixels, dm.heightPixels)
                if (wavePlayNode != null && clickNodeHumanLike(wavePlayNode)) {
                    onResult("${prefix}[뮤직웨이브] 중앙 재생 아이콘 자동 터치 완료")
                    return@postDelayed
                }
            }

            if (fallbackX > 0 && fallbackY > 0) {
                val jx = (fallbackX + Random.nextInt(-6, 7)).coerceAtLeast(1).toFloat()
                val jy = (fallbackY + Random.nextInt(-6, 7)).coerceAtLeast(1).toFloat()
                tapCoordinatesHumanLike(jx, jy)
                onResult("${prefix}[뮤직웨이브] 보조 좌표(${jx.toInt()}, ${jy.toInt()}) 랜덤 터치 완료")
            } else {
                val autoX = (dm.widthPixels * 0.50f + Random.nextInt(-6, 7)).coerceAtLeast(1f)
                val autoY = (dm.heightPixels * 0.52f + Random.nextInt(-6, 7)).coerceAtLeast(1f)
                tapCoordinatesHumanLike(autoX, autoY)
                onResult("${prefix}[뮤직웨이브] 중앙 비율(50%, 52%) 무좌표 자동 터치 완료")
            }
        }, randomDelay(1400L, 2100L))
    }

    private fun sendMediaPlayKey() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            val up = KeyEvent(now, now + randomDelay(40L, 95L), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
        } catch (_: Exception) {
        }
    }

    private fun findLegacyBottomPlayButton(
        root: AccessibilityNodeInfo,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val startMs = SystemClock.elapsedRealtime()
        var visited = 0
        val minBottomY = (screenHeight * 0.72f).toInt()

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
            val node = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val combined = "$desc $text".trim()

            if (combined.isNotEmpty()) {
                val lower = combined.lowercase()
                val isPlayLabel = (combined.contains("재생") || lower == "play") &&
                    !combined.contains("일시정지") &&
                    !combined.contains("정지") &&
                    !lower.contains("pause") &&
                    !combined.contains("목록") &&
                    !combined.contains("리스트") &&
                    !combined.contains("바") &&
                    !combined.contains("선곡")

                if (isPlayLabel && hasClickableAncestor(node, 3)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.bottom >= minBottomY) {
                        return node
                    }
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findMusicWavePlayButton(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val startMs = SystemClock.elapsedRealtime()
        var visited = 0
        val centerMinX = (screenWidth * 0.35f).toInt()
        val centerMaxX = (screenWidth * 0.65f).toInt()
        val centerMinY = (screenHeight * 0.38f).toInt()
        val centerMaxY = (screenHeight * 0.62f).toInt()

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
            val node = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val cls = node.className?.toString().orEmpty()
            val combined = "$desc $text".trim()
            val lower = combined.lowercase()

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.isEmpty) {
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
                continue
            }

            val clickable = hasClickableAncestor(node, 3)

            val isWavePlayLabel = combined.isNotEmpty() &&
                (combined.contains("뮤직웨이브 재생") || combined.contains("재생") || lower == "play") &&
                !combined.contains("일시정지") &&
                !combined.contains("정지") &&
                !lower.contains("pause") &&
                !combined.contains("목록") &&
                !combined.contains("리스트")

            val isCenterWaveIcon = clickable &&
                (cls.contains("Image") || cls.contains("Button")) &&
                rect.centerX() in centerMinX..centerMaxX &&
                rect.centerY() in centerMinY..centerMaxY &&
                rect.width() in 40..450 &&
                rect.height() in 40..450

            val score = when {
                isWavePlayLabel && clickable && combined.contains("뮤직웨이브 재생") -> 100
                isCenterWaveIcon -> 90
                isWavePlayLabel && clickable -> 80
                else -> 0
            }

            if (score > bestScore) {
                bestScore = score
                bestNode = node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return bestNode
    }

    private fun getMelonRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        try {
            for (window in windows.asReversed()) {
                val r = window.root ?: continue
                if (r.packageName?.toString() == MELON_PKG && roots.none { it == r }) {
                    roots.add(r)
                }
            }
        } catch (_: Exception) {
        }
        return roots
    }

    private fun findCaptchaTarget(): CaptchaTarget? {
        for (root in getMelonRoots()) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)

            val startMs = SystemClock.elapsedRealtime()
            var visited = 0
            var hasCaptchaContext = false
            var primaryEditNode: AccessibilityNodeInfo? = null
            var fallbackEditNode: AccessibilityNodeInfo? = null
            val submitCandidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
            val imageRects = mutableListOf<Rect>()

            while (queue.isNotEmpty() && visited < MAX_NODES) {
                if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
                val node = queue.removeFirst()
                visited++

                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val rawHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.trim().orEmpty()
                } else {
                    ""
                }
                val cls = node.className?.toString().orEmpty()
                val combinedNorm = normalizeText("$rawText $rawDesc $rawHint")

                if (!hasCaptchaContext && CAPTCHA_KEYWORDS.any { combinedNorm.contains(it) }) {
                    hasCaptchaContext = true
                }

                if (primaryEditNode == null && (node.isEditable || cls.contains("EditText"))) {
                    primaryEditNode = node
                } else if (fallbackEditNode == null && combinedNorm.contains("이미지의문자를")) {
                    fallbackEditNode = node
                }

                if (cls.contains("Image")) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty && r.width() >= 100 && r.height() >= 40 && r.height() <= 450) {
                        imageRects.add(r)
                    }
                }

                val subScore = scoreCaptchaSubmitCandidate(node, rawText, rawDesc)
                if (subScore > 0) {
                    submitCandidates.add(Pair(node, subScore))
                }

                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }

            if (hasCaptchaContext) {
                val editNode = primaryEditNode ?: fallbackEditNode
                val editRect = Rect()
                editNode?.getBoundsInScreen(editRect)

                val targetImageRect = if (editNode != null && !editRect.isEmpty) {
                    imageRects
                        .filter { it.bottom <= editRect.bottom + 40 && it.top >= editRect.top - 500 }
                        .maxByOrNull { it.width() * it.height() }
                } else {
                    imageRects.maxByOrNull { it.width() * it.height() }
                }

                val bestConfirm = submitCandidates.maxByOrNull { (candNode, baseScore) ->
                    var finalScore = baseScore
                    if (!editRect.isEmpty) {
                        val cr = Rect()
                        candNode.getBoundsInScreen(cr)
                        if (!cr.isEmpty) {
                            if (cr.top >= editRect.top - 10) {
                                finalScore += 50
                            } else {
                                finalScore -= 60
                            }
                        }
                    }
                    finalScore
                }?.first

                return CaptchaTarget(editNode, targetImageRect, bestConfirm)
            }
        }
        return null
    }

    private fun scoreCaptchaSubmitCandidate(
        node: AccessibilityNodeInfo,
        rawText: String,
        rawDesc: String
    ): Int {
        val candidates = listOf(rawText, rawDesc)
            .map { normalizeText(it) }
            .filter { it.isNotEmpty() }

        if (candidates.isEmpty()) return 0
        val clickable = hasClickableAncestor(node, 3)

        var maxScore = 0
        for (text in candidates) {
            if (text.length > MAX_BUTTON_TEXT_LEN) continue
            if (EXCLUDE_BUTTON_KEYWORDS.any { text.contains(it) }) continue

            val score = when {
                (text == "입력완료" || text.contains("입력완료")) && clickable -> 140
                (text == "입력완료" || text.contains("입력완료")) -> 125
                (text == "인증하기" || text == "인증완료" || text == "제출") && clickable -> 110
                (text == "인증하기" || text == "인증완료" || text == "제출") -> 95
                CAPTCHA_SUBMIT_EXACT.contains(text) && clickable -> 90
                CAPTCHA_SUBMIT_EXACT.contains(text) -> 75
                else -> 0
            }
            if (score > maxScore) maxScore = score
        }
        return maxScore
    }

    private fun handleCaptchaWithVision(
        mode: String,
        captcha: CaptchaTarget,
        fallbackX: Int,
        fallbackY: Int,
        onResult: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult("보안문자 감지됨: Android 11 이상에서만 자동 캡처가 지원됩니다.")
            return
        }

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hwBuffer = screenshot.hardwareBuffer
                    val softwareBitmap = try {
                        Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        hwBuffer.close()
                    }

                    if (softwareBitmap == null) {
                        onResult("보안문자 캡처 이미지 변환 실패")
                        return
                    }

                    val apiKey = MelonWatchdogService.getGeminiApiKey(this@MelonAccessibilityService)
                    if (apiKey.isNotEmpty()) {
                        runGeminiCaptchaAndSubmit(apiKey, mode, softwareBitmap, captcha, fallbackX, fallbackY, onResult)
                    } else {
                        runMlKitFallbackAndSubmit(mode, softwareBitmap, captcha, fallbackX, fallbackY, onResult)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    onResult("보안문자 화면 캡처 실패 (오류 코드: $errorCode)")
                }
            }
        )
    }

    private fun cropCaptchaBitmap(fullBitmap: Bitmap, captcha: CaptchaTarget): Bitmap {
        val editNode = captcha.editNode
        val cropRect = if (captcha.imageRect != null) {
            captcha.imageRect
        } else if (editNode != null) {
            val editRect = Rect()
            editNode.getBoundsInScreen(editRect)
            Rect(
                (editRect.left - 20).coerceAtLeast(0),
                (editRect.top - 320).coerceAtLeast(0),
                (editRect.right + 20).coerceAtMost(fullBitmap.width),
                editRect.top.coerceAtLeast(1)
            )
        } else {
            Rect(
                0,
                (fullBitmap.height * 0.25f).toInt(),
                fullBitmap.width,
                (fullBitmap.height * 0.55f).toInt()
            )
        }

        val left = cropRect.left.coerceIn(0, fullBitmap.width - 1)
        val top = cropRect.top.coerceIn(0, fullBitmap.height - 1)
        val right = cropRect.right.coerceIn(left + 1, fullBitmap.width)
        val bottom = cropRect.bottom.coerceIn(top + 1, fullBitmap.height)
        return Bitmap.createBitmap(fullBitmap, left, top, right - left, bottom - top)
    }

    private fun runGeminiCaptchaAndSubmit(
        apiKey: String,
        mode: String,
        fullBitmap: Bitmap,
        captcha: CaptchaTarget,
        fallbackX: Int,
        fallbackY: Int,
        onResult: (String) -> Unit
    ) {
        if (fullBitmap.width < 10 || fullBitmap.height < 10) {
            fullBitmap.recycle()
            onResult("보안문자 캡처 크기 오류")
            return
        }

        val cropped = cropCaptchaBitmap(fullBitmap, captcha)
        fullBitmap.recycle()

        Thread {
            var base64Image = ""
            var resized: Bitmap? = null
            try {
                val targetBitmap = if (cropped.width > 480) {
                    val newH = (cropped.height * 480f / cropped.width).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(cropped, 480, newH, true).also { resized = it }
                } else {
                    cropped
                }
                val baos = ByteArrayOutputStream()
                targetBitmap.compress(Bitmap.CompressFormat.JPEG, 80, baos)
                base64Image = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                resized?.recycle()
                cropped.recycle()
            }

            try {
                val endpoint = URL(
                    "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent?key=$apiKey"
                )
                val payload = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject().put(
                                            "text",
                                            "Read the 6-digit number in this CAPTCHA image. Ignore any dark horizontal strikethrough line crossing the digits. Reply with ONLY the 6 digits and nothing else."
                                        )
                                    )
                                    .put(
                                        JSONObject().put(
                                            "inline_data",
                                            JSONObject()
                                                .put("mime_type", "image/jpeg")
                                                .put("data", base64Image)
                                        )
                                    )
                            )
                        )
                    )
                    put(
                        "generationConfig",
                        JSONObject()
                            .put("temperature", 0.0)
                            .put("maxOutputTokens", 32)
                    )
                }

                val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
                val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 20000
                    readTimeout = 45000
                    doOutput = true
                    setFixedLengthStreamingMode(bodyBytes.size)
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                conn.outputStream.use { os ->
                    os.write(bodyBytes)
                }

                val statusCode = conn.responseCode
                val bodyText = if (statusCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                }
                conn.disconnect()

                if (statusCode !in 200..299) {
                    val shortErr = bodyText.take(100).replace("\n", " ")
                    handler.post {
                        onResult("Gemini API 오류 (HTTP $statusCode: $shortErr)")
                    }
                    return@Thread
                }

                val rawAnswer = JSONObject(bodyText)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text", "")
                    .orEmpty()

                val code = rawAnswer.replace(Regex("[^0-9]"), "")
                handler.post {
                    if (code.length != 6) {
                        onResult("Gemini 보안문자 인식 보류 (6자리 미일치: '$code' — 오입력 방지)")
                        return@post
                    }
                    submitCaptchaCode("Gemini", code, mode, fallbackX, fallbackY, onResult)
                }
            } catch (e: Exception) {
                val detail = e.message?.take(60).orEmpty()
                handler.post {
                    onResult("Gemini API 통신 오류: ${e.javaClass.simpleName} ($detail)")
                }
            }
        }.start()
    }

    private fun runMlKitFallbackAndSubmit(
        mode: String,
        fullBitmap: Bitmap,
        captcha: CaptchaTarget,
        fallbackX: Int,
        fallbackY: Int,
        onResult: (String) -> Unit
    ) {
        if (fullBitmap.width < 10 || fullBitmap.height < 10) {
            fullBitmap.recycle()
            onResult("보안문자 캡처 크기 오류")
            return
        }

        val cropped = cropCaptchaBitmap(fullBitmap, captcha)
        val scaled = Bitmap.createScaledBitmap(cropped, cropped.width * 2, cropped.height * 2, true)
        val inputImage = InputImage.fromBitmap(scaled, 0)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val code = visionText.text
                    .replace("O", "0").replace("o", "0")
                    .replace("I", "1").replace("l", "1")
                    .replace(Regex("[^0-9]"), "")
                if (code.length != 6) {
                    onResult("보안문자 OCR 보류 (API 키 미설정, 6자리 미일치: '$code')")
                    return@addOnSuccessListener
                }
                submitCaptchaCode("기본 OCR", code, mode, fallbackX, fallbackY, onResult)
            }
            .addOnFailureListener {
                onResult("보안문자 기본 OCR 처리 오류")
            }
            .addOnCompleteListener {
                recognizer.close()
                if (scaled !== cropped) scaled.recycle()
                if (cropped !== fullBitmap) cropped.recycle()
                fullBitmap.recycle()
            }
    }

    private fun isImeWindowOpen(): Boolean {
        return try {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Exception) {
            false
        }
    }

    private fun submitCaptchaCode(
        engineLabel: String,
        code: String,
        mode: String,
        fallbackX: Int,
        fallbackY: Int,
        onResult: (String) -> Unit
    ) {
        val freshTarget = findCaptchaTarget()
        val editNode = freshTarget?.editNode
        if (editNode == null) {
            onResult("보안문자($engineLabel: $code) 최신 입력란을 찾지 못함")
            return
        }

        clickNodeHumanLike(editNode)
        editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        handler.postDelayed({
            val targetAfterFocus = findCaptchaTarget()
            val activeEdit = targetAfterFocus?.editNode ?: editNode

            typeHybridHumanAndReliable(activeEdit, code) { insertedOk, methodSummary ->
                if (!insertedOk) {
                    onResult("보안문자($engineLabel: $code) 입력 실패 ($methodSummary — 오입력 방지로 제출 중단)")
                    return@typeHybridHumanAndReliable
                }

                // 키보드가 열려 있어 '입력완료' 버튼을 가리고 있다면 먼저 키보드 내림
                val hadIme = isImeWindowOpen()
                if (hadIme) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }

                val preClickWaitMs = if (hadIme) randomDelay(950L, 1450L) else randomDelay(750L, 1250L)
                handler.postDelayed({
                    val verifyTarget = findCaptchaTarget()
                    val confirmNode = verifyTarget?.confirmNode ?: targetAfterFocus?.confirmNode
                    if (confirmNode == null) {
                        onResult("보안문자($engineLabel: $code) 입력 완료($methodSummary), '입력완료' 버튼 미탐색")
                        return@postDelayed
                    }

                    val btnText = confirmNode.text?.toString()?.trim()
                        ?: confirmNode.contentDescription?.toString()?.trim()
                        ?: "확인"

                    // 1차: 손가락 좌표 터치
                    clickNodeHumanLike(confirmNode)

                    // 2차: 1.2초 뒤에도 보안문자 창이 닫히지 않았으면 ACTION_CLICK 백업 실행
                    handler.postDelayed({
                        if (findCaptchaTarget() != null) {
                            performAccessibilityClickChain(confirmNode)
                        }

                        handler.postDelayed({
                            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            if (audioManager.isMusicActive) {
                                onResult("보안문자($engineLabel: $code) [$btnText] 클릭 후 재생 복구 완료")
                                return@postDelayed
                            }
                            if (findCaptchaTarget() != null) {
                                onResult("보안문자($engineLabel: $code) [$btnText] 클릭 후 미통과(오인식/새로고침)")
                            } else {
                                resumeBySelectedMode(mode, fallbackX, fallbackY, "보안문자($engineLabel: $code) 통과 후 ", onResult)
                            }
                        }, randomDelay(1600L, 2400L))
                    }, 1200L)
                }, preClickWaitMs)
            }
        }, randomDelay(800L, 1400L))
    }

    private fun performAccessibilityClickChain(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun typeHybridHumanAndReliable(
        editNode: AccessibilityNodeInfo,
        code: String,
        onComplete: (Boolean, String) -> Unit
    ) {
        var index = 0
        var imeTapSuccessCount = 0
        var stepSetSuccessCount = 0

        fun typeNextChar() {
            val digit = code[index]
            val imeKey = findImeDigitNode(digit)

            if (imeKey != null && clickNodeHumanLike(imeKey)) {
                imeTapSuccessCount++
            } else {
                val partial = code.substring(0, index + 1)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, partial)
                }
                if (editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    stepSetSuccessCount++
                }
            }

            index++
            if (index < code.length) {
                handler.postDelayed({ typeNextChar() }, randomDelay(260L, 620L))
            } else {
                handler.postDelayed({
                    editNode.refresh()
                    val typedDigits = editNode.text?.toString()?.replace(Regex("[^0-9]"), "").orEmpty()

                    if (typedDigits == code) {
                        val label = if (imeTapSuccessCount > 0) "키보드 터치 ${imeTapSuccessCount}회" else "순차 입력 ${stepSetSuccessCount}회"
                        onComplete(true, label)
                        return@postDelayed
                    }

                    if (typedDigits.isNotEmpty() && typedDigits != code) {
                        val repaired = insertTextReliably(editNode, code)
                        onComplete(repaired, if (repaired) "순차 입력 후 누락 보정" else "입력 보정 실패")
                        return@postDelayed
                    }

                    if (imeTapSuccessCount == code.length || stepSetSuccessCount == code.length) {
                        val label = if (imeTapSuccessCount == code.length) "키보드 터치 6회" else "순차 입력 6회"
                        onComplete(true, label)
                    } else {
                        val fallbackOk = insertTextReliably(editNode, code)
                        onComplete(fallbackOk, if (fallbackOk) "보조 일괄/붙여넣기" else "입력 차단됨")
                    }
                }, randomDelay(300L, 500L))
            }
        }

        typeNextChar()
    }

    private fun insertTextReliably(editNode: AccessibilityNodeInfo, code: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code)
        }
        val setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        editNode.refresh()
        val textAfterSet = editNode.text?.toString()?.replace(Regex("[^0-9]"), "").orEmpty()
        if (setOk && textAfterSet == code) {
            return true
        }

        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("captcha", code))
            editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val pasteOk = editNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            editNode.refresh()
            val textAfterPaste = editNode.text?.toString()?.replace(Regex("[^0-9]"), "").orEmpty()
            if (pasteOk && textAfterPaste.contains(code)) {
                return true
            }
            if (pasteOk) return true
        } catch (_: Exception) {
        }

        return setOk
    }

    private fun findImeDigitNode(digit: Char): AccessibilityNodeInfo? {
        val targetStr = digit.toString()
        val screenHeight = resources.displayMetrics.heightPixels
        val minKeyboardY = (screenHeight * 0.45f).toInt()

        val candidateRoots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (window in windows) {
                if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    window.root?.let { candidateRoots.add(it) }
                }
            }
            for (window in windows) {
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    window.root?.let { r ->
                        if (candidateRoots.none { it == r }) candidateRoots.add(r)
                    }
                }
            }
        } catch (_: Exception) {
        }
        rootInActiveWindow?.let { r ->
            if (candidateRoots.none { it == r }) candidateRoots.add(r)
        }

        for (root in candidateRoots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0

            while (queue.isNotEmpty() && visited < MAX_NODES) {
                val node = queue.removeFirst()
                visited++

                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                if (t == targetStr || d == targetStr) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty &&
                        rect.top >= minKeyboardY &&
                        rect.width() in 30..420 &&
                        rect.height() in 30..320
                    ) {
                        return node
                    }
                }

                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return null
    }

    private fun dismissStillListeningPopupIfPresent(): Boolean {
        for (root in getMelonRoots()) {
            val confirmNode = scanPopupAndFindConfirmButton(root) ?: continue
            if (clickNodeHumanLike(confirmNode)) {
                return true
            }
        }
        return false
    }

    private fun scanPopupAndFindConfirmButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val startMs = SystemClock.elapsedRealtime()
        var visited = 0
        var hasPopupContext = false
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
            val node = queue.removeFirst()
            visited++

            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val combinedRaw = "$rawText $rawDesc".trim()

            if (combinedRaw.isNotEmpty()) {
                val normalized = normalizeText(combinedRaw)
                if (!hasPopupContext && POPUP_CONTEXT_KEYWORDS.any { normalized.contains(it) }) {
                    hasPopupContext = true
                }

                val score = scoreConfirmCandidate(node, rawText, rawDesc)
                if (score > bestScore) {
                    bestScore = score
                    bestNode = node
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        return if (hasPopupContext) bestNode else null
    }

    private fun scoreConfirmCandidate(
        node: AccessibilityNodeInfo,
        rawText: String,
        rawDesc: String
    ): Int {
        val candidates = listOf(rawText, rawDesc)
            .map { normalizeText(it) }
            .filter { it.isNotEmpty() }

        if (candidates.isEmpty()) return 0
        val clickable = hasClickableAncestor(node, 3)

        var maxScore = 0
        for (text in candidates) {
            if (text.length > MAX_BUTTON_TEXT_LEN) continue
            if (EXCLUDE_BUTTON_KEYWORDS.any { text.contains(it) }) continue

            val score = when {
                CONFIRM_EXACT_LABELS.contains(text) && clickable -> 100
                CONFIRM_PARTIAL_LABELS.any { text.contains(it) } && clickable -> 80
                CONFIRM_EXACT_LABELS.contains(text) -> 60
                else -> 0
            }
            if (score > maxScore) maxScore = score
        }
        return maxScore
    }

    private fun normalizeText(input: String): String {
        return input.lowercase().replace(Regex("[\\s,!.?·]+"), "")
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo, maxDepth: Int): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth <= maxDepth) {
            if (current.isClickable) return true
            val cls = current.className?.toString().orEmpty()
            if (cls.endsWith("Button")) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun clickNodeHumanLike(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && rect.width() > 4 && rect.height() > 4) {
            val maxJitterX = (rect.width() / 4).coerceAtMost(8).coerceAtLeast(1)
            val maxJitterY = (rect.height() / 4).coerceAtMost(8).coerceAtLeast(1)
            val tx = (rect.centerX() + Random.nextInt(-maxJitterX, maxJitterX + 1)).toFloat()
            val ty = (rect.centerY() + Random.nextInt(-maxJitterY, maxJitterY + 1)).toFloat()
            tapCoordinatesHumanLike(tx, ty)
            return true
        }

        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun tapCoordinatesHumanLike(x: Float, y: Float) {
        val driftX = x + Random.nextInt(-2, 3)
        val driftY = y + Random.nextInt(-2, 3)
        val durationMs = randomDelay(85L, 190L)

        val path = Path().apply {
            moveTo(x, y)
            lineTo(driftX, driftY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
