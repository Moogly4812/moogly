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
    private lateinit var minDelayInput: EditText
    private lateinit var maxDelayInput: EditText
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
            text = "Melon Watchdog v3.3 (뮤직웨이브·EWMA·보안문자)"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            setPadding(0, 0, 0, 20)
        }

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#333333"))
            setPadding(0, 0, 0, 24)
        }

        val minDelayLabel = TextView(this).apply {
            text = "L0 기본 랜덤 지연 - 최소 시간 (초, 최소 5초)"
            setTypeface(null, Typeface.BOLD)
        }
        minDelayInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("min_delay_sec", 15).toString())
        }

        val maxDelayLabel = TextView(this).apply {
            text = "L0 기본 랜덤 지연 - 최대 시간 (초)"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 12, 0, 0)
        }
        maxDelayInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("max_delay_sec", 45).toString())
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
            text = "보조 터치 좌표 X, Y (선택: 뮤직웨이브 재생 버튼 위치, 기본 0)"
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
            text = "3. 즉시 동작 테스트 (지금 멜론 열고 복구 실행)"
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
        root.addView(minDelayLabel)
        root.addView(minDelayInput)
        root.addView(maxDelayLabel)
        root.addView(maxDelayInput)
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

    private fun saveInputs(): Config {
        val minSec = (minDelayInput.text.toString().toIntOrNull() ?: 15).coerceAtLeast(5)
        val rawMaxSec = (maxDelayInput.text.toString().toIntOrNull() ?: 45).coerceAtLeast(minSec)
        val intervalSec = (intervalInput.text.toString().toIntOrNull() ?: 5).coerceAtLeast(2)
        val fx = (xInput.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
        val fy = (yInput.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)

        maxDelayInput.setText(rawMaxSec.toString())

        prefs.edit()
            .putInt("min_delay_sec", minSec)
            .putInt("max_delay_sec", rawMaxSec)
            .putInt("interval_sec", intervalSec)
            .putInt("fallback_x", fx)
            .putInt("fallback_y", fy)
            .apply()

        return Config(minSec, rawMaxSec, intervalSec, fx, fy)
    }

    private fun runImmediateTest() {
        val cfg = saveInputs()
        val acc = MelonAccessibilityService.instance
        if (acc == null) {
            Toast.makeText(this, "먼저 1번 접근성 서비스 권한을 켜주세요.", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "멜론 실행 후 랜덤 패턴으로 복구를 테스트합니다...", Toast.LENGTH_SHORT).show()
        acc.launchMelonAndClickBottomPlay(cfg.x, cfg.y) { msg ->
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshStatus()
            }
        }
    }

    private fun startWatchdog() {
        val cfg = saveInputs()
        val intent = Intent(this, MelonWatchdogService::class.java).apply {
            putExtra(MelonWatchdogService.EXTRA_MIN_DELAY_SEC, cfg.minDelay)
            putExtra(MelonWatchdogService.EXTRA_MAX_DELAY_SEC, cfg.maxDelay)
            putExtra(MelonWatchdogService.EXTRA_INTERVAL_SEC, cfg.interval)
            putExtra(MelonWatchdogService.EXTRA_FALLBACK_X, cfg.x)
            putExtra(MelonWatchdogService.EXTRA_FALLBACK_Y, cfg.y)
        }
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "감시 시작 (L0 ${cfg.minDelay}~${cfg.maxDelay}초 랜덤)", Toast.LENGTH_SHORT).show()
        refreshStatus()
    }

    private fun refreshStatus() {
        val running = if (MelonWatchdogService.isRunning) "실행 중" else "중지됨"
        val accOk = if (MelonAccessibilityService.instance != null) "허용됨" else "미허용"
        val overlayOk = if (Settings.canDrawOverlays(this)) "허용됨" else "미허용"
        val dm = resources.displayMetrics
        statusText.text = buildString {
            appendLine("서비스 상태: $running (${MelonWatchdogService.lastStatusText})")
            appendLine("EWMA 학습 상태: ${MelonWatchdogService.ewmaSummaryText}")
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

    private data class Config(
        val minDelay: Int,
        val maxDelay: Int,
        val interval: Int,
        val x: Int,
        val y: Int
    )
}
