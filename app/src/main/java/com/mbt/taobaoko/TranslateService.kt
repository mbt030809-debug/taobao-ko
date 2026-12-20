package com.mbt.taobaoko

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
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
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * 대상 앱(타오바오·징동)이 앞에 있을 때 '한'·'영' 버튼 표시.
 * - '한' 탭: 번역 켜기/끄기. '한' 꾹 누르기: 버튼 위치 이동('영' 버튼 함께 이동).
 * - '영' 탭: 입력창에 적은 한글을 영어로 번역해 바로 교체(실패 시 클립보드 복사).
 * - 키보드(IME) 영역은 번역 오버레이에서 제외.
 * - 스크롤 시 전체 접근성 앵커 노드 이동량(고정 탭 제외)·scrollDelta·scrollX/Y로 번역 상자가 화면을 따라감.
 */
class TranslateService : AccessibilityService() {
    companion object {
        // 버튼이 뜨는 앱: 타오바오, 징동
        val TARGETS = setOf("com.taobao.taobao", "com.jingdong.app.mall")
        @Volatile var running = false
        @Volatile var lastStatus = "아직 실행 기록 없음" // 앱 첫 화면에 표시
        const val PREFS = "settings"

        // 진단 기록(최근 45줄, 종류·숫자만). 같은 줄이 이어지면 횟수만 늘림.
        private val trace = ArrayList<Pair<String, Int>>()
        private var traceTimes = ArrayList<Long>()
        fun log(line: String) {
            android.util.Log.d("tbko", line)
            if (trace.lastOrNull()?.first == line) trace[trace.lastIndex] = line to trace.last().second + 1
            else {
                trace.add(line to 1)
                traceTimes.add(SystemClock.uptimeMillis())
                if (trace.size > 45) { trace.removeAt(0); traceTimes.removeAt(0) }
            }
        }
        fun traceText() = trace.indices.joinToString("\n") { i ->
            val gap = if (i == 0) 0 else traceTimes[i] - traceTimes[i - 1]
            "+$gap ${trace[i].first}" + if (trace[i].second > 1) " x${trace[i].second}" else ""
        }
        const val KEY_AUTO = "auto" // 앱 열면 바로 번역 + 화면 바뀌면 다시 번역
        const val KEY_ONLINE = "online" // 고품질 온라인 번역 우선 사용
    }

    // anchor: 화면 클리핑 없는 실제 접근성 칸 위치(스크롤 따라가기용)
    private data class Src(val rect: Rect, val text: String, val anchor: Rect? = null)

    private lateinit var wm: WindowManager
    private lateinit var overlay: OverlayView
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams
    private lateinit var engButton: TextView
    private lateinit var engButtonLp: WindowManager.LayoutParams
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val rerun = Runnable { translateScreen(manual = false, keep = true) }
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var job: Job? = null
    private var engJob: Job? = null
    private var on = false
    private var inTarget = false
    private var shownTexts = emptySet<String>() // 지금 번역해 둔 화면의 글자들 (화면 바뀜 감지용)
    // 스크롤 추적용 전체 접근성 앵커(중국어 외 가격·숫자·영문 포함, OCR 전용 항목도 함께 따라감)
    private var trackAnchors = mutableMapOf<String, Rect>()
    private var lastCheck = 0L
    private var lastContentFollow = 0L
    private var lastAnchorMove = 0L
    private var lastDeltaScroll = 0L // 이동량이 든 스크롤 이벤트를 마지막으로 받은 때
    private var contentDx = 0 // 그 이벤트 전에 글자 위치로 먼저 옮긴 거리(두 번 옮기지 않게 뺌)
    private var contentDy = 0
    // 스크롤되는 목록 칸. 이 안의 상자만 옮김(위 검색줄·아래 탭은 고정)
    private var listBox: Rect? = null
    private var listSendsDelta = false // RecyclerView: 이동량 이벤트를 보내므로 그것만 씀
    private var lastScrollKey: String? = null
    private var lastScrollX = -1
    private var lastScrollY = -1
    private var followByText = 0 // 진단용: 스크롤 때 무엇으로 상자를 옮겼는지
    private var followByDelta = 0
    private var followNone = 0
    private var runInfo = "" // 마지막 번역 결과
    private var trackInfo = "" // 스크롤 따라가기 횟수
    // 실제 화면 크기 (displayMetrics는 접이식 등에서 실제와 달라 버튼이 화면 밖에 걸렸음)
    private val screenH get() = wm.currentWindowMetrics.bounds.height()
    private val screenW get() = wm.currentWindowMetrics.bounds.width()

