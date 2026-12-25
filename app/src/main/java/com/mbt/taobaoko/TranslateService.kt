package com.mbt.taobaoko

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * 대상 앱(첫 화면에서 고른 앱, 기본 타오바오·징동)이 앞에 있을 때 '한'·'영' 버튼 표시.
 * - '한' 탭: 번역 켜기/끄기. '한' 꾹 누르기: 버튼 위치 이동('영' 버튼 함께 이동).
 * - '영' 탭: 입력창에 적은 한글을 영어로 번역해 바로 교체(실패 시 클립보드 복사).
 * - 키보드(IME) 영역은 번역 오버레이에서 제외.
 * - 화면을 터치하거나 스크롤하면 번역 상자를 바로 숨기고, 멈추면 화면을 확인해
 *   그대로인 것은 바로 되살리고 새 글만 번역. 앱·창이 바뀌면 항목을 버림.
 * - 상자는 remove() 의 이유(터치·창 바뀜·글 바뀜·끄기)로만 없앰. 앱 이벤트만 왔거나
 *   확인에 실패하면('모름') 그대로 두고 다시 확인.
 */
class TranslateService : AccessibilityService() {
    companion object {
        // 버튼이 뜨는 앱. 첫 화면에서 고름. 고른 적이 없으면 타오바오·징동
        val DEFAULT_TARGETS = setOf("com.taobao.taobao", "com.jingdong.app.mall")
        const val KEY_TARGETS = "targets"
        @Volatile var targets: Set<String> = DEFAULT_TARGETS

        fun loadTargets(prefs: android.content.SharedPreferences) {
            targets = prefs.getStringSet(KEY_TARGETS, null)?.toSet() ?: DEFAULT_TARGETS
        }
        @Volatile var running = false
        @Volatile var lastStatus = "아직 실행 기록 없음" // 앱 첫 화면에 표시
        const val PREFS = "settings"

        // 진단용: adb logcat -s tbko (이벤트 종류·숫자만, 화면 글은 남기지 않음)
        fun log(line: String) {
            android.util.Log.d("tbko", line)
        }
        private const val SETTLE_MS = 250L // 마지막 움직임 뒤 이만큼 조용하면 다시 번역 (스크롤 이벤트 간격 0.1초보다 길게)
        const val KEY_USER_OFF = "userOff" // '한' 버튼으로 직접 끔. 다시 켤 때까지 자동 번역이 켜지 않음
        const val KEY_AUTO = "auto" // 앱 열면 바로 번역 + 화면 바뀌면 다시 번역
        const val KEY_ONLINE = "online" // 고품질 온라인 번역 우선 사용
        const val KEY_GEMINI = "geminiKey"
        private const val CHECK_MS = 300L // 마지막 '내용 바뀜' 뒤 이만큼 조용하면 화면 확인
        private const val CHECK_MAX_MS = 1000L // 소식이 계속 와도 이 안에는 확인
        private const val CHECK_GAP_MS = 800L // 확인 사이 최소 간격
        private const val REREAD_GAP_MS = 3000L // 작은 자동 변화로 다시 읽는 최소 간격
        private const val BLIND_MS = 1000L // 새 상자가 다른 항목을 가리면 이 뒤에 다시 읽어 가린 기준을 잡음
        private const val NO_REPLY = -1 // 창 캡처 콜백이 안 옴
        private const val TOUCH_SCROLL_MS = 1500L // 터치 뒤 이 안의 스크롤은 사용자 것
        private const val SCROLL_CHAIN_MS = 300L // 사용자 스크롤에 이 간격으로 이어지면 사용자 것
        private const val SCROLL_CHAIN_MAX_MS = 4000L // 이어짐은 터치 뒤 이 안에서만
        private const val UNKNOWN_MS = 300L // 앞 앱을 모르면 이 뒤에 다시 보고, 그래도 모르면 아닌 것으로 침
        private val digits = Regex("[0-9]+")

        // 진단용: 상자를 없앤(또는 '모름'이라 둔) 이유별 횟수와 최근 10건. 화면 글은 남기지 않음. 주 스레드에서만 씀
        private val hideCounts = LinkedHashMap<String, Int>()
        private val hideRecent = ArrayDeque<String>()

        /** count 는 사라진 상자 수. 0 이면 횟수만 셈. */
        private fun noteHide(label: String, count: Int) {
            hideCounts[label] = (hideCounts[label] ?: 0) + 1
            log("숨김 $label $count")
            if (count <= 0) return
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date())
            hideRecent.addLast("$time $label ${count}개")
            while (hideRecent.size > 10) hideRecent.removeFirst()
        }

