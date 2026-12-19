package com.mbt.taobaoko

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * 대상 앱(타오바오·징동)이 앞에 있을 때 '한' 버튼 표시. 켜면:
 *  1) 접근성으로 화면 글자(중국어) + 위치 읽기
 *  2) 화면 캡처 → 그림 속 중국어 OCR (글자 노드가 없는 곳만)
 *  3) 폰 안에서 번역 → 같은 위치에 덮어 그림
 * 스크롤·화면 이동 시 지우고, 멈추면 0.7초 뒤 다시 번역.
 */
class TranslateService : AccessibilityService() {
    companion object {
        // 버튼이 뜨는 앱: 타오바오, 징동
        val TARGETS = setOf("com.taobao.taobao", "com.jingdong.app.mall")
        @Volatile var running = false
    }

    private data class Src(val rect: Rect, val text: String)

    private lateinit var wm: WindowManager
    private lateinit var overlay: OverlayView
    private lateinit var button: TextView
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val rerun = Runnable { translateScreen() }
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var job: Job? = null
    private var on = false
    private var inTarget = false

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
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - size
            y = resources.displayMetrics.heightPixels * 2 / 5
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
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        wm.updateViewLayout(button, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) toggle()
            }
            true
        }
        wm.addView(button, lp)
        paintButton()
    }

    private fun paintButton() {
        (button.background as GradientDrawable).setColor(if (on) 0xE01E6FE8.toInt() else 0xB0606060.toInt())
    }

    private fun toggle() {
        on = !on
        paintButton()
        if (on) translateScreen() else clear()
    }

    private fun clear() {
        handler.removeCallbacks(rerun)
        job?.cancel()
        overlay.show(emptyList())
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
                }
                if (inTarget) schedule() else clear()
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (pkg in TARGETS) schedule()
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

    private fun translateScreen() {
        job?.cancel()
        overlay.show(emptyList())
        job = scope.launch {
            delay(80) // 지운 오버레이가 캡처에 안 찍히게
            val root = rootInActiveWindow ?: return@launch
            if (root.packageName?.toString() !in TARGETS) return@launch
            val nodes = collectNodes(root)
            val ocr = screenshot()?.let { ocrLines(it) }.orEmpty()
                .filter { o -> nodes.none { it.rect.contains(o.rect.centerX(), o.rect.centerY()) } }
            val items = try {
                (nodes + ocr).map { OverlayView.Item(it.rect, Zh2Ko.translate(it.text)) }
            } catch (e: Exception) {
                if (!isActive) return@launch
                Toast.makeText(this@TranslateService, "번역 실패: 앱에서 번역 모델을 먼저 받아 주세요", Toast.LENGTH_LONG).show()
                on = false; paintButton()
                return@launch
            }
            if (isActive) overlay.show(items)
        }
    }

    /** 화면에 보이는 중국어 글자 노드. 자식 글자를 다시 모아 담은 부모는 뺌. */
    private fun collectNodes(root: AccessibilityNodeInfo): List<Src> {
        val out = ArrayList<Src>()
        val screen = Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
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

    /** 결제 화면 등 캡처가 막힌 곳이면 null (그때는 글자 노드만 번역). */
    private suspend fun screenshot(): Bitmap? = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                val hb = r.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                hb.close()
                cont.resume(bmp)
            }
            override fun onFailure(code: Int) = cont.resume(null)
        })
    }

    private suspend fun ocrLines(bmp: Bitmap): List<Src> = try {
        recognizer.process(InputImage.fromBitmap(bmp, 0)).await()
            .textBlocks.flatMap { it.lines }
            .filter { hasChinese(it.text) && it.boundingBox != null }
            .map { Src(it.boundingBox!!, it.text) }
    } catch (e: Exception) {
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