    override fun onServiceConnected() {
        running = true
        Zh2Ko.useOnline = prefs.getBoolean(KEY_ONLINE, true)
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
    private fun imeRect(): Rect? = windows
        .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        ?.let { w -> Rect().also { w.getBoundsInScreen(it) }.takeIf { !it.isEmpty } }

    private fun updateImeMask() {
        overlay.setExcludeRects(excludedRects())
    }

    private fun paintButton() {
        (button.background as GradientDrawable).setColor(if (on) 0xE01E6FE8.toInt() else 0xB0606060.toInt())
    }

    private fun toggle() {
        on = !on
        paintButton()
        if (on) translateScreen(manual = true) else clear()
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
        val root = targetRoot() ?: return null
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

    private fun clear() {
        if (overlay.shown.isNotEmpty()) log("지움 ${overlay.shown.size}")
        handler.removeCallbacks(rerun)
        job?.cancel()
        button.text = "한"
        overlay.show(emptyList())
        shownTexts = emptySet()
        trackAnchors.clear()
        resetScrollState()
        listBox = null
        listSendsDelta = false
    }

    private fun resetScrollState() {
        lastScrollKey = null
        lastScrollX = -1
        lastScrollY = -1
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            updateImeMask()
            return
        }
        val pkg = e.packageName?.toString() ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                updateImeMask()
                // 우리 오버레이가 낸 소식만 무시. 우리 설정 화면으로 오면 번역을 지움
                if ((pkg == packageName && e.className?.toString() != MainActivity::class.java.name) || pkg == "com.android.systemui" || pkg == imePackage()) return
                val nowTarget = pkg in TARGETS
                if (nowTarget != inTarget) {
                    inTarget = nowTarget
                    val vis = if (inTarget) View.VISIBLE else View.GONE
                    button.visibility = vis
                    engButton.visibility = vis
                    if (inTarget) keepButtonOnScreen()
                    if (inTarget && prefs.getBoolean(KEY_AUTO, true)) on = true
                    paintButton()
                }
                log("창바뀜 ${pkg.substringAfterLast('.')} ${e.className?.toString()?.substringAfterLast('.')}")
                resetScrollState()
                if (inTarget) schedule() else clear()
            }
            // 배너·글자 흐름 같은 작은 자동 스크롤은 무시하고, 사용자가 목록을 넘길 때만
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (pkg in TARGETS && on) {
                val big = isBigScroll(e)
                val h = e.source?.let { s -> Rect().also { s.getBoundsInScreen(it) }.height() }
                if (big) log("스크롤 ${e.className?.toString()?.substringAfterLast('.')} h=$h d=${e.scrollDeltaX},${e.scrollDeltaY} y=${e.scrollY} ${if (big) "큼" else "무시"}")
                if (big) followScroll(e)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (pkg in TARGETS && on) {
                updateImeMask()
                if (!followByContentChange()) checkPageChanged()
            }
        }
    }

    private fun isBigScroll(e: AccessibilityEvent): Boolean {
        val src = e.source
        if (src != null) {
            val r = Rect().also { src.getBoundsInScreen(it) }
            // 너비는 보지 않음: 검색창 추천어처럼 넓고 낮은 칸이 혼자 넘어가며 번역을 계속 취소했음
            if (!r.isEmpty) return r.height() >= screenH * 0.4f
        }
        // source가 비어 있어도 실제 이동량이 오면 큰 스크롤로 처리
        val hasDelta = (e.scrollDeltaX != -1 && e.scrollDeltaX != 0) || (e.scrollDeltaY != -1 && e.scrollDeltaY != 0)
        return hasDelta || e.scrollY > 0
    }

