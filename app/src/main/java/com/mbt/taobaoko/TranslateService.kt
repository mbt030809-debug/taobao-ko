package com.mbt.taobaoko

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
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
 * 대상 앱(타오바오·징동)이 앞에 있을 때 '한' 버튼 표시. 번역 켜짐이면:
 *  1) 화면 캡처 OCR(글자 실제 위치) + 접근성으로 화면 글자 읽기
 *  2) 둘을 합쳐 같은 글자는 한 번만, OCR 줄 자리에 번역 표시
 * 사용자가 큰 목록을 스크롤하거나 화면이 바뀌면 지우고 0.7초 뒤 다시 번역.
 */
class TranslateService : AccessibilityService() {
    companion object {
        // 버튼이 뜨는 앱: 타오바오, 징동
        val TARGETS = setOf("com.taobao.taobao", "com.jingdong.app.mall")
        @Volatile var running = false
        @Volatile var lastStatus = "아직 실행 기록 없음" // 앱 첫 화면에 표시
        const val PREFS = "settings"
        const val KEY_AUTO = "auto" // 앱 열면 바로 번역 + 화면 바뀌면 다시 번역
    }

    // anchor: 접근성 칸 위치(스크롤 따라가기용, 접근성 글자만)
    private data class Src(val rect: Rect, val text: String, val anchor: Rect? = null)

