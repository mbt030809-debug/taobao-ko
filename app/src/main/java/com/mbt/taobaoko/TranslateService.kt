package com.mbt.taobaoko

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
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
 *  1) 화면 캡처(그림 속 글자용) + 접근성으로 화면 글자·위치 읽기
 *  2) 글자 번역해 먼저 표시 → 그림 속 글자 OCR 번역 추가 표시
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

    private data class Src(val rect: Rect, val text: String)

    private lateinit var wm: WindowManager
    private lateinit var overlay: OverlayView
    private lateinit var button: TextView
    private lateinit var buttonLp: WindowManager.LayoutParams
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val rerun = Runnable { translateScreen(manual = false) }
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var job: Job? = null
    private var on = false
    private var inTarget = false
    private var shownTexts = emptySet<String>() // 지금 번역해 둔 화면의 글자들 (화면 바뀜 감지용)
    private var lastCheck = 0L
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
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (pkg in TARGETS && isBigScroll(e)) schedule()
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (pkg in TARGETS) checkPageChanged()
        }
    }

    private fun isBigScroll(e: AccessibilityEvent): Boolean {
        val src = e.source ?: return false
        val r = Rect().also { src.getBoundsInScreen(it) }
        return r.height() >= screenH * 0.4f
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

    private fun translateScreen(manual: Boolean) {
        job?.cancel()
        overlay.show(emptyList())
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
                delay(80) // 지운 오버레이가 캡처에 안 찍히게
                val shot = screenshot()
                val root = targetRoot()
                val nodes = root?.let { collectNodes(it) }.orEmpty()
                shownTexts = nodes.map { it.text }.toSet()
                val items = ArrayList<OverlayView.Item>()
                addTranslated(nodes, items)
                val ocr = shot.bmp?.let { ocrLines(it) }.orEmpty()
                    .filter { o -> nodes.none { it.rect.contains(o.rect.centerX(), o.rect.centerY()) } }
                addTranslated(ocr, items)
                val capture = if (shot.bmp == null) ", 캡처 실패(코드 ${shot.error})" else ""
                val app = root?.packageName ?: "대상 앱 창 못 찾음"
                status("$app: 글자 ${nodes.size} · 그림 글자 ${ocr.size} 번역$capture",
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

    /** 번역하면서 8개마다 바로 보여 줌. */
    private suspend fun addTranslated(src: List<Src>, out: MutableList<OverlayView.Item>) {
        src.forEachIndexed { i, s ->
            out.add(OverlayView.Item(s.rect, Zh2Ko.translate(s.text)))
            if (i % 8 == 7 || i == src.lastIndex) {
                kotlin.coroutines.coroutineContext.ensureActive()
                overlay.show(out.toList())
            }
        }
    }

    private fun status(msg: String, toast: Boolean) {
        lastStatus = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date()) + " " + msg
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
        return out.filter { a ->
            out.none { b -> b !== a && a.rect.contains(b.rect) && a.text != b.text && a.text.contains(b.text) }
        }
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
    } finally {
        bmp.recycle()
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