    /**
     * 큰 목록 스크롤: 이미 그린 번역 상자를 목록이 움직인 만큼 옮김(고정 상단·하단 탭은 그대로).
     * 움직임 계산 순서:
     *  1) 전체 접근성 앵커 노드의 실제 화면 좌표 변화(움직인 노드들의 중간값, 고정 노드 0 제외)
     *  2) scrollDeltaX / scrollDeltaY (축별로 -1 여부 확인, 0·0 무시)
     *  3) scrollX / scrollY 이전 값과의 차이
     */
    private fun followScroll(e: AccessibilityEvent) {
        val src = e.source
        val srcBox = src?.let { s -> Rect().also { s.getBoundsInScreen(it) }.takeIf { !it.isEmpty } }
        // 세로로 큰 칸의 이벤트면 그 칸이 목록. 화면 전체를 덮는 칸(바깥 ViewPager 등)은 쓰지 않음
        if (srcBox != null && srcBox.height() in (screenH * 2 / 5)..(screenH * 9 / 10)) listBox = Rect(srcBox)
        val box = listBox ?: srcBox ?: Rect(0, 0, screenW, screenH)
        val items = overlay.shown
        job?.cancel() // 상자가 없어도: 스크롤 전에 캡처한 번역이 옛 자리에 뜨지 않게
        if (items.isEmpty()) {
            handler.removeCallbacks(rerun)
            handler.postDelayed(rerun, 400)
            return
        }

        // 1) 전체 접근성 앵커 노드 비교 (source 우선, 없으면 targetRoot 전체)
        var nowMap = src?.let { collectTrackNodes(it) }.orEmpty()
        var moveResult = computeAnchorMove(nowMap, box)
        if (moveResult == null) {
            nowMap = targetRoot()?.let { collectTrackNodes(it) }.orEmpty()
            moveResult = computeAnchorMove(nowMap, box)
        }

        // 2) scrollDeltaX / scrollDeltaY (축별 유효성 체크, 둘 다 0이면 미지원으로 간주)
        val hasDx = e.scrollDeltaX != -1
        val hasDy = e.scrollDeltaY != -1
        val deltaMove = if ((hasDx && e.scrollDeltaX != 0) || (hasDy && e.scrollDeltaY != 0)) {
            (if (hasDx) -e.scrollDeltaX else 0) to (if (hasDy) -e.scrollDeltaY else 0)
        } else null

        // 3) scrollX / scrollY 누적값 차이 (WebView·커스텀 스크롤 대응)
        val scrollKey = "${e.className}:${box.left},${box.top},${box.right},${box.bottom}"
        var absMove: Pair<Int, Int>? = null
        val curX = e.scrollX
        val curY = e.scrollY
        if (curX >= 0 || curY >= 0) {
            if (scrollKey == lastScrollKey && (lastScrollX >= 0 || lastScrollY >= 0)) {
                val dx = if (curX >= 0 && lastScrollX >= 0) -(curX - lastScrollX) else 0
                val dy = if (curY >= 0 && lastScrollY >= 0) -(curY - lastScrollY) else 0
                if (dx != 0 || dy != 0) absMove = dx to dy
            }
            lastScrollKey = scrollKey
            lastScrollX = curX
            lastScrollY = curY
        }

        // 이벤트의 이동량이 가장 정확함. 타오바오는 스크롤 중에 글자 위치를 옛 값으로 주기도 함
        val now = SystemClock.uptimeMillis()
        if (now - lastAnchorMove > 300) { contentDx = 0; contentDy = 0 }
        val d = when {
            deltaMove != null -> (deltaMove.first - contentDx) to (deltaMove.second - contentDy)
            moveResult != null -> moveResult.delta
            absMove != null -> absMove
            else -> null
        }
        val moveBox = box
        if (deltaMove != null) {
            lastDeltaScroll = now; contentDx = 0; contentDy = 0
            if (e.className?.toString()?.contains("RecyclerView") == true) listSendsDelta = true
        }

        if (deltaMove != null) followByDelta++ else if (d != null) followByText++ else followNone++
        trackInfo = "\n스크롤: 글자 기준 $followByText · 이동량 기준 $followByDelta · 기준 없음 $followNone"
        lastStatus = runInfo + trackInfo

        if (d != null) {
            if (deltaMove == null && nowMap.isNotEmpty()) updateTrackAnchors(nowMap)
            else shiftTrackAnchors(moveBox, d.first, d.second)
        }
        log("따라감 $d $anchorInfo 상자=${items.size}")
        applyScrollShift(items, moveBox, d, moveResult?.fixedKeys.orEmpty())
        handler.removeCallbacks(rerun)
        handler.postDelayed(rerun, 400)
    }

