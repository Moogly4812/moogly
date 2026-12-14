package com.melon.watchdog

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAB_PLAYER = 0
        const val TAB_WAVE = 1
        const val TAB_LOG = 2
        const val GEMINI_VERIFY_MODEL = "gemini-3.8-flash"
    }

    private val prefs by lazy {
        getSharedPreferences(MelonWatchdogService.PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var selectedTab = TAB_WAVE
    private var isEditingApiKey = false

    private lateinit var runBadge: TextView
    private lateinit var resBadge: TextView
    private lateinit var statusLine: TextView
    private lateinit var btnAccPill: TextView
    private lateinit var btnOverlayPill: TextView

    private lateinit var apiKeyBadge: TextView
    private lateinit var apiKeyBlindView: TextView
    private lateinit var apiKeyInput: EditText
    private lateinit var btnKeyAction: Button
    private lateinit var btnKeyCancel: Button

    private lateinit var tabPlayerBtn: TextView
    private lateinit var tabWaveBtn: TextView
    private lateinit var tabLogBtn: TextView

    private lateinit var playerPanel: LinearLayout
    private lateinit var wavePanel: LinearLayout
    private lateinit var logPanel: LinearLayout

    private lateinit var pMinDelay: EditText
    private lateinit var pMaxDelay: EditText
    private lateinit var pInterval: EditText
    private lateinit var pX: EditText
    private lateinit var pY: EditText

    private lateinit var wMinDelay: EditText
    private lateinit var wMaxDelay: EditText
    private lateinit var wInterval: EditText
    private lateinit var wX: EditText
    private lateinit var wY: EditText

    private lateinit var ewmaText: TextView
    private lateinit var logConsoleText: TextView

    private val refreshTicker = object : Runnable {
        override fun run() {
            refreshStatusAndLogs()
            uiHandler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        window.statusBarColor = Color.parseColor("#F7F8FA")
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true

        selectedTab = prefs.getInt("last_selected_tab", TAB_WAVE)

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F8FA"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(28))
        }

        // 헤더 영역
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(14))
        }
        val titleView = TextView(this).apply {
            text = "Melon Watchdog"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val verBadge = TextView(this).apply {
            text = "v4.1"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4B5563"))
            background = makeBox("#EAECEF", null, 8, 0)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        headerRow.addView(titleView)
        headerRow.addView(verBadge)
        root.addView(headerRow)

        // 상단 상태 및 권한 요약 카드
        root.addView(buildStatusCard())

        // 공통 Gemini API 키 설정 카드 (블라인드 + 수정 지원)
        root.addView(buildGeminiKeyCard())

        // 상단 3개 세그먼트 탭 (플레이어 / 뮤직웨이브 / 로그)
        root.addView(buildTopTabBar())

        // 탭별 콘텐츠 패널
        playerPanel = buildModePanel(
            mode = MelonWatchdogService.MODE_PLAYER,
            hintDesc = "일반 플레이어 하단 재생 버튼을 우선 탐색하며, 미탐색 시 보조 좌표를 사용합니다.",
            startBtnLabel = "플레이어 감시 시작"
        )
        wavePanel = buildModePanel(
            mode = MelonWatchdogService.MODE_MUSIC_WAVE,
            hintDesc = "미디어 키 → 중앙 아이콘 → 중앙 비율(50%, 52%) 순으로 무좌표 자동 복구를 실행합니다.",
            startBtnLabel = "뮤직웨이브 감시 시작"
        )
        logPanel = buildLogPanel()

        root.addView(playerPanel)
        root.addView(wavePanel)
        root.addView(logPanel)

        scrollView.addView(root)
        setContentView(scrollView)

        applySelectedTab(selectedTab)
        requestNotificationPermissionIfNeeded()
        refreshStatusAndLogs()
    }

    override fun onResume() {
        super.onResume()
        refreshStatusAndLogs()
        uiHandler.removeCallbacks(refreshTicker)
        uiHandler.postDelayed(refreshTicker, 2000L)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(refreshTicker)
        saveInputs(MelonWatchdogService.MODE_PLAYER)
        saveInputs(MelonWatchdogService.MODE_MUSIC_WAVE)
    }

    private fun buildStatusCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeBox("#FFFFFF", "#E5E7EB", 14, 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        runBadge = TextView(this).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val dm = resources.displayMetrics
        resBadge = TextView(this).apply {
            text = "${dm.widthPixels} × ${dm.heightPixels}"
            textSize = 11f
            setTextColor(Color.parseColor("#9CA3AF"))
        }

        topRow.addView(runBadge)
        topRow.addView(spacer)
        topRow.addView(resBadge)

        statusLine = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#374151"))
            setPadding(0, dp(10), 0, dp(12))
        }

        val permRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnAccPill = TextView(this).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        btnOverlayPill = TextView(this).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
            }
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        permRow.addView(btnAccPill)
        permRow.addView(btnOverlayPill)

        card.addView(topRow)
        card.addView(statusLine)
        card.addView(permRow)
        return card
    }

    private fun buildGeminiKeyCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeBox("#FFFFFF", "#E5E7EB", 14, 1)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }

        val title = TextView(this).apply {
            text = "보안문자 AI 인식 (Gemini)"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#374151"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        apiKeyBadge = TextView(this).apply {
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }

        topRow.addView(title)
        topRow.addView(apiKeyBadge)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        apiKeyBlindView = TextView(this).apply {
            text = "••••••••••••••••••••••••"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4B5563"))
            background = makeBox("#F3F4F6", "#E5E7EB", 10, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }

        apiKeyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Gemini API 키 붙여넣기"
            textSize = 13f
            setTextColor(Color.parseColor("#111827"))
            setHintTextColor(Color.parseColor("#9CA3AF"))
            background = makeBox("#F9FAFB", "#D1D5DB", 10, 1)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }

        btnKeyAction = createStyledButton(
            text = "저장",
            fillHex = "#111827",
            strokeHex = null,
            textHex = "#FFFFFF"
        ).apply {
            textSize = 12.5f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                if (!isEditingApiKey) {
                    setApiKeyEditMode(editing = true, clearText = true)
                    apiKeyInput.requestFocus()
                } else {
                    verifyAndSaveGeminiKey(apiKeyInput.text.toString().trim())
                }
            }
        }

        btnKeyCancel = createStyledButton(
            text = "취소",
            fillHex = "#FFFFFF",
            strokeHex = "#D1D5DB",
            textHex = "#4B5563"
        ).apply {
            textSize = 12.5f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(6)
            }
            setOnClickListener {
                setApiKeyEditMode(editing = false, clearText = true)
            }
        }

        inputRow.addView(apiKeyBlindView)
        inputRow.addView(apiKeyInput)
        inputRow.addView(btnKeyAction)
        inputRow.addView(btnKeyCancel)

        card.addView(topRow)
        card.addView(inputRow)

        val hasSavedKey = MelonWatchdogService.getGeminiApiKey(this).isNotEmpty()
        setApiKeyEditMode(editing = !hasSavedKey, clearText = true)
        return card
    }

    private fun setApiKeyEditMode(editing: Boolean, clearText: Boolean) {
        isEditingApiKey = editing
        val hasSavedKey = MelonWatchdogService.getGeminiApiKey(this).isNotEmpty()

        if (clearText) {
            apiKeyInput.setText("")
        }

        if (editing) {
            apiKeyBlindView.visibility = View.GONE
            apiKeyInput.visibility = View.VISIBLE
            btnKeyAction.text = "저장"
            btnKeyAction.background = makeBox("#111827", null, 10, 0)
            btnKeyAction.setTextColor(Color.parseColor("#FFFFFF"))
            btnKeyCancel.visibility = if (hasSavedKey) View.VISIBLE else View.GONE
        } else {
            apiKeyInput.visibility = View.GONE
            apiKeyBlindView.visibility = View.VISIBLE
            btnKeyAction.text = "수정"
            btnKeyAction.background = makeBox("#FFFFFF", "#D1D5DB", 10, 1)
            btnKeyAction.setTextColor(Color.parseColor("#111827"))
            btnKeyCancel.visibility = View.GONE
        }
        refreshApiKeyBadge()
    }

    private fun verifyAndSaveGeminiKey(rawKey: String) {
        if (rawKey.isEmpty()) {
            MelonWatchdogService.saveGeminiApiKey(this, "")
            setApiKeyEditMode(editing = true, clearText = true)
            Toast.makeText(this, "API 키를 삭제했습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        btnKeyAction.isEnabled = false
        btnKeyCancel.isEnabled = false
        btnKeyAction.text = "확인 중"

        Thread {
            var isValid = false
            var failReason = ""
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_VERIFY_MODEL?key=$rawKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) {
                    isValid = true
                } else {
                    failReason = "HTTP $code"
                }
            } catch (e: Exception) {
                failReason = e.javaClass.simpleName
            }

            runOnUiThread {
                btnKeyAction.isEnabled = true
                btnKeyCancel.isEnabled = true
                if (isValid) {
                    MelonWatchdogService.saveGeminiApiKey(this, rawKey)
                    setApiKeyEditMode(editing = false, clearText = true)
                    Toast.makeText(this, "API 키 확인 완료! 보안을 위해 블라인드 처리했습니다.", Toast.LENGTH_SHORT).show()
                } else {
                    btnKeyAction.text = "저장"
                    refreshApiKeyBadge()
                    Toast.makeText(this, "API 키 확인 실패 ($failReason). 키를 다시 확인해 주세요.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun refreshApiKeyBadge() {
        val saved = MelonWatchdogService.getGeminiApiKey(this).isNotEmpty()
        if (saved && !isEditingApiKey) {
            apiKeyBadge.text = "정상 · 블라인드"
            apiKeyBadge.setTextColor(Color.parseColor("#15803D"))
            apiKeyBadge.background = makeBox("#DCFCE7", null, 8, 0)
        } else if (saved && isEditingApiKey) {
            apiKeyBadge.text = "키 수정 중"
            apiKeyBadge.setTextColor(Color.parseColor("#B45309"))
            apiKeyBadge.background = makeBox("#FEF3C7", null, 8, 0)
        } else {
            apiKeyBadge.text = "미설정"
            apiKeyBadge.setTextColor(Color.parseColor("#6B7280"))
            apiKeyBadge.background = makeBox("#F3F4F6", null, 8, 0)
        }
    }

    private fun buildTopTabBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = makeBox("#ECEEF2", null, 12, 0)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        tabPlayerBtn = createTabItem("플레이어") { applySelectedTab(TAB_PLAYER) }
        tabWaveBtn = createTabItem("뮤직웨이브") { applySelectedTab(TAB_WAVE) }
        tabLogBtn = createTabItem("로그") { applySelectedTab(TAB_LOG) }

        bar.addView(tabPlayerBtn)
        bar.addView(tabWaveBtn)
        bar.addView(tabLogBtn)
        return bar
    }

    private fun createTabItem(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun buildModePanel(
        mode: String,
        hintDesc: String,
        startBtnLabel: String
    ): LinearLayout {
        val isWave = (mode == MelonWatchdogService.MODE_MUSIC_WAVE)
        val keyPrefix = if (isWave) "wave" else "player"

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeBox("#FFFFFF", "#E5E7EB", 14, 1)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val infoText = TextView(this).apply {
            text = hintDesc
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, 0, 0, dp(14))
        }
        card.addView(infoText)

        card.addView(createFieldLabel("랜덤 지연 범위 (초, 최소 5초)"))
        val delayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val minInput = createNumberInput(
            prefs.getInt("${keyPrefix}_min_delay", 15).toString(),
            "최소 (초)"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        val maxInput = createNumberInput(
            prefs.getInt("${keyPrefix}_max_delay", 45).toString(),
            "최대 (초)"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
            }
        }
        delayRow.addView(minInput)
        delayRow.addView(maxInput)
        card.addView(delayRow)

        card.addView(createFieldLabel("상태 점검 주기 (초, 권장 10초 · 2회 연속 무음 시 판정)"))
        val intervalEdit = createNumberInput(
            prefs.getInt("${keyPrefix}_interval", 10).toString(),
            "점검 주기 (초)"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        card.addView(intervalEdit)

        card.addView(createFieldLabel("보조 터치 좌표 X / Y (선택, 기본 0)"))
        val coordRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val xEdit = createNumberInput(
            prefs.getInt("${keyPrefix}_x", 0).toString(),
            "X 좌표"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }
        val yEdit = createNumberInput(
            prefs.getInt("${keyPrefix}_y", 0).toString(),
            "Y 좌표"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
            }
        }
        coordRow.addView(xEdit)
        coordRow.addView(yEdit)
        card.addView(coordRow)

        if (isWave) {
            wMinDelay = minInput
            wMaxDelay = maxInput
            wInterval = intervalEdit
            wX = xEdit
            wY = yEdit
        } else {
            pMinDelay = minInput
            pMaxDelay = maxInput
            pInterval = intervalEdit
            pX = xEdit
            pY = yEdit
        }

        val btnStart = createStyledButton(
            text = startBtnLabel,
            fillHex = "#111827",
            strokeHex = null,
            textHex = "#FFFFFF"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener { startWatchdogForMode(mode) }
        }

        val subActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val btnTest = createStyledButton(
            text = "즉시 테스트",
            fillHex = "#FFFFFF",
            strokeHex = "#D1D5DB",
            textHex = "#111827"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { runImmediateTestForMode(mode) }
        }

        val btnStop = createStyledButton(
            text = "감시 중지",
            fillHex = "#FEF2F2",
            strokeHex = "#FECACA",
            textHex = "#DC2626"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
            }
            setOnClickListener {
                stopService(Intent(this@MainActivity, MelonWatchdogService::class.java))
                Toast.makeText(this@MainActivity, "감시를 중지했습니다.", Toast.LENGTH_SHORT).show()
                refreshStatusAndLogs()
            }
        }

        subActionRow.addView(btnTest)
        subActionRow.addView(btnStop)

        container.addView(card)
        container.addView(btnStart)
        container.addView(subActionRow)
        return container
    }

    private fun buildLogPanel(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val ewmaCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeBox("#FFFFFF", "#E5E7EB", 14, 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val ewmaHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val ewmaLabel = TextView(this).apply {
            text = "EWMA 간격 학습 상태"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#374151"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnResetEwma = TextView(this).apply {
            text = "학습 초기화"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4B5563"))
            background = makeBox("#F3F4F6", "#D1D5DB", 8, 1)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                MelonWatchdogService.resetEwma(this@MainActivity)
                refreshStatusAndLogs()
                Toast.makeText(this@MainActivity, "EWMA 학습 데이터를 초기화했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        ewmaHeader.addView(ewmaLabel)
        ewmaHeader.addView(btnResetEwma)

        ewmaText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#111827"))
        }
        ewmaCard.addView(ewmaHeader)
        ewmaCard.addView(ewmaText)

        val logCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeBox("#FFFFFF", "#E5E7EB", 14, 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        logCard.addView(createFieldLabel("실행 로그 (최신순, 최대 60건)"))

        logConsoleText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#374151"))
            background = makeBox("#F9FAFB", "#E5E7EB", 10, 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minHeight = dp(240)
        }
        logCard.addView(logConsoleText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnRefresh = createStyledButton(
            text = "새로고침",
            fillHex = "#FFFFFF",
            strokeHex = "#D1D5DB",
            textHex = "#111827"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { refreshStatusAndLogs() }
        }
        val btnClear = createStyledButton(
            text = "로그 지우기",
            fillHex = "#FEF2F2",
            strokeHex = "#FECACA",
            textHex = "#DC2626"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
            }
            setOnClickListener {
                MelonWatchdogService.clearLogs(this@MainActivity)
                refreshStatusAndLogs()
                Toast.makeText(this@MainActivity, "로그를 초기화했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        btnRow.addView(btnRefresh)
        btnRow.addView(btnClear)

        container.addView(ewmaCard)
        container.addView(logCard)
        container.addView(btnRow)
        return container
    }

    private fun applySelectedTab(tabIndex: Int) {
        selectedTab = tabIndex
        prefs.edit().putInt("last_selected_tab", tabIndex).apply()

        styleTabButton(tabPlayerBtn, tabIndex == TAB_PLAYER)
        styleTabButton(tabWaveBtn, tabIndex == TAB_WAVE)
        styleTabButton(tabLogBtn, tabIndex == TAB_LOG)

        playerPanel.visibility = if (tabIndex == TAB_PLAYER) View.VISIBLE else View.GONE
        wavePanel.visibility = if (tabIndex == TAB_WAVE) View.VISIBLE else View.GONE
        logPanel.visibility = if (tabIndex == TAB_LOG) View.VISIBLE else View.GONE

        if (tabIndex == TAB_LOG) {
            refreshStatusAndLogs()
        }
    }

    private fun styleTabButton(view: TextView, active: Boolean) {
        if (active) {
            view.background = makeBox("#FFFFFF", "#E5E7EB", 9, 1)
            view.setTextColor(Color.parseColor("#111827"))
            view.setTypeface(null, Typeface.BOLD)
        } else {
            view.background = null
            view.setTextColor(Color.parseColor("#6B7280"))
            view.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun saveInputs(mode: String): Config {
        val isWave = (mode == MelonWatchdogService.MODE_MUSIC_WAVE)
        val keyPrefix = if (isWave) "wave" else "player"
        val minEdit = if (isWave) wMinDelay else pMinDelay
        val maxEdit = if (isWave) wMaxDelay else pMaxDelay
        val intEdit = if (isWave) wInterval else pInterval
        val xEdit = if (isWave) wX else pX
        val yEdit = if (isWave) wY else pY

        val minSec = (minEdit.text.toString().toIntOrNull() ?: 15).coerceAtLeast(5)
        val maxSec = (maxEdit.text.toString().toIntOrNull() ?: 45).coerceAtLeast(minSec)
        val intervalSec = (intEdit.text.toString().toIntOrNull() ?: 10).coerceAtLeast(2)
        val fx = (xEdit.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
        val fy = (yEdit.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)

        prefs.edit()
            .putInt("${keyPrefix}_min_delay", minSec)
            .putInt("${keyPrefix}_max_delay", maxSec)
            .putInt("${keyPrefix}_interval", intervalSec)
            .putInt("${keyPrefix}_x", fx)
            .putInt("${keyPrefix}_y", fy)
            .apply()

        return Config(minSec, maxSec, intervalSec, fx, fy)
    }

    private fun startWatchdogForMode(mode: String) {
        val cfg = saveInputs(mode)
        val intent = Intent(this, MelonWatchdogService::class.java).apply {
            putExtra(MelonWatchdogService.EXTRA_MODE, mode)
            putExtra(MelonWatchdogService.EXTRA_MIN_DELAY_SEC, cfg.minDelay)
            putExtra(MelonWatchdogService.EXTRA_MAX_DELAY_SEC, cfg.maxDelay)
            putExtra(MelonWatchdogService.EXTRA_INTERVAL_SEC, cfg.interval)
            putExtra(MelonWatchdogService.EXTRA_FALLBACK_X, cfg.x)
            putExtra(MelonWatchdogService.EXTRA_FALLBACK_Y, cfg.y)
        }
        ContextCompat.startForegroundService(this, intent)
        val label = MelonWatchdogService.modeLabel(mode)
        Toast.makeText(this, "$label 감시 시작 (${cfg.minDelay}~${cfg.maxDelay}초)", Toast.LENGTH_SHORT).show()
        refreshStatusAndLogs()
    }

    private fun runImmediateTestForMode(mode: String) {
        val cfg = saveInputs(mode)
        val acc = MelonAccessibilityService.instance
        if (acc == null) {
            Toast.makeText(this, "상단의 '접근성' 권한을 먼저 허용해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        val label = MelonWatchdogService.modeLabel(mode)
        MelonWatchdogService.appendLog(this, "[$label] 즉시 동작 테스트 실행")
        Toast.makeText(this, "$label 모드로 즉시 테스트를 실행합니다...", Toast.LENGTH_SHORT).show()

        acc.launchMelonAndClickBottomPlay(mode, cfg.x, cfg.y) { msg ->
            MelonWatchdogService.appendLog(this, "[테스트 결과] $msg")
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshStatusAndLogs()
            }
        }
    }

    private fun refreshStatusAndLogs() {
        val running = MelonWatchdogService.isRunning
        val activeLabel = MelonWatchdogService.modeLabel(MelonWatchdogService.activeMode)

        if (running) {
            runBadge.text = "감시 중 · $activeLabel"
            runBadge.setTextColor(Color.parseColor("#15803D"))
            runBadge.background = makeBox("#DCFCE7", null, 8, 0)
        } else {
            runBadge.text = "대기 중"
            runBadge.setTextColor(Color.parseColor("#4B5563"))
            runBadge.background = makeBox("#F3F4F6", null, 8, 0)
        }

        statusLine.text = MelonWatchdogService.lastStatusText

        val accOk = MelonAccessibilityService.instance != null
        btnAccPill.text = if (accOk) "접근성 · 허용됨" else "접근성 · 미허용"
        btnAccPill.setTextColor(Color.parseColor(if (accOk) "#047857" else "#DC2626"))
        btnAccPill.background = makeBox(
            if (accOk) "#ECFDF5" else "#FEF2F2",
            if (accOk) "#A7F3D0" else "#FECACA",
            10,
            1
        )

        val overlayOk = Settings.canDrawOverlays(this)
        btnOverlayPill.text = if (overlayOk) "오버레이 · 허용됨" else "오버레이 · 미허용"
        btnOverlayPill.setTextColor(Color.parseColor(if (overlayOk) "#047857" else "#DC2626"))
        btnOverlayPill.background = makeBox(
            if (overlayOk) "#ECFDF5" else "#FEF2F2",
            if (overlayOk) "#A7F3D0" else "#FECACA",
            10,
            1
        )

        refreshApiKeyBadge()
        ewmaText.text = MelonWatchdogService.ewmaSummaryText
        logConsoleText.text = MelonWatchdogService.getLogs(this)
    }

    private fun createFieldLabel(label: String): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#374151"))
            setPadding(0, 0, 0, dp(6))
        }
    }

    private fun createNumberInput(initial: String, hintText: String): EditText {
        return EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = hintText
            setText(initial)
            textSize = 14f
            setTextColor(Color.parseColor("#111827"))
            setHintTextColor(Color.parseColor("#9CA3AF"))
            background = makeBox("#F9FAFB", "#D1D5DB", 10, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isSingleLine = true
        }
    }

    private fun createStyledButton(
        text: String,
        fillHex: String,
        strokeHex: String?,
        textHex: String
    ): Button {
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            stateListAnimator = null
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textHex))
            background = makeBox(fillHex, strokeHex, 12, if (strokeHex != null) 1 else 0)
            setPadding(dp(12), dp(13), dp(12), dp(13))
            minHeight = 0
            minimumHeight = 0
        }
    }

    private fun makeBox(
        fillHex: String,
        strokeHex: String?,
        radiusDp: Int,
        strokeDp: Int
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeDp > 0) {
                setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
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
