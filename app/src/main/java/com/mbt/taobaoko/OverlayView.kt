package com.mbt.taobaoko

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** 번역문을 원문 바로 아래에 작은 주석으로 그림(원문은 안 가림). 터치는 아래 앱으로 그대로 통과. */
class OverlayView(ctx: Context) : View(ctx) {
    // bg: 원문 주변 배경색
    data class Item(val rect: Rect, val text: String, val bg: Int = Color.WHITE)

    private var items = emptyList<Item>()
    private var room = IntArray(0) // 상자마다 바로 아래 원문까지 비어 있는 높이
    private var excludeRects = emptyList<Rect>() // 키보드·영상 창 영역: 이 위에는 번역을 그리지 않음
    private val dp = resources.displayMetrics.density
    private val bg = Paint()
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val loc = IntArray(2)

    val shown get() = items

    fun setExcludeRects(rects: List<Rect>) {
        if (excludeRects != rects) {
            excludeRects = rects.map { Rect(it) }
            invalidate()
        }
    }

    fun show(list: List<Item>) {
        items = list
        room = IntArray(list.size) { i ->
            val r = list[i].rect
            list.filter { it.rect.top >= r.bottom - r.height() / 4 && it.rect.top > r.top && it.rect.left < r.right && it.rect.right > r.left }
                .minOfOrNull { max(0, it.rect.top - r.bottom) } ?: Int.MAX_VALUE
        }
        invalidate()
    }

    private fun makeLayout(text: String, w: Int, size: Float, lines: Int): StaticLayout {
        val p = TextPaint(tp).apply { textSize = size }
        return StaticLayout.Builder.obtain(text, 0, text.length, p, w)
            .setIncludePad(false)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    /**
     * 주석 글자 배치. 원문 글자보다 작게(8~11dp). 아래가 비어 있으면 두 줄까지,
     * 좁으면 한 줄로 하고 글자를 줄여 봄(그래도 길면 …).
     */
    private fun fit(text: String, r: Rect, space: Int): StaticLayout {
        val w = max(r.width(), (48 * dp).toInt())
        var size = (r.height() * 0.6f).coerceIn(8 * dp, 11 * dp)
        val lines = if (space >= size * 2.4f) 2 else 1
        var l = makeLayout(text, w, size, lines)
        while (l.getEllipsisCount(l.lineCount - 1) > 0 && size > 7 * dp) {
            size = max(7 * dp, size * 0.9f)
            l = makeLayout(text, w, size, lines)
        }
        return l
    }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        getLocationOnScreen(loc) // 화면 좌표 → 이 뷰 좌표
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        excludeRects.forEach { c.clipOutRect(it) } // 키보드·영상 창 제외
        items.forEachIndexed { i, it ->
            val l = fit(it.text, it.rect, room[i])
            val light = Color.luminance(it.bg) > 0.5f
            l.paint.color = if (light) 0xFF1558B0.toInt() else 0xFFAFD2FF.toInt() // 원문과 구별되는 파란 글씨
            bg.color = (it.bg and 0x00FFFFFF) or (0xE6 shl 24)
            val w = min(ceil((0 until l.lineCount).maxOf { n -> l.getLineWidth(n) }).toInt(), l.width)
            c.save()
            c.translate(it.rect.left.toFloat(), it.rect.bottom.toFloat())
            c.drawRect(0f, 0f, w + 2 * dp, l.height.toFloat(), bg)
            c.translate(dp, 0f)
            l.draw(c)
            c.restore()
        }
        c.restore()
    }
}
