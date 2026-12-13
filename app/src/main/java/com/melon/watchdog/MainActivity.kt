package com.melon.watchdog

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class MelonAccessibilityService : AccessibilityService() {

    companion object {
        private const val MELON_PKG = "com.iloen.melon"

        // '계속 듣고 계신가요?' / '노래를 계속 재생하시겠습니까?' 등 팝업 식별 키워드
        private val POPUP_CONTEXT_KEYWORDS = listOf(
            "계속",
            "듣고",
            "청취",
            "재생하시겠",
            "중단"
        )

        // 팝업 내 확인 버튼 후보 텍스트
        private val POPUP_CONFIRM_LABELS = listOf(
            "확인",
            "계속 듣기",
            "계속듣기",
            "계속 재생",
            "계속재생",
            "예"
        )

        @Volatile
        var instance: MelonAccessibilityService? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 상시 이벤트 부하를 줄이기 위해 워치독 요청 시점에만 화면 탐색
    }

    override fun onInterrupt() {
        // 별도 처리 없음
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

        // 멜론 화면 로딩 대기 후 팝업 확인 -> 필요 시 하단 재생 버튼 클릭
        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audioManager.isMusicActive) {
                onResult("이미 재생 중이므로 클릭 생략")
                return@postDelayed
            }

            val popupClicked = dismissStillListeningPopupIfPresent()
            if (popupClicked) {
                // 팝업 확인 버튼만 눌러도 재생이 재개되는 경우가 있으므로 1.8초 후 재확인
                handler.postDelayed({
                    if (audioManager.isMusicActive) {
                        onResult("팝업 '확인' 클릭 후 자동 재생 복구 완료")
                    } else {
                        clickBottomPlayOrFallback(fallbackX, fallbackY, "팝업 '확인' 후 ", onResult)
                    }
                }, 1800L)
            } else {
                clickBottomPlayOrFallback(fallbackX, fallbackY, "", onResult)
            }
        }, 3500L)
    }

    private fun getMelonRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        try {
            for (window in windows) {
                val r = window.root ?: continue
                if (r.packageName?.toString() == MELON_PKG && roots.none { it == r }) {
                    roots.add(r)
                }
            }
        } catch (_: Exception) {
            // 일부 에뮬레이터 환경의 windows 조회 예외 무시
        }
        return roots
    }

    private fun dismissStillListeningPopupIfPresent(): Boolean {
        val roots = getMelonRoots()
        for (root in roots) {
            if (!containsPopupContextText(root)) continue
            val confirmNode = findConfirmButtonNode(root) ?: continue
            if (clickNodeOrTap(confirmNode)) {
                return true
            }
        }
        return false
    }

    private fun containsPopupContextText(root: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < 500) {
            val node = queue.removeFirst()
            visited++

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val combined = "$text $desc"

            if (POPUP_CONTEXT_KEYWORDS.any { combined.contains(it) }) {
                return true
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun findConfirmButtonNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < 500) {
            val node = queue.removeFirst()
            visited++

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()

            val matched = POPUP_CONFIRM_LABELS.any { label ->
                text == label || desc == label
            }

            if (matched) {
                return node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun clickBottomPlayOrFallback(
        fallbackX: Int,
        fallbackY: Int,
        prefix: String,
        onResult: (String) -> Unit
    ) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (audioManager.isMusicActive) {
            onResult("${prefix}이미 재생 중이므로 하단 버튼 클릭 생략")
            return
        }

        val root = rootInActiveWindow
        val screenHeight = resources.displayMetrics.heightPixels

        if (root != null) {
            val playNode = findBottomPlayButton(root, screenHeight)
            if (playNode != null && clickNodeOrTap(playNode)) {
                onResult("${prefix}하단 플레이어 '재생' 버튼 클릭 완료")
                return
            }
        }

        if (fallbackX > 0 && fallbackY > 0) {
            tapCoordinates(fallbackX.toFloat(), fallbackY.toFloat())
            onResult("${prefix}지정 좌표($fallbackX, $fallbackY) 터치 완료")
        } else {
            onResult("${prefix}하단 '재생' 버튼을 찾지 못함 (보조 좌표 X, Y 확인 필요)")
        }
    }

    private fun findBottomPlayButton(
        root: AccessibilityNodeInfo,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        val minTopY = (screenHeight * 0.72f).toInt()

        while (queue.isNotEmpty() && visited < 600) {
            val node = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val combined = "$desc $text".trim()

            if (combined.isNotEmpty()) {
                val lower = combined.lowercase()
                val isPlayLabel = (combined.contains("재생") || lower == "play") &&
                    !combined.contains("일시정지") &&
                    !lower.contains("pause") &&
                    !combined.contains("목록") &&
                    !combined.contains("리스트") &&
                    !combined.contains("바")

                if (isPlayLabel) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.bottom >= minTopY) {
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