    /** TYPE_VIEW_SCROLLED 없이 화면 내용만 바뀌며 스크롤되는 뷰(WebView·Weex 등) 대응. */
    private fun followByContentChange(): Boolean {
        val items = overlay.shown
        if (items.isEmpty() || job?.isActive == true) return false
        val now = SystemClock.uptimeMillis()
        if (listSendsDelta) return false
        if (now - lastDeltaScroll < 500) return true // 이동량 이벤트가 오는 중이면 그쪽만 씀
        if (now - lastContentFollow < 33) return false
        lastContentFollow = now

        val root = targetRoot() ?: return false
        val screen = Rect(0, 0, screenW, screenH)
        val nowMap = collectTrackNodes(root)
        val area = listBox ?: screen
        val moveResult = computeAnchorMove(nowMap, area)
        log("내용 이동=${moveResult?.delta} $anchorInfo")
        if (moveResult == null) return false
        val (dx, dy) = moveResult.delta
        if (abs(dx) + abs(dy) < 3) return false

        followByText++
        trackInfo = "\n스크롤: 글자 기준 $followByText · 이동량 기준 $followByDelta · 기준 없음 $followNone"
        lastStatus = runInfo + trackInfo
        updateTrackAnchors(nowMap)
        if (now - lastAnchorMove > 300) { contentDx = 0; contentDy = 0 }
        contentDx += dx
        contentDy += dy
        lastAnchorMove = now
        applyScrollShift(items, area, dx to dy, moveResult.fixedKeys)
        handler.removeCallbacks(rerun)
        handler.postDelayed(rerun, 400)
        return true
    }

    private data class AnchorMove(val delta: Pair<Int, Int>, val fixedKeys: Set<String>)

    /**
     * trackAnchors와 현재 화면 노드를 비교해 실제 스크롤 이동량을 구함.
     * 상·하단 고정 탭(이동량 0)이 중간값을 0으로 끌어내리지 않도록 움직인 노드만으로 중간값 계산.
     */
    private var anchorInfo = "" // 진단: 같은 글자 수와 그중 움직인 수

    private fun computeAnchorMove(nowMap: Map<String, Rect>, box: Rect): AnchorMove? {
        if (nowMap.isEmpty() || trackAnchors.isEmpty()) return null
        val moved = ArrayList<Pair<Int, Int>>()
        val fixedKeys = HashSet<String>()
        var matched = 0
        for ((k, oldR) in trackAnchors) {
            if (!box.contains(oldR.centerX(), oldR.centerY())) continue
            val newR = nowMap[k] ?: continue
            matched++
            val dx = newR.left - oldR.left
            val dy = newR.top - oldR.top
            if (abs(dx) + abs(dy) >= 2) moved.add(dx to dy) else fixedKeys.add(k)
        }
        anchorInfo = "같음=$matched 움직임=${moved.size}"
        // 한두 글자만 움직인 것은 배너·추천어가 혼자 도는 것. '안 움직임'으로 봄
        if (moved.size < 3 && moved.size * 2 <= matched) {
            return if (matched >= 3) AnchorMove(0 to 0, fixedKeys) else null
        }
        return AnchorMove(medianMove(moved), fixedKeys)
    }

    private fun updateTrackAnchors(nowMap: Map<String, Rect>) {
        trackAnchors.clear()
        for ((k, r) in nowMap) trackAnchors[k] = Rect(r)
    }

    private fun shiftTrackAnchors(box: Rect, dx: Int, dy: Int) {
        for ((_, r) in trackAnchors) {
            if (box.contains(r.centerX(), r.centerY())) r.offset(dx, dy)
        }
    }

