package com.mbt.taobaoko

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import kotlin.math.max
import kotlin.math.min

/** 번역문을 원래 중국어 위치에 덮어 그림. 터치는 아래 앱으로 그대로 통과. */
class OverlayView(ctx: Context) : View(ctx) {
    // bg: 원문 주변 배경색. key·anchor: 스크롤 따라가기용(접근성 글자와 화면 클리핑 없는 실제 칸 위치)
    data class Item(val rect: Rect, val text: String, val bg: Int = Color.WHITE, val key: String? = null, val anchor: Rect? = null)

    private var items = emptyList<Item>()
    private var excludeRects = emptyList<Rect>() // 키보드·영상 창 영역: 이 위에는 번역창을 그리지 않음
    private val dp = resources.displayMetrics.density
    private val bg = Paint() // 불투명: 원문이 비치지 않게
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val loc = IntArray(2)

    // 스크롤 중: 이전 자리에서 새 자리까지 0.1초 동안 이어 그림(앞서 예측하지 않아 지나치지 않음)
    private var moveBox: Rect? = null
    private var moved = emptySet<Item>()
    private var dx = 0
    private var dy = 0
    private var since = 0L
    private val fits = HashMap<Triple<String, Int, Int>, Triple<StaticLayout, Int, Int>>() // 글자 맞춤 결과(매 프레임 다시 안 재게)

    val shown get() = items

    fun setExcludeRects(rects: List<Rect>) {
        if (excludeRects != rects) {
            excludeRects = rects.map { Rect(it) }
            invalidate()
        }
    }

    fun show(list: List<Item>) {
        items = list
        moveBox = null
        moved = emptySet()
        invalidate()
    }

    /** 스크롤 소식 받음: list = 지금 실제 자리, moved = 그중 (dx, dy)만큼 움직인 상자. */
    fun follow(list: List<Item>, moved: Set<Item>, box: Rect, dx: Int, dy: Int) {
        items = list
        this.moved = moved
        moveBox = box
        this.dx = dx
        this.dy = dy
        since = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    private fun makeLayout(text: String, w: Int, size: Float): StaticLayout {
        // 배치를 저장해 두고 다시 쓰므로 글자 크기별로 따로 붓을 둠
        val p = TextPaint(tp).apply { textSize = size }
        return StaticLayout.Builder.obtain(text, 0, text.length, p, w).setIncludePad(false).build()
    }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        getLocationOnScreen(loc) // 화면 좌표 → 이 뷰 좌표
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        excludeRects.forEach { c.clipOutRect(it) } // 키보드·영상 창 제외
        val pad = (2 * dp).toInt()
        val box = moveBox
        val elapsed = (SystemClock.uptimeMillis() - since).coerceAtLeast(0L)
        val left = 1f - min(elapsed, 100L) / 100f // 새 자리까지 남은 비율
        for (it in items) {
            bg.color = it.bg or 0xFF000000.toInt()
            val r = Rect(it.rect).apply { inset(-pad, -pad) } // 원문 글자 가장자리까지 가림
            val (l, w, h) = fit(it.text, r)
            l.paint.color = if (Color.luminance(it.bg) > 0.5f) 0xFF111111.toInt() else Color.WHITE // 배경에 맞춰 읽히는 글자색
            val moving = box != null && it in moved
            c.save()
            if (moving) {
                c.clipRect(box!!) // 목록 밖(상단·하단 탭)으로 넘어가 그리지 않게
                c.translate(-dx * left, -dy * left)
            }
            c.drawRect(r.left.toFloat(), r.top.toFloat(), (r.left + w).toFloat(), (r.top + h).toFloat(), bg)
            c.translate(r.left.toFloat(), r.top + (h - l.height) / 2f)
            l.draw(c)
            c.restore()
        }
        c.restore()
        if (box != null && elapsed < 100) postInvalidateOnAnimation()
    }

    /** 상자 크기에 맞춘 글자 배치. 한 줄이 상자 높이에 꽉 차는 크기부터, 상자에 들어갈 때까지 줄임. */
    private fun fit(text: String, r: Rect): Triple<StaticLayout, Int, Int> = fits.getOrPut(Triple(text, r.width(), r.height())) {
        if (fits.size > 500) fits.clear()
        val minSize = 7 * dp
        val w = max(r.width(), (24 * dp).toInt())
        var size = min(max(r.height() / 1.25f, minSize), 24 * dp)
        var l = makeLayout(text, w, size)
        while (l.height > r.height() && size > minSize) {
            size = max(minSize, size * 0.9f)
            l = makeLayout(text, w, size)
        }
        // 큰 영역(설명이 붙은 카드 등)은 글자 부분만 덮어 그림을 가리지 않게
        val h = if (r.height() <= l.height * 2) max(l.height, r.height()) else l.height
        Triple(l, w, h)
    }
}
