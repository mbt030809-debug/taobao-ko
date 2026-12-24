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
    data class Item(val id: Int, val rect: Rect, val text: String)

    /** 실제로 그린 번역 상자. rect 는 화면 좌표. 글이 같고 자리가 같으면 찍히는 모습도 같음. */
    data class Box(val rect: Rect, val text: String)

    companion object {
        /** 원문 자리 r(아래 주석 높이 pad 포함)이 area 에 걸치는지. */
        fun touches(r: Rect, area: Rect, pad: Int) =
            r.left < area.right && area.left < r.right && r.top < area.bottom && area.top < r.bottom + pad
    }

    private class Laid(val item: Item, val lines: Int, val layout: StaticLayout)

    private var laid = emptyMap<Int, Laid>() // id → 만든 글자 배치 (같은 글·자리면 다시 씀)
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

    /** 지금 그려 둔 상자들(onDraw 의 배경 자리, 글자 번짐 여유 포함). 전체 캡처에는 이 자리가 함께 찍힘. */
    fun drawnBoxes(): List<Box> = items.mapIndexed { i, it ->
        val r = it.rect
        val right = r.left + ceil(boxWidths[i] + 2 * dp).toInt() + 1
        Box(Rect(r.left - 1, r.bottom, right, r.bottom + layouts[i].height + ceil(dp).toInt()), it.text)
    }

    fun setExcludeRects(rects: List<Rect>) {
        if (excludeRects != rects) {
            excludeRects = rects.map { Rect(it) }
            invalidate()
        }
    }

    /** area 에 걸친 상자를 바로 숨김(null 이면 전부). 글자 배치는 남겨 다시 띄울 때 씀. */
    fun hide(area: Rect? = null, pad: Int = 0) {
        val keep = items.indices.filter { area != null && !touches(items[it].rect, area, pad) }
        if (keep.size == items.size) return
        val oldLayouts = layouts
        val oldWidths = boxWidths
        layouts = keep.map { oldLayouts[it] }
        boxWidths = IntArray(keep.size) { oldWidths[keep[it]] }
        items = keep.map { items[it] }
        invalidate()
    }

    fun show(list: List<Item>, sources: List<Rect> = list.map { it.rect }) {
        items = list
        room = IntArray(list.size) { i ->
            val r = list[i].rect
            sources.filter { it.top >= r.bottom - r.height() / 4 && it.top > r.top && it.left < r.right && it.right > r.left }
                .minOfOrNull { max(0, it.top - r.bottom) } ?: Int.MAX_VALUE
        }
        val next = HashMap<Int, Laid>()
        layouts = list.mapIndexed { i, it ->
            val lines = linesFor(room[i])
            val old = laid[it.id]?.takeIf { o -> o.item == it && o.lines == lines }
            val layout = old?.layout ?: fit(it.text, it.rect, lines)
            next[it.id] = Laid(it, lines, layout)
            layout
        }
        laid = next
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
    private fun linesFor(space: Int) = if (space >= 10 * dp * 2.4f) 2 else 1

    private fun fit(text: String, r: Rect, lines: Int): StaticLayout {
        val w = max(r.width(), (48 * dp).toInt())
        return makeLayout(text, w, lines)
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