    private fun medianMove(moves: List<Pair<Int, Int>>): Pair<Int, Int> {
        val xs = moves.map { it.first }.sorted()
        val ys = moves.map { it.second }.sorted()
        return xs[xs.size / 2] to ys[ys.size / 2]
    }

    private fun applyScrollShift(items: List<OverlayView.Item>, box: Rect, d: Pair<Int, Int>?, fixedKeys: Set<String>) {
        if (d != null && d.first == 0 && d.second == 0) return
        val moved = HashSet<OverlayView.Item>()
        overlay.follow(items.mapNotNull { it ->
            if (it.key != null && it.key in fixedKeys) return@mapNotNull it // 고정 탭·상단바는 제자리 유지
            if (!box.contains(it.rect.centerX(), it.rect.centerY())) return@mapNotNull it
            if (d == null) return@mapNotNull null // 움직임을 모르면 틀린 자리에 두지 않고 뺌(목록 안만)
            val r = Rect(it.rect).apply { offset(d.first, d.second) }
            if (!box.contains(r.centerX(), r.centerY())) null // 목록 밖으로 나감(고정 줄 위에 남기지 않음)
            else it.copy(rect = r, anchor = it.anchor?.let { a -> Rect(a).apply { offset(d.first, d.second) } })
                .also { n -> moved.add(n) }
        }, moved, box, dx = d?.first ?: 0, dy = d?.second ?: 0)
        log("옮김 ${d?.second} 상자=${moved.size} 첫=${moved.minOfOrNull { it.rect.top }}")
    }

    /** 자동 모드: 같은 창 안에서 페이지가 바뀐 경우(탭 이동 등) 글자 구성이 크게 바뀌면 다시 번역. */
    private fun checkPageChanged() {
        if (!on || !prefs.getBoolean(KEY_AUTO, true) || job?.isActive == true || handler.hasCallbacks(rerun)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastCheck < 1200) return
        lastCheck = now
        val root = targetRoot() ?: return
        val texts = collectNodes(root).map { it.text }.toSet()
        if (texts.isEmpty() && shownTexts.isEmpty()) return
        val same = texts.count { it in shownTexts }
        if (same < maxOf(texts.size, shownTexts.size) / 2) {
            log("페이지바뀜 판정 $same/${texts.size}/${shownTexts.size}")
            schedule()
        }
    }

    private fun imePackage() =
        Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')

    /** 화면이 움직이면 번역을 지우고, 멈춘 뒤 다시 번역. */
    private fun schedule() {
        if (!on) return
        clear()
        handler.postDelayed(rerun, 700)
    }

    /**
     * 화면 맨 위 대상 앱 창의 루트.
     * (rootInActiveWindow는 '한' 버튼을 누른 직후 버튼 창을 가리킬 수 있어 쓰지 않음)
     */
    private fun targetRoot(): AccessibilityNodeInfo? =
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { w -> w.root?.takeIf { it.packageName?.toString() in TARGETS } }

    private fun bounds(w: AccessibilityWindowInfo) = Rect().also { w.getBoundsInScreen(it) }

    /** 영상 창(PIP)·작은 팝업 창: 앞 앱으로 치지 않고, 그 자리는 번역에서 뺌. */
    private fun isFloating(w: AccessibilityWindowInfo) = w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
        (w.isInPictureInPictureMode || bounds(w).let { it.width().toLong() * it.height() * 3 < screenW.toLong() * screenH })

