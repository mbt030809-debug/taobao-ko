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
    // bg: 원문 주변 배경색. key·anchor: 스크롤 따라가기용(접근성 글자와 그 칸 위치)
    data class Item(val rect: Rect, val text: String, val bg: Int = Color.WHITE, val key: String? = null, val anchor: Rect? = null)

    private var items = emptyList<Item>()
    private val dp = resources.displayMetrics.density
    private val bg = Paint() // 불투명: 원문이 비치지 않게
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val loc = IntArray(2)

    // 스크롤 중: 접근성 스크롤 소식은 앱이 0.1초마다만 보내서, 그 사이엔 마지막 속도로 이어서 움직여 그림
    private var moveBox: Rect? = null
    private var vx = 0f // px/ms
    private var vy = 0f
    private var since = 0L
    private val fits = HashMap<Triple<String, Int, Int>, Triple<StaticLayout, Int, Int>>() // 글자 맞춤 결과(매 프레임 다시 안 재게)

    val shown get() = items

    fun show(list: List<Item>) {
        items = list
        moveBox = null
        invalidate()
    }

    /** 스크롤 소식 받음: list = 지금 실제 자리, 다음 소식까지 box 안 상자는 (vx, vy)로 이어서 움직임. */
    fun follow(list: List<Item>, box: Rect, vx: Float, vy: Float, eventTime: Long) {
        items = list
        moveBox = box
        this.vx = vx
        this.vy = vy
        since = eventTime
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
        val pad = (2 * dp).toInt()
        val box = moveBox
        // 소식 뒤 0.15초까지만 이어서 움직이고, 그 뒤엔 마지막 실제 자리로
        val elapsed = SystemClock.uptimeMillis() - since
        val t = if (elapsed in 0..149) elapsed else 0L
        for (it in items) {
            bg.color = it.bg or 0xFF000000.toInt()
            val r = Rect(it.rect).apply { inset(-pad, -pad) } // 원문 글자 가장자리까지 가림
            val (l, w, h) = fit(it.text, r)
            l.paint.color = if (Color.luminance(it.bg) > 0.5f) 0xFF111111.toInt() else Color.WHITE // 배경에 맞춰 읽히는 글자색
            val moving = box != null && box.contains(it.rect.centerX(), it.rect.centerY())
            c.save()
            if (moving) {
                c.clipRect(box!!) // 목록 밖(상단·하단 탭)으로 넘어가 그리지 않게
                c.translate(vx * t, vy * t)
            }
            c.drawRect(r.left.toFloat(), r.top.toFloat(), (r.left + w).toFloat(), (r.top + h).toFloat(), bg)
            c.translate(r.left.toFloat(), r.top + (h - l.height) / 2f)
            l.draw(c)
            c.restore()
        }
        c.restore()
        if (box != null && elapsed < 150 && (vx != 0f || vy != 0f)) postInvalidateOnAnimation()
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
