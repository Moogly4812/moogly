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
        // 상시 이벤트 처리 없이 워치독 요청 시에만 동작하여 리소스 최소화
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
        } catch (e: Exception) {
            onResult("오류: 멜론 실행 실패 (다른 앱 위에 표시 권한 확인)")
            return
        }

        // 멜론 화면과 하단 미니 플레이어 로딩 대기 후 클릭
        handler.postDelayed({
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (audioManager.isMusicActive) {
                onResult("이미 재생 중이므로 하단 버튼 클릭 생략")
                return@postDelayed
            }

            val root = rootInActiveWindow
            val screenHeight = resources.displayMetrics.heightPixels

            if (root != null) {
                val playNode = findBottomPlayButton(root, screenHeight)
                if (playNode != null) {
                    val rect = Rect()
                    playNode.getBoundsInScreen(rect)
                    val clicked = tryClickNodeOrParent(playNode)
                    if (clicked) {
                        onResult("하단 플레이어 '재생' 버튼 자동 클릭 완료")
                        return@postDelayed
                    } else if (!rect.isEmpty) {
                        tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
                        onResult("하단 플레이어 '재생' 위치(${rect.centerX()},${rect.centerY()}) 터치 완료")
                        return@postDelayed
                    }
                }
            }

            // 자동 탐색 실패 시 사용자가 지정한 보조 좌표(X, Y) 터치
            if (fallbackX > 0 && fallbackY > 0) {
                tapCoordinates(fallbackX.toFloat(), fallbackY.toFloat())
                onResult("지정 좌표($fallbackX, $fallbackY) 터치 완료")
            } else {
                onResult("하단 '재생' 버튼을 찾지 못함 (보조 좌표 X, Y 입력 권장)")
            }
        }, 3500L)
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

    private fun tryClickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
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

    private fun tapCoordinates(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 120L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }
}