    /** 화면을 차지한 맨 위 앱 창이 타오바오·징동인지. */
    private fun targetInFront() = windows
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !isFloating(it) }
        .maxByOrNull { it.layer }?.root?.packageName?.toString() in TARGETS

    /** 번역하지 않을 영역: 키보드와 떠 있는 창. */
    private fun excludedRects(): List<Rect> = listOfNotNull(imeRect()) +
        windows.filter { isFloating(it) && it.root?.packageName?.toString() !in TARGETS }.map { bounds(it) }

    /** keep: 지금 상자를 둔 채 새 번역으로 바꿔 끼움(스크롤 뒤). */
    private fun translateScreen(manual: Boolean, keep: Boolean = false) {
        job?.cancel()
        if (!targetInFront()) {
            log("번역 안 함: 대상 앱이 앞에 없음")
            overlay.show(emptyList())
            button.text = "한"
            return
        }
        log("번역 시작 keep=$keep")
        if (!keep) overlay.show(emptyList())
        resetScrollState()
        updateImeMask()
        button.text = "…"
        job = scope.launch {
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
                overlay.visibility = View.INVISIBLE // 번역 상자가 캡처에 안 찍히게
                val shot = try { delay(80); screenshot() } finally { overlay.visibility = View.VISIBLE }
                val excluded = excludedRects()
                val statusBar = wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
                overlay.setExcludeRects(excluded)
                val root = targetRoot()
                val nodes = root?.let { collectNodes(it) }.orEmpty()
                    .filter { it.rect.centerY() >= statusBar && excluded.none { x -> x.contains(it.rect.centerX(), it.rect.centerY()) } }
                shownTexts = nodes.map { it.text }.toSet()
                root?.let { updateTrackAnchors(collectTrackNodes(it)) }
                listBox = root?.let { findListBox(it) }
                log("목록 칸 ${listBox?.toShortString()}")
                val capture = shot.bmp?.let { ", 캡처 ${it.width}x${it.height}/화면 ${screenW}x$screenH" }
                    ?: ", 캡처 실패(코드 ${shot.error})"
                val bmp = shot.bmp
                val (ocr, srcs, bgs) = try {
                    val ocr = bmp?.let { ocrLines(it) }.orEmpty()
                        .filter { it.rect.centerY() >= statusBar && excluded.none { x -> x.contains(it.rect.centerX(), it.rect.centerY()) } }
                    val srcs = merge(nodes, ocr, hasShot = bmp != null)
                    Triple(ocr, srcs, srcs.map { s -> bmp?.let { bgColor(it, s.rect) } ?: Color.WHITE })
                } finally {
                    bmp?.recycle()
                }
                val items = ArrayList<OverlayView.Item>()
                addTranslated(srcs, bgs, items, progressive = overlay.shown.isEmpty())
                val app = root?.packageName ?: "대상 앱 창 못 찾음"
                status("$app: 글자 ${nodes.size} · OCR 줄 ${ocr.size} → 번역 ${srcs.size}(${Zh2Ko.lastEngines})$capture",
                    toast = manual && items.isEmpty())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status("번역 실패: ${e.javaClass.simpleName} ${e.message}", toast = true)
                overlay.show(emptyList())
            } finally {
                button.text = "한"
            }
        }
    }

    /** 번역해서 보여 줌. 온라인 배치 번역으로 빠르게 처리하고, 실패 시 오프라인 모델로 폴백. */
    private suspend fun addTranslated(src: List<Src>, bgs: List<Int>, out: MutableList<OverlayView.Item>, progressive: Boolean) {
        if (src.isEmpty()) {
            overlay.show(emptyList())
            return
        }
        val translated = Zh2Ko.translateBatch(src.map { it.text })
        kotlin.coroutines.coroutineContext.ensureActive()
        src.forEachIndexed { i, s ->
            if (translated[i].trim() != s.text.trim()) out.add(OverlayView.Item(s.rect, translated[i], bgs[i], s.anchor?.let { s.text }, s.anchor))
        }
        if (!targetInFront()) { overlay.show(emptyList()); return }
        log("상자 ${out.size} 표시")
        overlay.show(out.toList())
    }

    /** 상자 테두리 바로 바깥에서 가장 많은 색 = 원문 주변 배경색. */
    private fun bgColor(bmp: Bitmap, r: Rect): Int {
        val m = (3 * resources.displayMetrics.density).toInt()
        val o = Rect(r.left - m, r.top - m, r.right + m, r.bottom + m)
        if (!o.intersect(0, 0, bmp.width - 1, bmp.height - 1)) return Color.WHITE
        val counts = HashMap<Int, IntArray>() // 비슷한 색 묶음 → [개수, R합, G합, B합]
        for (i in 0..12) {
            val x = o.left + o.width() * i / 12
            val y = o.top + o.height() * i / 12
            for ((px, py) in listOf(x to o.top, x to o.bottom, o.left to y, o.right to y)) {
                val c = bmp.getPixel(px, py)
                val k = (Color.red(c) shr 4 shl 8) or (Color.green(c) shr 4 shl 4) or (Color.blue(c) shr 4)
                val a = counts.getOrPut(k) { IntArray(4) }
                a[0]++; a[1] += Color.red(c); a[2] += Color.green(c); a[3] += Color.blue(c)
            }
        }
        val b = counts.values.maxBy { it[0] }
        return Color.rgb(b[1] / b[0], b[2] / b[0], b[3] / b[0])
    }

    private fun status(msg: String, toast: Boolean) {
        runInfo = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date()) + " " + msg
        lastStatus = runInfo + trackInfo
        if (toast) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /** 화면에서 가장 큰 세로 목록 칸(옆으로 넘기는 ViewPager·가로 목록은 뺌). */
    private fun findListBox(root: AccessibilityNodeInfo): Rect? {
        var best: Rect? = null
        val recyclers = HashSet<Rect>()
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val cls = n.className?.toString().orEmpty()
            if (n.isScrollable && !cls.contains("Pager") && !cls.contains("Horizontal")) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (cls.contains("RecyclerView")) recyclers.add(r)
                if (r.intersect(0, 0, screenW, screenH) && r.height() >= screenH * 0.4f &&
                    r.height().toLong() * r.width() > (best?.let { it.height().toLong() * it.width() } ?: 0L)
                ) best = r
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(root)
        listSendsDelta = best != null && best in recyclers
        return best
    }

    /** 스크롤 추적용: 화면에 보이는 모든 고유 텍스트·설명 노드(중국어·가격·숫자·영문 포함)의 원본 좌표. */
    private fun collectTrackNodes(root: AccessibilityNodeInfo): Map<String, Rect> {
        val rawMap = HashMap<String, Rect>()
        val dup = HashSet<String>()
        val screen = Rect(0, 0, screenW, screenH)
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim()
            if (!t.isNullOrEmpty() && t.length <= 80) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty && Rect.intersects(r, screen)) {
                    if (t in rawMap) {
                        dup.add(t)
                    } else {
                        rawMap[t] = r
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(root)
        dup.forEach { rawMap.remove(it) }
        return rawMap
    }

    /** 화면에 보이는 중국어 글자 노드. anchor는 화면 클리핑 없는 실제 좌표를 유지해 스크롤 이동량을 정확히 잼. */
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
                    out.add(Src(clipped, t!!, anchor = raw))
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
            val anchorRect = n.anchor ?: n.rect
            val mine = ocr.indices.filter { i ->
                !used[i] && n.rect.contains(ocr[i].rect.centerX(), ocr[i].rect.centerY()) &&
                    hanShare(ocr[i].text, n.text) >= 0.6f
            }
            if (mine.isEmpty()) {
                // OCR이 못 찾은 글자: 칸이 작아 위치를 믿을 만할 때만 칸 자리에 그림
                if (!hasShot || n.rect.height() <= maxNodeH) out.add(n.copy(anchor = anchorRect))
                continue
            }
            mine.forEach { used[it] = true }
            val groups = lineGroups(mine.map { ocr[it] })
            if (groups.size == 1) {
                out.add(Src(Rect(groups[0][0].rect).apply { groups[0].forEach { union(it.rect) } }, n.text, anchorRect))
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

    private class Shot(val bmp: Bitmap?, val error: Int)

    /** 결제 화면 등 캡처가 막힌 곳이면 bmp=null (그때는 글자 노드만 번역). */
    private suspend fun screenshot(): Shot = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                val hb = r.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                hb.close()
                cont.resume(Shot(bmp, 0))
            }
            override fun onFailure(code: Int) = cont.resume(Shot(null, code))
        })
    }

    private suspend fun ocrLines(bmp: Bitmap): List<Src> = try {
        recognizer.process(InputImage.fromBitmap(bmp, 0)).await()
            .textBlocks.flatMap { it.lines }
            .filter { hasChinese(it.text) && it.boundingBox != null }
            .map { Src(it.boundingBox!!, it.text) }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        emptyList()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        running = false
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        runCatching { wm.removeView(overlay); wm.removeView(button); wm.removeView(engButton) }
        super.onDestroy()
    }
}