        fun hideReport(): String = if (hideCounts.isEmpty()) "숨김 기록: 없음" else
            "숨김 횟수: " + hideCounts.entries.joinToString(" · ") { "${it.key} ${it.value}" } +
                "\n최근 숨김:\n" + hideRecent.asReversed().joinToString("\n")
    }

    /** 상자를 없애는 이유. 이 넷 말고는 상자를 없애지 않음. */
    private enum class Reason { TOUCH, WINDOW, CHANGED, OFF }

    /** 화면을 차지한 맨 위 앱: 대상 앱 / 다른 앱 / 모름(창 목록·루트를 못 읽음). */
    private enum class Front { YES, NO, UNKNOWN }

    // desc: 화면에 안 보이는 설명 글(아이콘 버튼 등). 그 자리에 실제 글자가 찍혀 있을 때만 그림
    // anchor: 노드 칸 자리, ocr: OCR 로 확인한 글자
    private data class Src(
        val rect: Rect, val text: String, val desc: Boolean = false, val node: AccessibilityNodeInfo? = null,
        val anchor: Rect? = null, val ocr: Boolean = false, val masked: Boolean = false,
    )

    private lateinit var wm: WindowManager
    private lateinit var overlay: OverlayView
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams
    private lateinit var engButton: TextView
    private lateinit var engButtonLp: WindowManager.LayoutParams
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val rerun = Runnable { translateScreen(manual = false) }
    private val blindRead: Runnable = Runnable { readBlind() }
    private var lastBlind = 0L
    private var recognizerClient: TextRecognizer? = null
    private fun recognizer(): TextRecognizer = recognizerClient
        ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).also { recognizerClient = it }
    private var job: Job? = null // 화면 읽기(캡처·OCR·비교). 새로 시작하면 앞의 것은 취소
    private var runSeq = 0 // 마지막 화면 읽기 번호(진단 글을 옛 번역이 덮지 않게)
    private val translating = HashSet<String>() // 번역 중인 글자(key). 번역은 화면이 바뀌어도 취소하지 않음
    private var engJob: Job? = null
    private var on = false
    private var inTarget = false
    private val model = ScreenModel() // 지금 화면의 글자 항목과 번역
    private var windowPixels = false // 항목의 모습(서명)을 창 캡처로 만들었는지(전체 캡처와 비교하지 않음)
    private var lastCheck = 0L
    private var lastReread = 0L
    private var changedSince = 0L // 아직 확인 안 한 '내용 바뀜'이 처음 온 시각 (0 = 없음)
    private val pageCheck = Runnable { checkPageChanged() }
    private val frontCheck = Runnable { syncFront() }
    // 창 목록이 이벤트보다 늦게 바뀔 수 있어 잠시 뒤 한 번 더 봄
    private val lateCheck = Runnable { syncFront(); checkWindow() }
    private var unknownSince = 0L // 앞 앱을 모르기 시작한 시각 (0 = 앎)
    private var readFails = 0 // 화면 읽기가 연달아 '모름'으로 끝난 횟수
    private var emptyTree = false // 노드 확인이 빈 트리였음(한 번은 믿지 않음)
    private var popups = emptyList<Rect>() // 대상 앱의 떠 있는 작은 창 자리
    private var lastTouchAt = 0L
    private var lastScrollAt = 0L // 마지막 사용자 스크롤
    private var lastScrollSource: AccessibilityNodeInfo? = null
    private var runInfo = "" // 마지막 번역 결과
    // 실제 화면 크기 (displayMetrics는 접이식 등에서 실제와 달라 버튼이 화면 밖에 걸렸음)
    private val screenH get() = wm.currentWindowMetrics.bounds.height()
    private val screenW get() = wm.currentWindowMetrics.bounds.width()

    override fun onServiceConnected() {
        running = true
        loadTargets(prefs)
        Zh2Ko.useOnline = prefs.getBoolean(KEY_ONLINE, true)
        Zh2Ko.load(filesDir)
        Zh2Ko.setKey(prefs.getString(KEY_GEMINI, "").orEmpty())
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        overlay = OverlayView(this)
        wm.addView(overlay, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        })
        addButtons()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addButtons() {
        val dp = resources.displayMetrics.density
        val size = (44 * dp).toInt()
        button = TextView(this).apply {
            text = "한"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            visibility = View.GONE
        }
        // 기본 위치: 오른쪽 아래쪽(상단 탭과 안 겹치게). 꾹 눌러 끌면 그 자리 기억.
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // WATCH_OUTSIDE_TOUCH: 화면 다른 곳을 누르는 순간 ACTION_OUTSIDE 를 받음
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("btnX", screenW - size).coerceIn(0, screenW - size)
            y = prefs.getInt("btnY", screenH * 65 / 100).coerceIn(0, screenH - size)
        }

        engButton = TextView(this).apply {
            text = "영"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE0188038.toInt())
            }
            visibility = View.GONE
            setOnClickListener { convertInputKoToEn() }
        }
        val engLp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var dragging = false; var slopExceeded = false
        val enterDrag = Runnable {
            dragging = true
            button.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            button.scaleX = 1.18f
            button.scaleY = 1.18f
            button.alpha = 0.85f
        }

        button.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_OUTSIDE -> if (on && inTarget && !onEngButton(e)) {
                    lastTouchAt = SystemClock.uptimeMillis()
                    screenMoving()
                }
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y
                    dragging = false; slopExceeded = false
                    handler.removeCallbacks(enterDrag)
                    handler.postDelayed(enterDrag, longPressMs)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging) {
                        if (abs(dx) + abs(dy) > 10 * dp) {
                            slopExceeded = true
                            handler.removeCallbacks(enterDrag)
                        }
                    } else {
                        lp.x = (startX + dx.toInt()).coerceIn(0, screenW - size)
                        lp.y = (startY + dy.toInt()).coerceIn(0, screenH - size)
                        wm.updateViewLayout(button, lp)
                        syncEngButtonPos()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(enterDrag)
                    if (dragging) {
                        dragging = false
                        button.scaleX = 1f
                        button.scaleY = 1f
                        button.alpha = 1f
                        prefs.edit().putInt("btnX", lp.x).putInt("btnY", lp.y).apply()
                    } else if (e.action == MotionEvent.ACTION_UP && !slopExceeded) {
                        toggle()
                    }
                }
            }
            true
        }
        buttonLp = lp
        engButtonLp = engLp
        wm.addView(button, lp)
        wm.addView(engButton, engLp)
        syncEngButtonPos()
        paintButton()
    }

    /** '영' 버튼을 '한' 버튼 바로 위(위 공간이 좁으면 아래)에 맞춤. */
    private fun syncEngButtonPos() {
        val gap = (8 * resources.displayMetrics.density).toInt()
        val size = buttonLp.height
        val aboveY = buttonLp.y - size - gap
        val targetY = if (aboveY >= 0) aboveY else (buttonLp.y + size + gap).coerceAtMost(screenH - size)
        val targetX = buttonLp.x.coerceIn(0, screenW - size)
        if (engButtonLp.x != targetX || engButtonLp.y != targetY) {
            engButtonLp.x = targetX
            engButtonLp.y = targetY
            runCatching { wm.updateViewLayout(engButton, engButtonLp) }
        }
    }

    /** '영' 버튼을 누른 것은 화면 터치로 치지 않음. (다른 앱 위 터치는 좌표가 0,0 으로 옴) */
    private fun onEngButton(e: MotionEvent): Boolean {
        val p = IntArray(2)
        engButton.getLocationOnScreen(p)
        return Rect(p[0], p[1], p[0] + engButton.width, p[1] + engButton.height)
            .contains(e.rawX.toInt(), e.rawY.toInt())
    }

    /** 화면 크기가 바뀌어도(접기·회전) 버튼이 화면 밖에 걸리지 않게. */
    private fun keepButtonOnScreen() {
        val x = buttonLp.x.coerceIn(0, screenW - buttonLp.width)
        val y = buttonLp.y.coerceIn(0, screenH - buttonLp.height)
        if (x != buttonLp.x || y != buttonLp.y) {
            buttonLp.x = x; buttonLp.y = y
            wm.updateViewLayout(button, buttonLp)
        }
        syncEngButtonPos()
    }

    /** 현재 떠 있는 키보드(IME) 창 영역. 없으면 null. */
    private fun imeRect(ws: List<AccessibilityWindowInfo> = windows): Rect? = ws
        .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        ?.let { w -> Rect().also { w.getBoundsInScreen(it) }.takeIf { !it.isEmpty } }

    private fun updateImeMask(ws: List<AccessibilityWindowInfo> = windows) {
        overlay.setExcludeRects(excludedRects(ws))
    }

    private fun paintButton() {
        (button.background as GradientDrawable).setColor(if (on) 0xE01E6FE8.toInt() else 0xB0606060.toInt())
    }

    private fun toggle() {
        on = !on
        prefs.edit().putBoolean(KEY_USER_OFF, !on).apply()
        paintButton()
        if (on) translateScreen(manual = true) else clear(Reason.OFF, "off")
    }

    /** 현재 포커스된(또는 화면에 보이는) 입력창의 한글을 영어로 번역해 바꿈. */
    private fun convertInputKoToEn() {
        if (engJob?.isActive == true) return
        engJob = scope.launch {
            engButton.text = "…"
            try {
                val node = findEditableNode()
                if (node == null) {
                    Toast.makeText(this@TranslateService, "입력창을 찾지 못했습니다", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val raw = node.text?.toString()?.trim().orEmpty()
                val hint = node.hintText?.toString()?.trim().orEmpty()
                if (raw.isEmpty() || (hint.isNotEmpty() && raw == hint)) {
                    Toast.makeText(this@TranslateService, "입력창에 바꿀 글자가 없습니다", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (!hasKorean(raw)) {
                    Toast.makeText(this@TranslateService, "입력창에 한글이 없습니다", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                Zh2Ko.useOnline = prefs.getBoolean(KEY_ONLINE, true)
                if (!Zh2Ko.useOnline && !Ko2En.isReady()) {
                    engButton.text = "↓"
                    Toast.makeText(this@TranslateService, "영어 번역 모델 받는 중…", Toast.LENGTH_LONG).show()
                    Ko2En.download()
                    engButton.text = "…"
                }
                val en = Ko2En.translate(raw).trim()
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, en)
                }
                val replaced = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (replaced) {
                    Toast.makeText(this@TranslateService, "영어 변환: $en", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ko2en", en))
                    Toast.makeText(this@TranslateService, "영어 복사됨(붙여넣기): $en", Toast.LENGTH_LONG).show()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@TranslateService, "영어 변환 실패: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                engButton.text = "영"
            }
        }
    }

    /** 입력 포커스가 있는 편집 칸을 우선 찾고, 없으면 한글이 적힌 편집 칸을 찾음. */
    private fun findEditableNode(): AccessibilityNodeInfo? {
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }?.let { return it }
        val root = targetRoot(floating = true) ?: return null
        var focusedEditable: AccessibilityNodeInfo? = null
        var koreanEditable: AccessibilityNodeInfo? = null
        var anyEditable: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            if (n.isEditable) {
                if (n.isFocused && focusedEditable == null) focusedEditable = n
                val t = n.text?.toString()?.trim()
                val h = n.hintText?.toString()?.trim()
                if (!t.isNullOrEmpty() && t != h && hasKorean(t) && koreanEditable == null) koreanEditable = n
                if (anyEditable == null) anyEditable = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(root)
        return focusedEditable ?: koreanEditable ?: anyEditable
    }

    @Volatile private var lastMoveAt = 0L // 마지막 터치·스크롤 시각: 움직이는 중엔 무거운 확인을 안 함
    private var lastImeAt = 0L
    @Volatile private var runMoveAt = 0L // 이번 번역을 시작할 때의 lastMoveAt
    /** 화면 좌표 2dp. 이 안의 차이는 같은 자리. */
    private val tolerance get() = (2 * resources.displayMetrics.density).toInt()
    /** 원문 아래 주석이 차지하는 높이(대략). */
    private val notePad get() = (28 * resources.displayMetrics.density).toInt()

    /** 번역을 시작한 뒤 움직임이 있었으면 true: 낡은 결과라 화면에 띄우지 않고 버림(rerun 이 새로 번역함). */
    private fun staleResult(): Boolean = lastMoveAt != runMoveAt

    /** 번역 끄기·앱 전환: 예약·읽기를 멈추고 항목까지 버림. */
    private fun clear(reason: Reason, detail: String) {
        handler.removeCallbacks(rerun)
        handler.removeCallbacks(blindRead)
        handler.removeCallbacks(pageCheck)
        changedSince = 0L
        readFails = 0
        job?.cancel()
        button.text = "한"
        remove(reason, detail)
    }

    /**
     * 상자를 없애는 하나뿐인 길.
     * WINDOW·OFF: 항목까지 버림(늦게 온 번역은 화면에 안 뜸).
     * TOUCH·CHANGED: 항목은 남기고 숨김(다시 확인한 뒤에만 되살림). only 면 그 항목만, area 면 걸친 것만, 둘 다 없으면 전부.
     */
    private fun remove(reason: Reason, detail: String, area: Rect? = null, only: List<ScreenItem>? = null) {
        val before = overlay.shown.size
        when {
            reason == Reason.WINDOW || reason == Reason.OFF -> {
                model.clear()
                overlay.show(emptyList())
            }
            only != null -> {
                only.forEach { it.hidden = true }
                val ids = only.mapTo(HashSet()) { it.id }
                overlay.show(overlay.shown.filter { it.id !in ids }, model.items.map { it.rect })
            }
            else -> {
                overlay.hide(area, notePad)
                for (m in model.items) if (area == null || OverlayView.touches(m.rect, area, notePad)) m.hidden = true
            }
        }
        noteHide("$reason/$detail", before - overlay.shown.size)
    }

    /** 터치·사용자 스크롤: 상자를 바로 숨기고, 조용해지면 화면 확인. 움직이는 동안은 계속 미뤄짐. */
    private fun screenMoving(area: Rect? = null, detail: String = "touch") {
        lastMoveAt = SystemClock.uptimeMillis()
        readFails = 0
        remove(Reason.TOUCH, detail, area)
        rereadNow(SETTLE_MS)
    }

    /** 읽는 중이던 것을 버리고 wait 뒤에 다시 읽음. */
    private fun rereadNow(wait: Long) {
        handler.removeCallbacks(rerun)
        job?.cancel()
        button.text = "한"
        handler.postDelayed(rerun, wait)
    }

    /** 상자를 둔 채 다시 읽기. 앱이 계속 바뀌어도 REREAD_GAP_MS 에 한 번만. */
    private fun rereadLater(wait: Long) {
        if (handler.hasCallbacks(rerun)) return
        val now = SystemClock.uptimeMillis()
        val delayMs = maxOf(wait, lastReread + REREAD_GAP_MS - now)
        lastReread = now + delayMs
        handler.postDelayed(rerun, delayMs)
    }

    /**
     * 전체 캡처를 쓰는 동안: 새로 그린 상자가 다른 글을 가렸거나(가린 기준이 아직 없음),
     * 캡처 때 있던 상자가 사라져 가렸던 자리가 드러났으면 상자를 둔 채 한 번 더 읽음.
     */
    private fun checkBlind(shot: List<OverlayView.Box> = emptyList()) {
        if (windowPixels || handler.hasCallbacks(blindRead)) return
        val boxes = overlay.drawnBoxes()
        val fresh = model.items.any { m ->
            if (m.node != null || m.hidden) return@any false
            val cover = ScreenModel.covering(m.rect, boxes)
            cover.isNotEmpty() && m.under?.boxes != cover
        }
        val revealed = shot.any { old -> boxes.none { it.rect == old.rect } }
        if (!fresh && !revealed) return
        val now = SystemClock.uptimeMillis()
        handler.postDelayed(blindRead, maxOf(BLIND_MS, lastBlind + REREAD_GAP_MS - now))
    }

    private fun readBlind() {
        if (!on || !inTarget || handler.hasCallbacks(rerun)) return
        if (job?.isActive == true) {
            handler.postDelayed(blindRead, BLIND_MS)
            return
        }
        lastBlind = SystemClock.uptimeMillis()
        translateScreen(manual = false)
    }

    /** 화면을 못 읽음('모름'): 상자는 두고 두 번까지만 다시 시도. */
    private fun retryRead() {
        if (++readFails <= 2 && !handler.hasCallbacks(rerun)) handler.postDelayed(rerun, 500L * readFails)
    }

    /** 앞 앱을 확인해 버튼·번역 상태를 맞춤. 모름이 UNKNOWN_MS 넘게 이어지면 아닌 것으로 침. */
    private fun syncFront() {
        when (front()) {
            Front.YES -> { unknownSince = 0L; setInTarget(true) }
            Front.NO -> { unknownSince = 0L; setInTarget(false) }
            Front.UNKNOWN -> {
                val now = SystemClock.uptimeMillis()
                if (unknownSince == 0L) {
                    unknownSince = now
                    noteHide("모름/front", 0)
                }
                if (now - unknownSince >= UNKNOWN_MS) setInTarget(false)
                else if (!handler.hasCallbacks(frontCheck)) handler.postDelayed(frontCheck, UNKNOWN_MS)
            }
        }
    }

    private fun setInTarget(value: Boolean) {
        if (value == inTarget) return
        inTarget = value
        val vis = if (value) View.VISIBLE else View.GONE
        button.visibility = vis
        engButton.visibility = vis
        if (value) {
            keepButtonOnScreen()
            if (prefs.getBoolean(KEY_AUTO, true)) on = !prefs.getBoolean(KEY_USER_OFF, false)
            paintButton()
            if (on) rereadNow(300)
        } else {
            paintButton()
            clear(Reason.WINDOW, "app")
        }
    }

    /** 대상 앱의 맨 위 창이 항목을 읽은 창과 다르면 버리고 다시 읽음. */
    private fun checkWindow(ws: List<AccessibilityWindowInfo> = windows): Boolean {
        if (!on || !inTarget || front(ws) != Front.YES) return false
        val id = targetRoot(ws)?.windowId ?: return false
        if (id == -1 || model.items.none { it.windowId != id }) return false
        remove(Reason.WINDOW, "window")
        rereadNow(300)
        return true
    }

    /** 대상 앱의 작은 팝업이 뜨거나 닫히거나 옮겨지면 상자를 둔 채 다시 읽음. */
    private fun checkPopups(ws: List<AccessibilityWindowInfo> = windows) {
        val now = ws.filter { isFloating(it) && it.root?.packageName?.toString() in targets }.map { bounds(it) }
        if (now == popups) return
        popups = now
        if (on && inTarget) rereadLater(CHECK_MS)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val ws = windows
            updateImeMask(ws)
            syncFront()
            checkWindow(ws)
            checkPopups(ws)
            return
        }
        val pkg = e.packageName?.toString() ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                updateImeMask()
                // 우리 오버레이가 낸 소식만 무시. 우리 설정 화면으로 오면 번역을 지움
                if ((pkg == packageName && e.className?.toString() != MainActivity::class.java.name) || pkg == "com.android.systemui" || pkg == imePackage()) return
                log("창바뀜 ${pkg.substringAfterLast('.')} ${e.className?.toString()?.substringAfterLast('.')}")
                // 이벤트의 패키지·종류로는 지우지 않고 창 목록으로 확인
                syncFront()
                handler.removeCallbacks(lateCheck)
                handler.postDelayed(lateCheck, 500)
                handler.postDelayed(lateCheck, 1200)
                if (!on || !inTarget || checkWindow()) return
                if (model.items.isEmpty()) {
                    if (job?.isActive != true && !handler.hasCallbacks(rerun)) handler.postDelayed(rerun, 300)
                } else if (pkg in targets) requestPageCheck()
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (pkg in targets && on) onScrolled(e)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (pkg in targets) {
                if (!inTarget && !handler.hasCallbacks(frontCheck)) handler.postDelayed(frontCheck, UNKNOWN_MS)
                if (!on) return
                val now = SystemClock.uptimeMillis()
                // 스크롤 중엔 이 소식이 쏟아져 주 처리 줄을 막고 터치 처리가 밀림 → 확인은 조용해진 뒤
                if (now - lastMoveAt >= 700 && now - lastImeAt > 200) {
                    lastImeAt = now
                    updateImeMask()
                }
                requestPageCheck()
            }
        }
    }

    /**
     * 스크롤 소식. 터치에 이어진 것만 사용자 스크롤로 봄. 배너 등 앱이 혼자 넘긴 것은 화면 확인만.
     * 예외: 큰 목록이 세로로 실제 움직였으면(터치 소식 없이도) 상자 자리가 틀리므로 숨김.
     */
    private fun onScrolled(e: AccessibilityEvent) {
        if (e.scrollDeltaX == 0 && e.scrollDeltaY == 0) return
        val now = SystemClock.uptimeMillis()
        val src = e.source
        val big = src != null && Rect().also { src.getBoundsInScreen(it) }.height() >= screenH * 0.4f
        val user = now - lastTouchAt < TOUCH_SCROLL_MS ||
            (now - lastScrollAt < SCROLL_CHAIN_MS && now - lastTouchAt < SCROLL_CHAIN_MAX_MS &&
                (big || (src != null && src == lastScrollSource)))
        if (user) {
            lastScrollAt = now
            lastScrollSource = src
            scrollArea(e)?.let { screenMoving(it, "scroll-user") }
        } else if (big && e.scrollDeltaY != 0 && e.scrollDeltaY != -1) {
            lastMoveAt = now
            remove(Reason.CHANGED, "scroll-list")
            rereadNow(SETTLE_MS)
        } else {
            noteHide("무시/scroll-app", 0)
            requestPageCheck()
        }
    }

    /** 사용자 스크롤로 숨길 영역. 무시할 작은 스크롤이면 null. */
    private fun scrollArea(e: AccessibilityEvent): Rect? {
        val all = Rect(0, 0, screenW, screenH)
        val src = e.source
        if (src != null) {
            val r = Rect().also { src.getBoundsInScreen(it) }
            // 너비는 보지 않음: 검색창 추천어처럼 넓고 낮은 칸이 혼자 넘어가며 번역을 계속 취소했음
            if (!r.isEmpty) {
                // 큰 목록: 목록 밖 머리글도 같이 움직일 수 있어 전부
                if (r.height() >= screenH * 0.4f) return all
                // 작은 목록(배너 등)은 지금 떠 있는 번역(원문 아래 두 줄까지)과 겹칠 때만, 그 칸만
                return r.takeIf { overlay.shown.any { OverlayView.touches(it.rect, r, notePad) } }
            }
        }
        // source가 비어 있어도 실제 이동량이 오면 큰 스크롤로 처리
        val hasDelta = (e.scrollDeltaX != -1 && e.scrollDeltaX != 0) || (e.scrollDeltaY != -1 && e.scrollDeltaY != 0)
        return all.takeIf { hasDelta || e.scrollY > 0 }
    }

    /** 마지막 소식 뒤에 화면 확인(계속 와도 CHECK_MAX_MS 안에는 함). */
    private fun requestPageCheck(wait: Long = CHECK_MS) {
        val now = SystemClock.uptimeMillis()
        if (changedSince == 0L) changedSince = now
        val delayMs = maxOf(minOf(wait, changedSince + CHECK_MAX_MS - now), lastCheck + CHECK_GAP_MS - now, 0L)
        handler.removeCallbacks(pageCheck)
        handler.postDelayed(pageCheck, delayMs)
    }

    /**
     * 캡처 없이 노드 글자로 화면 확인.
     * 떠 있는 항목의 글자·자리가 바뀌었으면 그 상자만 바로 숨김. 글자 구성이 크게 바뀌면 상자를 둔 채 다시 읽음.
     */
    private fun checkPageChanged() {
        changedSince = 0L
        if (!on) return
        // 읽는 중·읽기 직전이면 버리지 않고 뒤로 미룸
        if (job?.isActive == true || handler.hasCallbacks(rerun)) { requestPageCheck(); return }
        lastCheck = SystemClock.uptimeMillis()
        val ws = windows
        if (front(ws) != Front.YES) { syncFront(); return }
        if (checkWindow(ws)) return
        val root = targetRoot(ws) ?: return
        // 화면 글자 훑기는 오래 걸려 따로 함(주 처리 줄을 막으면 터치 처리가 늦어짐)
        val moveAt = lastMoveAt
        val run = runSeq
        scope.launch {
          try {
            val nodes = withContext(Dispatchers.Default) { collectNodes(root) }
            // 그 사이 움직였거나 화면을 새로 읽음
            if (moveAt != lastMoveAt || run != runSeq || !on) return@launch
            if (job?.isActive == true || handler.hasCallbacks(rerun)) { requestPageCheck(); return@launch }
            // 빈 트리는 잠깐 그럴 수 있어 한 번 더 확인한 뒤에 믿음
            if (nodes.isEmpty() && !emptyTree && model.items.any { it.node != null && !it.hidden }) {
                emptyTree = true
                requestPageCheck()
                return@launch
            }
            emptyTree = false
            val reread = hideChanged(nodes)
            // 숫자만 다른 글은 같은 글로 셈(카운트다운)
            val texts = nodes.map { it.text.replace(digits, "#") }.toSet()
            val shown = model.nodeTexts.map { it.replace(digits, "#") }.toSet()
            val auto = prefs.getBoolean(KEY_AUTO, true)
            val same = texts.count { it in shown }
            if (auto && (texts.isNotEmpty() || shown.isNotEmpty()) && same < maxOf(texts.size, shown.size) / 2) {
                log("페이지바뀜 판정 $same/${texts.size}/${shown.size}")
                rereadLater(CHECK_MS)
            } else if (auto && shown.size - same >= 4) {
                // 팝업 닫기처럼 번역해 둔 글 여러 개가 사라짐: 바뀐 항목만 갈아 끼움
                log("글 사라짐 ${shown.size - same}/${shown.size}")
                rereadLater(700)
            } else if (reread) {
                rereadLater(CHECK_MS)
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // 예외 하나로 접근성 서비스가 끝나지 않게 함
            log("페이지확인 오류 ${e.javaClass.simpleName}: ${e.message}")
          }
        }
    }

    /**
     * 떠 있는 노드 항목이 지금 노드와 다르면 그 상자만 숨김. 다시 읽어야 하면 true.
     * 숫자만 바뀐 글(남은 시간 등)은 번역문의 숫자를 그 자리에서 갈아 끼움.
     */
    private fun hideChanged(nodes: List<Src>): Boolean {
        val now = HashMap<Any, Src>()
        for (n in nodes) n.node?.let { now[it] = n }
        val gone = ArrayList<ScreenItem>()
        var renumbered = false
        for (m in model.items) {
            val node = m.node ?: continue
            val anchor = m.anchor ?: continue
            if (m.hidden) continue
            val fresh = now[node]
            val still = fresh != null && ScreenModel.near(fresh.rect, anchor, tolerance)
            val key = fresh?.let { ScreenModel.keyOf(it.text) }
            if (still && key == m.key) continue
            if (still && fresh != null && m.renumber(fresh.text)) renumbered = true else gone.add(m)
        }
        // 글·자리가 바뀐 것이 확인됐으므로 모습이 비슷해도 되살리지 않음
        gone.forEach { it.forget() }
        if (gone.isNotEmpty()) remove(Reason.CHANGED, "node", only = gone)
        if (renumbered) render()
        return gone.isNotEmpty()
    }

    private fun imePackage() =
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')

    /**
     * 화면 맨 위 대상 앱 창의 루트. floating 이면 작은 팝업 창도 봄.
     * (rootInActiveWindow는 '한' 버튼을 누른 직후 버튼 창을 가리킬 수 있어 쓰지 않음)
     */
    private fun targetRoot(ws: List<AccessibilityWindowInfo> = windows, floating: Boolean = false): AccessibilityNodeInfo? =
        ws.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (floating || !isFloating(it)) }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { w -> w.root?.takeIf { it.packageName?.toString() in targets } }

    private fun bounds(w: AccessibilityWindowInfo) = Rect().also { w.getBoundsInScreen(it) }

    /** 영상 창(PIP)·작은 팝업 창: 앞 앱으로 치지 않고, 그 자리는 번역에서 뺌. */
    private fun isFloating(w: AccessibilityWindowInfo) = w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
        (w.isInPictureInPictureMode || bounds(w).let { it.width().toLong() * it.height() * 3 < screenW.toLong() * screenH })

    /** 화면을 차지한 맨 위 앱 창이 대상 앱인지. */
    private fun front(ws: List<AccessibilityWindowInfo> = windows): Front {
        val top = ws.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !isFloating(it) }
            .maxByOrNull { it.layer }
        val pkg = top?.root?.packageName?.toString() ?: return Front.UNKNOWN
        return if (pkg in targets) Front.YES else Front.NO
    }

    /**
     * 번역하지 않을 영역: 키보드와 떠 있는 창.
     * 대상 앱의 작은 팝업은 창 캡처에 안 찍히므로, 창 캡처를 쓰는 동안에만 뺌(팝업이 있으면 전체 캡처로 바뀜).
     */
    private fun excludedRects(ws: List<AccessibilityWindowInfo> = windows): List<Rect> = listOfNotNull(imeRect(ws)) +
        ws.filter { isFloating(it) && (windowPixels || it.root?.packageName?.toString() !in targets) }.map { bounds(it) }

    /** 화면을 읽어 항목 모델과 비교. 같은 항목의 상자는 둔 채 바뀐 것만 갈아 끼움. */
    private fun translateScreen(manual: Boolean) {
        job?.cancel()
        handler.removeCallbacks(blindRead)
        runMoveAt = lastMoveAt
        val run = ++runSeq
        val ws0 = windows
        if (front(ws0) != Front.YES) {
            log("번역 안 함: 대상 앱이 앞에 없거나 모름")
            button.text = "한"
            syncFront() // 다른 앱이면 여기서 지움. 모름이면 상자를 둠
            if (inTarget) handler.postDelayed(rerun, UNKNOWN_MS)
            return
        }
        val started = SystemClock.uptimeMillis()
        log("번역 시작")
        updateImeMask(ws0)
        button.text = "…"
        job = scope.launch {
            var shotBmp: Bitmap? = null
            try {
                Zh2Ko.useOnline = prefs.getBoolean(KEY_ONLINE, true)
                if (!Zh2Ko.useOnline && !Zh2Ko.isReady()) {
                    button.text = "↓"
                    status("번역 모델 받는 중 (처음 한 번, 수십 MB)", toast = true)
                    try {
                        Zh2Ko.download()
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        status("번역 모델 받기 실패: 인터넷 확인 (${e.message})", toast = true)
                        return@launch
                    }
                    status("번역 모델 준비됨", toast = true)
                    button.text = "…"
                }
                val shot = capture()
                shotBmp = shot.bmp
                val tShot = SystemClock.uptimeMillis()
                // 캡처 방식이 바뀌면 옛 모습은 모르는 값으로 둠(같은 화면도 다를 수 있음)
                if (shot.bmp != null && shot.window != windowPixels) {
                    windowPixels = shot.window
                    model.items.forEach { it.forget() }
                }
                val ws = windows
                val excluded = excludedRects(ws) + shot.covers
                val statusBar = wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
                overlay.setExcludeRects(excluded)
                val root = targetRoot(ws)
                if (front(ws) != Front.YES || root == null) {
                    noteHide("모름/root", 0)
                    syncFront()
                    if (inTarget) retryRead()
                    return@launch
                }
                val windowId = root.windowId.takeIf { it != -1 } ?: model.items.firstOrNull()?.windowId ?: -1
                // 창이 바뀌었으면 옛 항목은 버림
                if (model.items.any { it.windowId != windowId }) remove(Reason.WINDOW, "window")
                // 화면 모습이 그대로인 자리는 노드·OCR 을 기다리지 않고 바로 되살림
                val restored = shot.bmp?.let { restoreSame(it, shot.x, shot.y, shot.boxes) } ?: 0
                val nodes = withContext(Dispatchers.Default) { collectNodes(root) }
                    .filter { it.rect.centerY() >= statusBar && excluded.none { x -> x.contains(it.rect.centerX(), it.rect.centerY()) } }
                val mode = if (shot.window) "창" else "전체(${shot.why})"
                val capture = shot.bmp?.let { ", $mode 캡처 ${it.width}x${it.height}/화면 ${screenW}x$screenH" }
                    ?: ", $mode 캡처 실패(코드 ${shot.error})"
                val bmp = shot.bmp
                // 캡처 실패는 '모름': 캡처로 확인했던 상자는 두고 다시 시도(계속 막힌 화면이면 글자 노드만 번역)
                if (bmp == null && model.items.any { it.signature != null && (!it.hidden || readFails < 2) }) {
                    if (!staleResult() && nodes.isNotEmpty()) hideChanged(nodes)
                    noteHide("모름/capture", 0)
                    status("${root.packageName}: 상자 유지$capture", toast = false)
                    retryRead()
                    return@launch
                }
                // 상자를 안 숨기고 캡처하므로, 글·자리가 바뀐 노드 상자는 OCR 전에 지움
                if (!staleResult() && nodes.isNotEmpty()) hideChanged(nodes)
                // 먼저: 전에 번역한 작은 글자 칸은 OCR을 기다리지 않고 바로 띄움(새 칸·자리가 바뀐 칸)
                val maxH = 48 * resources.displayMetrics.density
                showKnown(nodes.filter { !it.desc && it.rect.height() <= maxH })
                val tNodes = SystemClock.uptimeMillis()
                val old = model.items
                val (ocr, srcs, signs) = try {
                    val lines = bmp?.let { ocrLines(it, shot.x, shot.y) }
                    if (bmp != null && lines == null && model.items.isNotEmpty()) {
                        noteHide("모름/ocr", 0)
                        retryRead()
                        return@launch
                    }
                    val ocr = lines.orEmpty()
                        .filter { it.rect.centerY() >= statusBar && excluded.none { x -> x.contains(it.rect.centerX(), it.rect.centerY()) } }
                    // 우리 상자 위에서 읽은 줄은 표시해 둠(새 항목이 되지 않음)
                    val marked = ocr.map { if (ScreenModel.masked(it.rect, shot.boxes)) it.copy(masked = true) else it }
                    val srcs = merge(nodes, marked, hasShot = bmp != null)
                    val rects = old.map { it.rect } + srcs.map { it.rect }
                    val signs = withContext(Dispatchers.Default) {
                        val mask = shot.boxes.map { it.rect }
                        val looks = bmp?.let { b -> rects.associateWith { Signature.of(b, it, shot.x, shot.y, mask) } }.orEmpty()
                        // 상자에 걸친 자리는 찍힌 그대로의 모습도 만듦(상자 아래가 바뀌었는지 보는 값)
                        val raws = bmp?.let { b ->
                            rects.filter { ScreenModel.covering(it, shot.boxes).isNotEmpty() }
                                .associateWith { Signature.of(b, it, shot.x, shot.y) }
                        }.orEmpty()
                        looks to raws
                    }
                    Triple(ocr, srcs, signs)
                } finally {
                    bmp?.recycle()
                }
                val tOcr = SystemClock.uptimeMillis()
                if (staleResult()) { log("낡은 화면 버림"); return@launch }
                // 대상 창 위에 있는 다른 창(우리 상자 제외)
                val layer = ws.firstOrNull { it.id == windowId }?.layer
                val above = if (layer == null) emptyList() else ws
                    .filter { it.layer > layer && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                    .map { bounds(it) }
                val diff = model.update(
                    srcs.map { s -> Seen(s.rect, s.text, s.node, windowId, s.anchor, nodeOnly = !s.ocr, masked = s.masked) },
                    nodes.map { it.text }.toSet(),
                    windowId,
                    live = nodes.mapNotNull { n -> n.node?.let { it to (ScreenModel.keyOf(n.text) to n.rect) } }.toMap<Any, Pair<String, Rect>>(),
                    tolerance = tolerance,
                    close = (6 * resources.displayMetrics.density).toInt(),
                    now = signs.first,
                    keepable = { r -> r.centerY() >= statusBar && excluded.none { it.contains(r.centerX(), r.centerY()) } },
                    covered = { r -> above.any { Rect.intersects(it, r) } },
                    mask = shot.boxes,
                    raws = signs.second,
                )
                for (item in model.items) Zh2Ko.lookup(item.source)?.let {
                    item.offer(it.text, if (it.final) Level.FINAL else Level.DRAFT)
                }
                if (bmp != null) readFails = 0
                val newTexts = model.items.count { it.translation == null }
                val drawn = overlay.shown.map { it.id }.filter { it > 0 }
                render()
                val dropped = drawn.count { id -> overlay.shown.none { it.id == id } }
                if (dropped > 0) noteHide("${Reason.CHANGED}/reread", dropped)
                checkBlind(shot.boxes)
                // 전환 중인 화면을 보고 되살렸을 수 있어 잠시 뒤 노드로 한 번 더 확인
                requestPageCheck(600)
                log("단계 $mode 캡처 ${tShot - started} · 칸 ${tNodes - tShot} · OCR ${tOcr - tNodes}ms (새 글 $newTexts/${srcs.size})")
                log("비교 먼저 복원 $restored · 유지 ${diff.kept} · 이동 ${diff.moved} · 추가 ${diff.added} · 삭제 ${diff.removed}")
                val app = root.packageName
                var asked = 0
                var engines = "새 번역 없음"
                fun report(toast: Boolean) {
                    if (run != runSeq) return
                    status("$app: 글자 ${nodes.size} · OCR 줄 ${ocr.size} → 번역 ${overlay.shown.size}($engines)$capture" +
                        " · 먼저 복원 $restored · 유지 ${diff.kept} · 이동 ${diff.moved} · 추가 ${diff.added} · 삭제 ${diff.removed} · 요청 조각 $asked",
                        toast = toast)
                }
                val started2 = translatePending(onAsked = { asked = it; report(toast = false) }) {
                    engines = Zh2Ko.lastEngines
                    log("번역 끝 ${SystemClock.uptimeMillis() - started}ms")
                    report(toast = manual && overlay.shown.isEmpty())
                }
                if (!started2) report(toast = manual && overlay.shown.isEmpty() && model.items.none { it.key in translating })
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status("번역 실패: ${e.javaClass.simpleName} ${e.message}", toast = readFails == 0)
                noteHide("모름/error", 0)
                retryRead()
            } finally {
                shotBmp?.recycle()
                if (job === coroutineContext[Job]) updateButton(reading = false)
            }
        }
    }

    /**
     * 숨긴 항목 중 화면 모습이 마지막 확인 때와 거의 같은 것을 바로 되살림. 되살린 수.
     * 글자를 읽기 전이라 좁은 기준(same)을 씀.
     */
    private suspend fun restoreSame(bmp: Bitmap, x: Int, y: Int, boxes: List<OverlayView.Box>): Int {
        val items = model.items.filter { it.hidden && it.signature != null }
        if (items.isEmpty()) return 0
        val mask = boxes.map { it.rect }
        val now = withContext(Dispatchers.Default) { items.map { Signature.of(bmp, it.rect, x, y, mask) } }
        if (staleResult()) return 0
        var count = 0
        items.forEachIndexed { i, m ->
            val before = m.signature
            val after = now[i]
            if (before != null && after != null && before.same(after)) {
                m.hidden = false
                if (m.translation != null) count++
            }
        }
        if (count > 0) render()
        return count
    }

    /**
     * 사전·캐시에 있는 번역만 곧바로 띄움(OCR 안 기다림). 미리보기라 모델에는 안 넣고 id 는 음수.
     * 되살린 상자는 그대로 둠. 항목이 있는 자리에는 띄우지 않음(상자가 두 자리를 오가지 않게).
     */
    private fun showKnown(src: List<Src>) {
        val held = model.items
        val visible = overlayItems()
        val items = src.mapIndexedNotNull { i, s ->
            val taken = held.any { m ->
                val anchor = m.anchor
                (m.node == s.node && anchor != null && ScreenModel.near(s.rect, anchor, tolerance)) ||
                    Rect.intersects(m.rect, s.rect)
            }
            if (taken) return@mapIndexedNotNull null
            val t = Zh2Ko.lookup(s.text)?.text ?: return@mapIndexedNotNull null
            OverlayView.Item(-1 - i, s.rect, t)
        }
        if (items.isEmpty() || front() != Front.YES || staleResult()) return
        log("먼저 ${items.size} 표시")
        overlay.show(visible + items, held.map { it.rect } + items.map { it.rect })
    }

    /** 모델의 번역을 화면에 그림. 같은 항목의 상자는 그대로, 모델에 없거나 숨긴 상자는 사라짐. */
    private fun render() {
        val f = front()
        if (f != Front.YES) syncFront() // 다른 앱이면 여기서 지움
        if (f == Front.NO) return
        overlay.show(overlayItems(), model.items.map { it.rect })
    }

    /** 확인된(숨기지 않은) 항목 중 번역이 있는 것. */
    private fun overlayItems() = model.items.mapNotNull { m ->
        m.translation?.takeIf { !m.hidden }?.let { OverlayView.Item(m.id, m.rect, it) }
    }

    private fun updateButton(reading: Boolean = job?.isActive == true) {
        button.text = if (reading || model.items.any { it.key in translating }) "…" else "한"
    }

    /**
     * 새 항목과 아직 확정이 아닌 항목만 번역 (아는 조각 다음은 온라인 배치, 실패 시 오프라인 모델).
     * 화면 읽기와 따로 돌고, 결과는 그때 모델에 같은 글자가 있을 때만 적용. 시작한 것이 있으면 true.
     */
    private fun translatePending(onAsked: (Int) -> Unit, onDone: () -> Unit): Boolean {
        val pending = model.items.filter {
            (it.translation == null || (Zh2Ko.useOnline && it.level != Level.FINAL)) && it.key !in translating
        }.distinctBy { it.key }
        if (pending.isEmpty()) return false
        val keys = pending.map { it.key }
        val texts = pending.map { it.source }
        translating.addAll(keys)
        fun applyParts(part: List<String?>, finals: List<Boolean>) {
            var changed = false
            part.forEachIndexed { i, t ->
                if (t != null && model.offer(keys[i], t, if (finals[i]) Level.FINAL else Level.DRAFT)) changed = true
            }
            // 화면을 다시 읽는 중·읽기 직전이면 옛 자리일 수 있어 그리지 않음(읽기가 끝나며 그림)
            if (changed && job?.isActive != true && !handler.hasCallbacks(rerun)) {
                render()
                checkBlind()
            }
        }
        scope.launch {
            try {
                val out = Zh2Ko.translateBatch(texts, onAsked) { part, finals -> applyParts(part, finals) }
                applyParts(out, texts.map { Zh2Ko.lookup(it)?.final == true })
                translating.removeAll(keys.toSet())
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status("번역 실패: ${e.javaClass.simpleName} ${e.message}", toast = true)
            } finally {
                translating.removeAll(keys.toSet())
                updateButton()
            }
        }
        return true
    }

    private fun status(msg: String, toast: Boolean) {
        runInfo = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date()) + " " + msg
        lastStatus = runInfo
        if (toast) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /** 화면에 보이는 중국어 글자 노드. */
    private fun collectNodes(root: AccessibilityNodeInfo): List<Src> {
        val out = ArrayList<Src>()
        val screen = Rect(0, 0, screenW, screenH)
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim()
            if (hasChinese(t)) {
                val raw = Rect().also { n.getBoundsInScreen(it) }
                if (!raw.isEmpty && Rect.intersects(raw, screen)) {
                    val clipped = Rect(raw).apply { intersect(screen) }
                    out.add(Src(clipped, t!!, desc = n.text.isNullOrBlank(), node = n, anchor = clipped))
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(root)
        // 같은 글자가 부모(설명)와 자식(글자)에 겹쳐 있으면 안쪽 하나만. (같은 글자 부모를 남겨 두 번 그렸음)
        val uniq = out.distinctBy { it.text to it.rect }
        return uniq.filter { a ->
            uniq.none { b ->
                b !== a && a.rect.contains(b.rect) && a.text.contains(b.text) &&
                    (a.rect != b.rect || a.text.length > b.text.length)
            }
        }
    }

    /**
     * 접근성 글자(글자는 정확, 위치는 칸 전체일 수 있음)와 OCR 줄(위치는 정확, 글자는 틀릴 수 있음)을 합침.
     * 같은 글자는 한 번만 번역하고, 실제 글자가 찍힌 OCR 줄 자리에 그림.
     */
    private fun merge(nodes: List<Src>, ocr: List<Src>, hasShot: Boolean): List<Src> {
        val used = BooleanArray(ocr.size)
        val out = ArrayList<Src>()
        val maxNodeH = 48 * resources.displayMetrics.density
        // 작은 칸부터: 글자 노드가 큰 칸 설명보다 먼저 자기 OCR 줄을 가져감
        for (n in nodes.sortedBy { it.rect.width().toLong() * it.rect.height() }) {
            val mine = ocr.indices.filter { i ->
                !used[i] && n.rect.contains(ocr[i].rect.centerX(), ocr[i].rect.centerY()) &&
                    hanShare(ocr[i].text, n.text) >= 0.6f
            }
            if (mine.isEmpty()) {
                // OCR이 못 찾은 글자: 칸이 작아 위치를 믿을 만할 때만 칸 자리에 그림(설명 글은 안 그림)
                if (!hasShot || (!n.desc && n.rect.height() <= maxNodeH)) out.add(n)
                continue
            }
            mine.forEach { used[it] = true }
            val groups = lineGroups(mine.map { ocr[it] })
            if (groups.size == 1) {
                val line = Rect(groups[0][0].rect).apply { groups[0].forEach { union(it.rect) } }
                out.add(Src(line, n.text, node = n.node, anchor = n.anchor, ocr = true))
            } else {
                out.addAll(groups.flatten()) // 칸 하나에 떨어진 글자 여러 곳: 줄마다 따로
            }
        }
        // 남은 OCR 줄 = 그림 속 글자. 이미 그린 상자와 겹치면 같은 글자로 보고 뺌
        ocr.forEachIndexed { i, o ->
            // 한자 1글자뿐인 줄은 아이콘·기호를 잘못 읽은 것일 때가 많아 뺌
            if (!used[i] && o.text.count { hasChinese(it.toString()) } >= 2 && out.none { overlapArea(it.rect, o.rect) >= 0.3f }) out.add(o)
        }
        return out
    }

    /** a의 한자 중 b에 들어 있는 비율. */
    private fun hanShare(a: String, b: String): Float {
        val han = a.filter { hasChinese(it.toString()) }
        return if (han.isEmpty()) 0f else han.count { it in b } / han.length.toFloat()
    }

    /** o 넓이 중 r과 겹치는 비율. */
    private fun overlapArea(r: Rect, o: Rect): Float {
        val x = Rect()
        if (!x.setIntersect(r, o) || o.isEmpty) return 0f
        return x.width() * x.height() / (o.width() * o.height()).toFloat()
    }

    /** 위아래로 붙은 줄끼리 묶음(한 문단). */
    private fun lineGroups(lines: List<Src>): List<List<Src>> {
        val out = ArrayList<MutableList<Src>>()
        for (l in lines.sortedBy { it.rect.top }) {
            val p = out.lastOrNull()?.last()?.rect
            if (p != null && l.rect.top - p.bottom <= p.height() * 0.6f && l.rect.left < p.right && l.rect.right > p.left) {
                out.last().add(l)
            } else out.add(mutableListOf(l))
        }
        return out
    }

    /**
     * 캡처 결과. x·y 는 비트맵 왼쪽 위의 화면 좌표. why 는 전체 캡처를 쓴 이유(창 캡처면 빈 글).
     * covers 는 창 캡처에 안 찍히는 위쪽 작은 시스템 창 자리(번역에서 뺌).
     * boxes 는 비트맵에 함께 찍힌 우리 번역 상자(창 캡처는 빈 목록).
     */
    private class Shot(
        val bmp: Bitmap?, val error: Int, val x: Int = 0, val y: Int = 0,
        val window: Boolean = false, val why: String = "", val covers: List<Rect> = emptyList(),
        val boxes: List<OverlayView.Box> = emptyList(),
    )

    /** 창 캡처 대상. why 가 비어 있지 않으면 창 캡처를 쓰지 않음. */
    private class Aim(
        val why: String, val id: Int = -1, val bounds: Rect = Rect(), val covers: List<Rect> = emptyList(),
    )

    /**
     * 대상 앱 창이 하나이고 그 위에 대상 앱 팝업이나 큰 창이 없을 때만 창 캡처.
     * 대상 앱 팝업이 있으면 그 글도 번역하도록 전체 캡처.
     * 창 캡처에는 대화상자·팝업·알림 같은 다른 창이 안 찍혀, 가려진 글의 번역이 그 위에 뜰 수 있음.
     */
    private fun windowAim(ws: List<AccessibilityWindowInfo> = windows): Aim {
        val apps = ws.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !isFloating(it) &&
                it.root?.packageName?.toString() in targets
        }
        if (apps.size != 1) return Aim("대상 창 ${apps.size}개")
        val target = apps[0]
        val area = bounds(target)
        val covers = ArrayList<Rect>()
        for (w in ws) {
            if (w.layer <= target.layer || w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue // 키보드는 excludedRects 가 뺌
            val r = bounds(w)
            if (!Rect.intersects(r, area)) continue
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                if (isFloating(w)) { // 다른 앱 것은 excludedRects 가 뺌
                    if (w.root?.packageName?.toString() in targets) return Aim("대상 앱 팝업")
                    continue
                }
                return Aim("위에 다른 앱 창")
            }
            // 상태 표시줄·내비게이션 바처럼 얇거나 작은 창은 그 자리만 뺌
            if (r.width() > screenW / 10 && r.height() > screenH / 10) return Aim("위에 시스템 창")
            covers.add(r)
        }
        return Aim("", target.id, area, covers)
    }

    /** 창 캡처(Android 14+)를 먼저 쓰고, 안 되면 상자를 둔 채 전체 화면 캡처(찍힌 상자 자리를 함께 돌려줌). */
    private suspend fun capture(): Shot {
        var why = "Android 14 미만"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val aim = windowAim()
            why = aim.why
            if (why.isEmpty()) {
                val shot = withRetry { windowScreenshot(aim.id) }
                val bmp = shot.bmp
                if (bmp == null) {
                    why = if (shot.error == NO_REPLY) "응답 없음" else "오류 ${shot.error}"
                } else {
                    val after = windowAim() // 캡처하는 동안 창이 바뀌었을 수 있음
                    why = when {
                        after.why.isNotEmpty() -> after.why
                        after.id != aim.id || after.bounds != aim.bounds -> "창이 바뀜"
                        // 그림자 여백·확대 축소가 있는 창은 좌표를 맞출 수 없음
                        abs(bmp.width - aim.bounds.width()) > 2 || abs(bmp.height - aim.bounds.height()) > 2 ->
                            "크기 다름 ${bmp.width}x${bmp.height}"
                        else -> ""
                    }
                    if (why.isEmpty()) {
                        return Shot(bmp, 0, aim.bounds.left, aim.bounds.top, window = true, covers = after.covers)
                    }
                    bmp.recycle()
                }
            }
        }
        // 상자는 숨기지 않음. 요청 직전과 직후의 상자를 모두 찍힌 것으로 봄
        val before = overlay.drawnBoxes()
        val full = withRetry { screenshot() }
        return Shot(full.bmp, full.error, why = why, boxes = (before + overlay.drawnBoxes()).distinct())
    }

    /** 캡처는 0.33초에 한 번만 됨. 너무 빨리 부른 경우(코드 3)는 잠깐 쉬고 다시(최대 3번). */
    private suspend fun withRetry(take: suspend () -> Shot): Shot {
        var shot = take()
        var tries = 0
        while (shot.error == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && tries++ < 3) {
            delay(120)
            shot = take()
        }
        return shot
    }

    /** 결제 화면 등 캡처가 막힌 곳이면 bmp=null (그때는 글자 노드만 번역). */
    private suspend fun screenshot(): Shot = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, shotCallback { cont.resume(it) })
    }

    /** 대상 창만 캡처(우리 상자는 안 찍힘). 앱이 응답하지 않으면 1초 뒤 포기. */
    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun windowScreenshot(windowId: Int): Shot = withTimeoutOrNull(1000L) {
        suspendCancellableCoroutine<Shot> { cont ->
            takeScreenshotOfWindow(windowId, mainExecutor, shotCallback { cont.resume(it) })
        }
    } ?: Shot(null, NO_REPLY)

    /** done 은 한 번만 불림. 기다리는 쪽이 취소됐으면 비트맵은 GC 가 치움. */
    private fun shotCallback(done: (Shot) -> Unit) = object : AccessibilityService.TakeScreenshotCallback {
        override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
            val hb = r.hardwareBuffer
            val bmp = try {
                Bitmap.wrapHardwareBuffer(hb, r.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: OutOfMemoryError) {
                null
            } finally {
                hb.close()
            }
            done(Shot(bmp, 0))
        }
        override fun onFailure(errorCode: Int) = done(Shot(null, errorCode))
    }

    /** x·y 는 비트맵 왼쪽 위의 화면 좌표. 결과는 화면 좌표. 실패하면 null. */
    private suspend fun ocrLines(bmp: Bitmap, x: Int, y: Int): List<Src>? = try {
        recognizer().process(InputImage.fromBitmap(bmp, 0)).await()
            .textBlocks.flatMap { it.lines }
            .filter { hasChinese(it.text) && it.boundingBox != null }
            .map { Src(Rect(it.boundingBox!!).apply { offset(x, y) }, it.text, ocr = true) }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        log("OCR 오류 ${e.javaClass.simpleName}")
        null
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        running = false
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        model.clear()
        runCatching { wm.removeView(overlay) }
        runCatching { wm.removeView(button) }
        runCatching { wm.removeView(engButton) }
        runCatching { recognizerClient?.close() }
        recognizerClient = null
        runCatching { Zh2Ko.flush() }
        super.onDestroy()
    }
}