    private lateinit var wm: WindowManager
    private lateinit var overlay: OverlayView
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val rerun = Runnable { translateScreen(manual = false, keep = true) }
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var job: Job? = null
    private var on = false
    private var inTarget = false
    private var shownTexts = emptySet<String>() // 지금 번역해 둔 화면의 글자들 (화면 바뀜 감지용)
    private var lastCheck = 0L
    private var lastScroll = 0L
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
        addButton()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addButton() {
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
        // 기본 위치: 오른쪽 아래쪽(상단 탭과 안 겹치게). 끌어서 옮기면 그 자리 기억.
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
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        button.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) + abs(dy) > 10 * dp) moved = true
                    if (moved) {
                        lp.x = (startX + dx.toInt()).coerceIn(0, screenW - size)
                        lp.y = (startY + dy.toInt()).coerceIn(0, screenH - size)
                        wm.updateViewLayout(button, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (moved) {
                    prefs.edit().putInt("btnX", lp.x).putInt("btnY", lp.y).apply()
                } else toggle()
            }
            true
        }
        buttonLp = lp
        wm.addView(button, lp)
        paintButton()
    }

    /** 화면 크기가 바뀌어도(접기·회전) 버튼이 화면 밖에 걸리지 않게. */
    private fun keepButtonOnScreen() {
        val x = buttonLp.x.coerceIn(0, screenW - buttonLp.width)
        val y = buttonLp.y.coerceIn(0, screenH - buttonLp.height)
        if (x != buttonLp.x || y != buttonLp.y) {
            buttonLp.x = x; buttonLp.y = y
            wm.updateViewLayout(button, buttonLp)
        }
    }

    private fun paintButton() {
        (button.background as GradientDrawable).setColor(if (on) 0xE01E6FE8.toInt() else 0xB0606060.toInt())
    }

    private fun toggle() {
        on = !on
        paintButton()
        if (on) translateScreen(manual = true) else clear()
    }

    private fun clear() {
        handler.removeCallbacks(rerun)
        job?.cancel()
        button.text = "한"
        overlay.show(emptyList())
        shownTexts = emptySet()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg == packageName || pkg == "com.android.systemui" || pkg == imePackage()) return
                val nowTarget = pkg in TARGETS
                if (nowTarget != inTarget) {
                    inTarget = nowTarget
                    button.visibility = if (inTarget) View.VISIBLE else View.GONE
                    if (inTarget) keepButtonOnScreen()
                    if (inTarget && prefs.getBoolean(KEY_AUTO, true)) on = true
                    paintButton()
                }
                if (inTarget) schedule() else clear()
            }
            // 배너·글자 흐름 같은 작은 자동 스크롤은 무시하고, 사용자가 큰 목록을 넘길 때만
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (pkg in TARGETS && on && isBigScroll(e)) followScroll(e)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (pkg in TARGETS) checkPageChanged()
        }
    }

    private fun isBigScroll(e: AccessibilityEvent): Boolean {
        val src = e.source ?: return false
        val r = Rect().also { src.getBoundsInScreen(it) }
        return r.height() >= screenH * 0.4f
    }

    /**
     * 큰 목록 스크롤: 이미 그린 번역 상자를 목록이 움직인 만큼 옮김(목록 밖 상단·하단 탭은 그대로).
     * 움직임 = 번역해 둔 접근성 글자들이 지금 어디 있는지의 가운데값(없으면 스크롤 소식의 이동량).
     * 소식 사이엔 OverlayView가 속도로 이어서 움직임. 멈추면 지우지 않고 새로 보인 부분까지 다시 번역.
     */
    private fun followScroll(e: AccessibilityEvent) {
        val src = e.source ?: return
        job?.cancel()
        val box = Rect().also { src.getBoundsInScreen(it) }
        val items = overlay.shown
        val now = collectNodes(src).groupBy { it.text }.filterValues { it.size == 1 }.mapValues { it.value[0].rect }
        val keyCount = items.groupingBy { it.key }.eachCount()
        val moves = items.filter { it.key != null && keyCount[it.key] == 1 && box.contains(it.rect.centerX(), it.rect.centerY()) }
            .mapNotNull { it -> now[it.key]?.let { r -> (r.left - it.anchor!!.left) to (r.top - it.anchor.top) } }
        val d = when {
            moves.isNotEmpty() -> moves.map { it.first }.sorted()[moves.size / 2] to moves.map { it.second }.sorted()[moves.size / 2]
            e.scrollDeltaX != -1 || e.scrollDeltaY != -1 -> -e.scrollDeltaX to -e.scrollDeltaY
            else -> null
        }
        if (moves.isNotEmpty()) followByText++ else if (d != null) followByDelta++ else followNone++
        trackInfo = "\n스크롤: 글자 기준 $followByText · 이동량 기준 $followByDelta · 기준 없음 $followNone"
        lastStatus = runInfo + trackInfo
        val (dx, dy) = d ?: (0 to 0)
        val gap = e.eventTime - lastScroll
        lastScroll = e.eventTime
        overlay.follow(items.mapNotNull { it ->
            if (!box.contains(it.rect.centerX(), it.rect.centerY())) return@mapNotNull it
            if (d == null) return@mapNotNull null // 움직임을 모르면 틀린 자리에 두지 않고 뺌(목록 안만)
            val r = Rect(it.rect).apply { offset(dx, dy) }
            if (!Rect.intersects(box, r)) null // 목록 밖으로 완전히 나감
            else it.copy(rect = r, anchor = it.anchor?.let { a -> Rect(a).apply { offset(dx, dy) } })
        }, box,
            vx = if (gap in 1..300) dx / gap.toFloat() else 0f,
            vy = if (gap in 1..300) dy / gap.toFloat() else 0f,
            eventTime = e.eventTime)
        handler.removeCallbacks(rerun)
        handler.postDelayed(rerun, 400)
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
        if (same < maxOf(texts.size, shownTexts.size) / 2) schedule()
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

    /** keep: 지금 상자를 둔 채 새 번역으로 바꿔 끼움(스크롤 뒤). */
    private fun translateScreen(manual: Boolean, keep: Boolean = false) {
        job?.cancel()
        if (!keep) overlay.show(emptyList())
        button.text = "…"
        job = scope.launch {
            try {
                if (!Zh2Ko.isReady()) {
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
                val root = targetRoot()
                val nodes = root?.let { collectNodes(it) }.orEmpty()
                shownTexts = nodes.map { it.text }.toSet()
                val capture = shot.bmp?.let { ", 캡처 ${it.width}x${it.height}/화면 ${screenW}x$screenH" }
                    ?: ", 캡처 실패(코드 ${shot.error})"
                val bmp = shot.bmp
                val (ocr, srcs, bgs) = try {
                    val ocr = bmp?.let { ocrLines(it) }.orEmpty()
                    val srcs = merge(nodes, ocr, hasShot = bmp != null)
                    Triple(ocr, srcs, srcs.map { s -> bmp?.let { bgColor(it, s.rect) } ?: Color.WHITE })
                } finally {
                    bmp?.recycle()
                }
                val items = ArrayList<OverlayView.Item>()
                addTranslated(srcs, bgs, items, progressive = overlay.shown.isEmpty())
                val app = root?.packageName ?: "대상 앱 창 못 찾음"
                status("$app: 글자 ${nodes.size} · OCR 줄 ${ocr.size} → 번역 ${srcs.size}$capture",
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

    /** 번역해서 보여 줌. progressive(빈 화면)면 8개마다 바로, 아니면 다 끝난 뒤 한 번에 바꿔 끼움. */
    private suspend fun addTranslated(src: List<Src>, bgs: List<Int>, out: MutableList<OverlayView.Item>, progressive: Boolean) {
        src.forEachIndexed { i, s ->
            out.add(OverlayView.Item(s.rect, Zh2Ko.translate(s.text), bgs[i], s.anchor?.let { s.text }, s.anchor))
            if ((progressive && i % 8 == 7) || i == src.lastIndex) {
                kotlin.coroutines.coroutineContext.ensureActive()
                overlay.show(out.toList())
            }
        }
        if (src.isEmpty()) overlay.show(emptyList())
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

    /** 화면에 보이는 중국어 글자 노드. 자식 글자를 다시 모아 담은 부모는 뺌. */
    private fun collectNodes(root: AccessibilityNodeInfo): List<Src> {
        val out = ArrayList<Src>()
        val screen = Rect(0, 0, screenW, screenH)
        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim()
            if (hasChinese(t)) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (!r.isEmpty && r.intersect(screen)) out.add(Src(r, t!!))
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
                // OCR이 못 찾은 글자: 칸이 작아 위치를 믿을 만할 때만 칸 자리에 그림
                if (!hasShot || n.rect.height() <= maxNodeH) out.add(n.copy(anchor = n.rect))
                continue
            }
            mine.forEach { used[it] = true }
            val groups = lineGroups(mine.map { ocr[it] })
            if (groups.size == 1) {
                out.add(Src(Rect(groups[0][0].rect).apply { groups[0].forEach { union(it.rect) } }, n.text, n.rect))
            } else {
                out.addAll(groups.flatten()) // 칸 하나에 떨어진 글자 여러 곳: 줄마다 따로
            }
        }
        // 남은 OCR 줄 = 그림 속 글자. 이미 그린 상자와 겹치면 같은 글자로 보고 뺌
        ocr.forEachIndexed { i, o ->
            if (!used[i] && out.none { overlapArea(it.rect, o.rect) >= 0.3f }) out.add(o)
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
        handler.removeCallbacks(rerun)
        runCatching { wm.removeView(overlay); wm.removeView(button) }
        super.onDestroy()
    }
}
