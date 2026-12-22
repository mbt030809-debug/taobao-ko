package com.mbt.taobaoko

import android.content.Context
import android.graphics.Canvas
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
    data class Item(val rect: Rect, val text: String)

    private var items = emptyList<Item>()
    private var room = IntArray(0) // 상자마다 바로 아래 원문까지 비어 있는 높이
    private var excludeRects = emptyList<Rect>() // 키보드·영상 창 영역: 이 위에는 번역을 그리지 않음
    private val dp = resources.displayMetrics.density
    private val bg = Paint().apply { color = 0x80FFFFFF.toInt() } // 흰색, 50% 투명
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10 * dp // 모든 주석 글자 크기 10dp
        color = 0xFF1558B0.toInt() // 원문과 구별되는 파란 글씨
    }
    private var layouts = emptyList<StaticLayout>() // show() 때 만든 글자 배치 캐시
    private var boxWidths = IntArray(0) // 상자마다 배경 너비(캐시)
    private val loc = IntArray(2)

    val shown get() = items

    fun setExcludeRects(rects: List<Rect>) {
        if (excludeRects != rects) {
            excludeRects = rects.map { Rect(it) }
            invalidate()
        }
    }

    fun show(list: List<Item>, sources: List<Rect> = list.map { it.rect }) {
        items = list
        room = IntArray(list.size) { i ->
            val r = list[i].rect
            sources.filter { it.top >= r.bottom - r.height() / 4 && it.top > r.top && it.left < r.right && it.right > r.left }
                .minOfOrNull { max(0, it.top - r.bottom) } ?: Int.MAX_VALUE
        }
        layouts = list.mapIndexed { i, it -> fit(it.text, it.rect, room[i]) }
        boxWidths = IntArray(layouts.size) { i ->
            val l = layouts[i]
            if (l.lineCount == 0) 0
            else min(ceil((0 until l.lineCount).maxOf { n -> l.getLineWidth(n) }).toInt(), l.width)
        }
        invalidate()
    }

    private fun makeLayout(text: String, w: Int, lines: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, tp, w)
            .setIncludePad(false)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    /** 주석 글자 배치. 크기는 모두 같음(10dp). 아래가 비어 있으면 두 줄까지, 길면 … */
    private fun fit(text: String, r: Rect, space: Int): StaticLayout {
        val size = 10 * dp
        val w = max(r.width(), (48 * dp).toInt())
        return makeLayout(text, w, if (space >= size * 2.4f) 2 else 1)
    }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        getLocationOnScreen(loc) // 화면 좌표 → 이 뷰 좌표
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        excludeRects.forEach { c.clipOutRect(it) } // 키보드·영상 창 제외
        items.forEachIndexed { i, it ->
            val l = layouts[i]
            val w = boxWidths[i]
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
