package com.melon.watchdog

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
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
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class MelonAccessibilityService : AccessibilityService() {

    companion object {
        private const val MELON_PKG = "com.iloen.melon"
        private const val MAX_NODES = 1500
        private const val MAX_SCAN_MS = 250L
        private const val MAX_BUTTON_TEXT_LEN = 12

        // 보안문자(캡차) 화면 판별 키워드
        private val CAPTCHA_KEYWORDS = listOf(
            "보안문자",
            "자동입력",
            "기계적인",
            "인증문자",
            "문자입력",
            "캡차"
        )

        // 계속 듣기 / 멈춤 안내 팝업 판별 키워드
        private val POPUP_CONTEXT_KEYWORDS = listOf(
            "계속",
            "듣고",
            "청취",
            "재생하시겠",
            "중단",
            "뮤직웨이브"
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
            "음성"
        )

        @Volatile
        var instance: MelonAccessibilityService? = null
            private set
    }

    private data class CaptchaTarget(
        val editNode: AccessibilityNodeInfo,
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

    fun launchMelonAndClickBottomPlay(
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

            // 1순위: 보안문자 화면 감지 및 OCR 자동 입력
            val captcha = findCaptchaTarget()
            if (captcha != null) {
                handleCaptchaWithOcr(captcha, fallbackX, fallbackY, onResult)
                return@postDelayed
            }

            // 2순위: 계속 듣기 확인 팝업 감지 및 '확인' 클릭
            val popupClicked = dismissStillListeningPopupIfPresent()
            if (popupClicked) {
                handler.postDelayed({
                    if (audioManager.isMusicActive) {
                        onResult("팝업 '확인' 클릭 후 자동 재생 복구 완료")
                    } else {
                        clickPlayOrFallback(fallbackX, fallbackY, "팝업 '확인' 후 ", onResult)
                    }
                }, 1800L)
            } else {
                // 3순위: 뮤직웨이브 / 하단 플레이어 재생 버튼 클릭
                clickPlayOrFallback(fallbackX, fallbackY, "", onResult)
            }
        }, 3500L)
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
            var editNode: AccessibilityNodeInfo? = null
            var bestConfirm: AccessibilityNodeInfo? = null
            var bestConfirmScore = 0
            val imageRects = mutableListOf<Rect>()

            while (queue.isNotEmpty() && visited < MAX_NODES) {
                if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
                val node = queue.removeFirst()
                visited++

                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val cls = node.className?.toString().orEmpty()
                val combinedNorm = normalizeText("$rawText $rawDesc")

                if (!hasCaptchaContext && CAPTCHA_KEYWORDS.any { combinedNorm.contains(it) }) {
                    hasCaptchaContext = true
                }

                if (editNode == null && (node.isEditable || cls.contains("EditText"))) {
                    editNode = node
                }

                if (cls.contains("Image")) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty && r.width() >= 100 && r.height() >= 40 && r.height() <= 450) {
                        imageRects.add(r)
                    }
                }

                val score = scoreConfirmCandidate(node, rawText, rawDesc)
                if (score > bestConfirmScore) {
                    bestConfirmScore = score
                    bestConfirm = node
                }

                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }

            if (hasCaptchaContext && editNode != null) {
                val editRect = Rect()
                editNode.getBoundsInScreen(editRect)
                val targetImageRect = imageRects
                    .filter { it.bottom <= editRect.bottom + 40 && it.top >= editRect.top - 500 }
                    .maxByOrNull { it.width() * it.height() }
                return CaptchaTarget(editNode, targetImageRect, bestConfirm)
            }
        }
        return null
    }

    private fun handleCaptchaWithOcr(
        captcha: CaptchaTarget,
        fallbackX: Int,
        fallbackY: Int,
        onResult: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult("보안문자 감지됨: Android 11 이상에서만 자동 캡처 OCR이 지원됩니다.")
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

                    runCaptchaOcrAndSubmit(softwareBitmap, captcha, fallbackX, fallbackY, onResult)
                }

                override fun onFailure(errorCode: Int) {
                    onResult("보안문자 화면 캡처 실패 (오류 코드: $errorCode)")
                }
            }
        )
    }

    private fun runCaptchaOcrAndSubmit(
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

        val editRect = Rect()
        captcha.editNode.getBoundsInScreen(editRect)

        val cropRect = captcha.imageRect ?: Rect(
            (editRect.left - 40).coerceAtLeast(0),
            (editRect.top - 260).coerceAtLeast(0),
            (editRect.right + 40).coerceAtMost(fullBitmap.width),
            editRect.top.coerceAtLeast(1)
        )

        val left = cropRect.left.coerceIn(0, fullBitmap.width - 1)
        val top = cropRect.top.coerceIn(0, fullBitmap.height - 1)
        val right = cropRect.right.coerceIn(left + 1, fullBitmap.width)
        val bottom = cropRect.bottom.coerceIn(top + 1, fullBitmap.height)

        val cropped = Bitmap.createBitmap(fullBitmap, left, top, right - left, bottom - top)
        val inputImage = InputImage.fromBitmap(cropped, 0)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val code = visionText.text.replace(Regex("[^A-Za-z0-9]"), "")
                if (code.length < 3) {
                    onResult("보안문자 OCR 인식 실패 (추출값 부족: '$code')")
                    return@addOnSuccessListener
                }

                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code)
                }
                captcha.editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

                handler.postDelayed({
                    captcha.confirmNode?.let { clickNodeOrTap(it) }
                    handler.postDelayed({
                        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        if (audioManager.isMusicActive) {
                            onResult("보안문자($code) 자동 입력 후 재생 복구 완료")
                        } else {
                            clickPlayOrFallback(fallbackX, fallbackY, "보안문자($code) 입력 후 ", onResult)
                        }
                    }, 1800L)
                }, 500L)
            }
            .addOnFailureListener {
                onResult("보안문자 OCR 처리 오류")
            }
            .addOnCompleteListener {
                recognizer.close()
                if (cropped !== fullBitmap) cropped.recycle()
                fullBitmap.recycle()
            }
    }

    private fun dismissStillListeningPopupIfPresent(): Boolean {
        for (root in getMelonRoots()) {
            val confirmNode = scanPopupAndFindConfirmButton(root) ?: continue
            if (clickNodeOrTap(confirmNode)) {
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

    private fun clickPlayOrFallback(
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

        val root = rootInActiveWindow
        val screenHeight = resources.displayMetrics.heightPixels

        if (root != null) {
            val playNode = findPlayButton(root, screenHeight)
            if (playNode != null && clickNodeOrTap(playNode)) {
                onResult("${prefix}뮤직웨이브/플레이어 '재생' 버튼 클릭 완료")
                return
            }
        }

        if (fallbackX > 0 && fallbackY > 0) {
            tapCoordinates(fallbackX.toFloat(), fallbackY.toFloat())
            onResult("${prefix}지정 좌표($fallbackX, $fallbackY) 터치 완료")
        } else {
            onResult("${prefix}재생 버튼을 찾지 못함 (뮤직웨이브 재생 버튼 보조 좌표 X, Y 입력 권장)")
        }
    }

    private fun findPlayButton(
        root: AccessibilityNodeInfo,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val startMs = SystemClock.elapsedRealtime()
        var visited = 0
        val minBottomY = (screenHeight * 0.72f).toInt()
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            if (visited % 50 == 0 && SystemClock.elapsedRealtime() - startMs >= MAX_SCAN_MS) break
            val node = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val combined = "$desc $text".trim()

            if (combined.isNotEmpty()) {
                val lower = combined.lowercase()
                val isPlayLabel = (combined.contains("뮤직웨이브 재생") || combined.contains("재생") || lower == "play") &&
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
                    if (!rect.isEmpty) {
                        val score = when {
                            combined.contains("뮤직웨이브 재생") -> 100
                            rect.bottom >= minBottomY -> 90
                            else -> 70
                        }
                        if (score > bestScore) {
                            bestScore = score
                            bestNode = node
                        }
                    }
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return bestNode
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

    private fun clickNodeOrTap(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
            depth++
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
            return true
        }
        return false
    }

    private fun tapCoordinates(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 120L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
