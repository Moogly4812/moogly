package com.melon.watchdog

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var delayInput: EditText
    private lateinit var intervalInput: EditText
    private lateinit var xInput: EditText
    private lateinit var yInput: EditText

    private val prefs by lazy {
        getSharedPreferences("watchdog_v2_prefs", Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scrollView = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val titleText = TextView(this).apply {
            text = "Melon Watchdog v2 (하단 플레이어 클릭)"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            setPadding(0, 0, 0, 20)
        }

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#333333"))
            setPadding(0, 0, 0, 24)
        }

        val delayLabel = TextView(this).apply {
            text = "멈춤 감지 후 대기 시간 (초, 최소 5초)"
            setTypeface(null, Typeface.BOLD)
        }
        delayInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("delay_sec", 30).toString())
        }

        val intervalLabel = TextView(this).apply {
            text = "상태 점검 주기 (초, 최소 2초)"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 16, 0, 0)
        }
        intervalInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("interval_sec", 5).toString())
        }

        val coordLabel = TextView(this).apply {
            text = "보조 터치 좌표 X, Y (선택: 자동 탐색 실패 시 사용, 기본 0)"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 16, 0, 0)
        }
        xInput = EditText(this).apply {
            hint = "X 좌표 (예: 0)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("fallback_x", 0).toString())
        }
        yInput = EditText(this).apply {
            hint = "Y 좌표 (예: 0)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("fallback_y", 0).toString())
        }

        val btnAccPerm = Button(this).apply {
            text = "1. 접근성 서비스 권한 켜기 (필수)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnOverlayPerm = Button(this).apply {
            text = "2. 다른 앱 위에 표시 권한 켜기 (필수)"
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        val btnTestNow = Button(this).apply {
            text = "3. 즉시 동작 테스트 (지금 멜론 열고 하단 버튼 클릭)"
            setOnClickListener { runImmediateTest() }
        }

        val btnStart = Button(this).apply {
            text = "감시 시작"
            setOnClickListener { startWatchdog() }
        }

        val btnStop = Button(this).apply {
            text = "감시 중지"
            setOnClickListener {
                stopService(Intent(this@MainActivity, MelonWatchdogService::class.java))
                Toast.makeText(this@MainActivity, "감시를 중지했습니다.", Toast.LENGTH_SHORT).show()
                refreshStatus()
            }
        }

        root.addView(titleText)
        root.addView(statusText)
        root.addView(delayLabel)
        root.addView(delayInput)
        root.addView(intervalLabel)
        root.addView(intervalInput)
        root.addView(coordLabel)
        root.addView(xInput)
        root.addView(yInput)
        root.addView(btnAccPerm)
        root.addView(btnOverlayPerm)
        root.addView(btnTestNow)
        root.addView(btnStart)
        root.addView(btnStop)

        scrollView.addView(root)
        setContentView(scrollView)

        requestNotificationPermissionIfNeeded()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun saveInputs(): Quad {
        val delaySec = (delayInput.text.toString().toIntOrNull() ?: 30).coerceAtLeast(5)
        val intervalSec = (intervalInput.text.toString().toIntOrNull() ?: 5).coerceAtLeast(2)
        val fx = (xInput.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
        val fy = (yInput.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)

        prefs.edit()
            .putInt("delay_sec", delaySec)
            .putInt("interval_sec", intervalSec)
            .putInt("fallback_x", fx)
            .putInt("fallback_y", fy)
            .apply()

        return Quad(delaySec, intervalSec, fx, fy)
    }

    private fun runImmediateTest() {
        val (_, _, fx, fy) = saveInputs()
        val acc = MelonAccessibilityService.instance
        if (acc == null) {
            Toast.makeText(this, "먼저 1번 접근성 서비스 권한을 켜주세요.", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "멜론 실행 후 하단 재생 버튼을 클릭합니다...", Toast.LENGTH_SHORT).show()
        acc.launchMelonAndClickBottomPlay(fx, fy) { msg ->
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshStatus()
            }
        }
    }

    private fun startWatchdog() {
        val (delaySec, intervalSec, fx, fy) = saveInputs()
        val intent = Intent(this, MelonWatchdogService::class.java).apply {
            putExtra(MelonWatchdogService.EXTRA_DELAY_SEC, delaySec)
            putExtra(MelonWatchdogService.EXTRA_INTERVAL_SEC, intervalSec)
            putExtra(MelonWatchdogService.EXTRA_FALLBACK_X, fx)
            putExtra(MelonWatchdogService.EXTRA_FALLBACK_Y, fy)
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "감시 시작 (대기 ${delaySec}초)", Toast.LENGTH_SHORT).show()
        refreshStatus()
    }

    private fun refreshStatus() {
        val running = if (MelonWatchdogService.isRunning) "실행 중" else "중지됨"
        val accOk = if (MelonAccessibilityService.instance != null) "허용됨" else "미허용"
        val overlayOk = if (Settings.canDrawOverlays(this)) "허용됨" else "미허용"
        val dm = resources.displayMetrics
        statusText.text = buildString {
            appendLine("서비스 상태: $running (${MelonWatchdogService.lastStatusText})")
            appendLine("접근성 권한: $accOk / 다른 앱 위에 표시: $overlayOk")
            append("현재 화면 해상도: ${dm.widthPixels} x ${dm.heightPixels}")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    private data class Quad(val delay: Int, val interval: Int, val x: Int, val y: Int)
}
