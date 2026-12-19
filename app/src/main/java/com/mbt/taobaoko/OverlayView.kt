package com.mbt.taobaoko

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import kotlin.math.max
import kotlin.math.min

/** 번역문을 원래 중국어 위치에 덮어 그림. 터치는 아래 앱으로 그대로 통과. */
class OverlayView(ctx: Context) : View(ctx) {
    data class Item(val rect: Rect, val text: String)

    private var items = emptyList<Item>()
    private val dp = resources.displayMetrics.density
    private val bg = Paint().apply { color = 0xF2FFFFF0.toInt() }
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF111111.toInt() }
    private val loc = IntArray(2)

    fun show(list: List<Item>) {
        items = list
        invalidate()
    }

    private fun makeLayout(text: String, w: Int, size: Float): StaticLayout {
        tp.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, tp, w).build()
    }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        getLocationOnScreen(loc) // 화면 좌표 → 이 뷰 좌표
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        val minSize = 9 * dp
        for (it in items) {
            val r = it.rect
            val w = max(r.width(), (40 * dp).toInt())
            var size = min(max(r.height() * 0.75f, minSize), 15 * dp)
            var l = makeLayout(it.text, w, size)
            while (l.height > r.height() && size > minSize) {
                size -= dp
                l = makeLayout(it.text, w, size)
            }
            // 큰 영역(설명이 붙은 카드 등)은 글자 부분만 덮어 그림을 가리지 않게
            val h = if (r.height() <= l.height * 2) max(l.height, r.height()) else l.height
            c.drawRect(r.left.toFloat(), r.top.toFloat(), (r.left + w).toFloat(), (r.top + h).toFloat(), bg)
            c.save()
            c.translate(r.left.toFloat(), r.top + (h - l.height) / 2f)
            l.draw(c)
            c.restore()
        }
        c.restore()
    }
}
