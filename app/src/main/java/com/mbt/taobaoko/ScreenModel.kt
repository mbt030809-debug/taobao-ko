package com.mbt.taobaoko

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 상자에 가린 항목의 기준: 그때 걸친 상자들과, 상자까지 찍힌 그대로의 모습.
 * 상자는 반투명이라 아래 글이 바뀌면 같은 상자 아래의 모습도 (절반만큼) 달라짐.
 */
class Under(val boxes: Set<OverlayView.Box>, val raw: Signature)

/**
 * 화면에서 읽은 글자 하나. node 는 접근성 노드(같은 칸인지 보는 보조 값, 그림 속 글자는 null).
 * anchor 는 그 노드의 칸 자리(rect 는 OCR 줄 자리일 수 있음). nodeOnly 는 OCR 이 못 찾은 노드 글자.
 * masked 는 우리 번역 상자에 걸린 OCR 줄: 옛 항목과 짝지을 수는 있지만 새 항목이 되지 않음.
 */
class Seen(
    val rect: Rect, val text: String, val node: Any?, val windowId: Int,
    val anchor: Rect? = null, val nodeOnly: Boolean = false, val masked: Boolean = false,
)

/** 번역 단계. 올라가기만 함: 없음 → 초벌(Google·오프라인) → 확정(Gemini·사전·저장). */
enum class Level { NONE, DRAFT, FINAL }

/**
 * 화면 한 자리의 모습: 자리를 16×4 칸으로 나눈 평균 밝기(0~255).
 * -1 은 '모름 칸'(화면 밖·마스크)이고 비교에서 뺌.
 */
class Signature private constructor(private val cells: IntArray) {
    /** 비슷함: 유효 칸의 평균 차이 ≤ 6 이고, 24 넘게 다른 칸이 2개 이하. */
    fun similar(other: Signature) = within(other, mean = 6, big = 24, bigCount = 2)

    /** 거의 같음: 글자를 확인하기 전에 되살릴 때 쓰는 좁은 기준. */
    fun same(other: Signature) = within(other, mean = 2, big = 12, bigCount = 0)

    /** 양쪽 다 아는 칸이 비교할 만큼 있음. */
    fun comparable(other: Signature) = cells.indices.count { cells[it] >= 0 && other.cells[it] >= 0 } >= MIN_CELLS

    /** 양쪽 다 아는 칸 중 크게 다른 칸이 있음(칸이 적어도 판단). */
    fun anyBig(other: Signature) =
        cells.indices.any { cells[it] >= 0 && other.cells[it] >= 0 && abs(cells[it] - other.cells[it]) > 24 }

    /** 모르는 칸만 other 값으로 채움. */
    fun filled(other: Signature) = Signature(IntArray(cells.size) { if (cells[it] >= 0) cells[it] else other.cells[it] })

    private fun within(other: Signature, mean: Int, big: Int, bigCount: Int): Boolean {
        var count = 0
        var sum = 0
        var over = 0
        for (i in cells.indices) {
            if (cells[i] < 0 || other.cells[i] < 0) continue
            val d = abs(cells[i] - other.cells[i])
            count++
            sum += d
            if (d > big) over++
        }
        return count >= MIN_CELLS && sum <= mean * count && over <= bigCount
    }

    companion object {
        private const val COLS = 16
        private const val ROWS = 4
        private const val MIN_CELLS = COLS * ROWS / 4 // 유효 칸이 이보다 적으면 비슷하다고 하지 않음

        /**
         * r·mask 는 화면 좌표, x·y 는 비트맵 왼쪽 위의 화면 좌표. 자리가 비트맵 밖이면 null.
         * mask 에 조금이라도 걸친 칸은 '모름'.
         */
        fun of(bmp: Bitmap, r: Rect, x: Int, y: Int, mask: List<Rect> = emptyList()): Signature? {
            val c = Rect(r).apply { offset(-x, -y) }
            if (c.isEmpty || !Rect.intersects(c, Rect(0, 0, bmp.width, bmp.height))) return null
            val w = c.width()
            val h = c.height()
            val clip = Rect(c).apply { intersect(0, 0, bmp.width, bmp.height) }
            val px = IntArray(clip.width() * clip.height())
            bmp.getPixels(px, 0, clip.width(), clip.left, clip.top, clip.width(), clip.height())
            val cells = IntArray(COLS * ROWS) { -1 }
            for (row in 0 until ROWS) for (col in 0 until COLS) {
                val left = c.left + col * w / COLS
                val top = c.top + row * h / ROWS
                val cell = Rect(left, top, max(left + 1, c.left + (col + 1) * w / COLS), max(top + 1, c.top + (row + 1) * h / ROWS))
                val onScreen = Rect(cell).apply { offset(x, y) }
                if (mask.any { Rect.intersects(it, onScreen) }) continue
                if (!cell.intersect(clip)) continue
                var sum = 0L
                for (py in cell.top until cell.bottom) for (qx in cell.left until cell.right) {
                    val p = px[(py - clip.top) * clip.width() + (qx - clip.left)]
                    sum += (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8
                }
                cells[row * COLS + col] = (sum / (cell.width() * cell.height())).toInt()
            }
            return Signature(cells)
        }
    }
}

/** 화면 항목. rect 는 바꾸지 않음(자리가 바뀌면 새 항목을 만듦). */
class ScreenItem(
    val id: Int, key: String, source: String, val rect: Rect, node: Any?, val windowId: Int,
    anchor: Rect? = null,
) {
    var key = key
        private set
    var source = source
        private set
    /** node 가 있으면 key 는 그 노드의 글자임. */
    var node = node
        private set
    var anchor = anchor
        private set

    /** true: 움직였거나 확인하지 못해 화면에 안 그림. 다시 확인하면 false. */
    var hidden = false
    /** 처음 확인했을 때 rect 자리의 모습. 유지하는 동안 바꾸지 않음. null = 모름. */
    var signature: Signature? = null
    /** 상자에 가려 있을 때의 기준. 가리지 않으면 null. */
    var under: Under? = null
    var translation: String? = null
        private set
    var level = Level.NONE
        private set

    /** 번역 결과를 받음. 원문 그대로이거나 더 낮은 단계면 버림. 바뀌었으면 true. */
    fun offer(text: String, newLevel: Level): Boolean {
        if (text.trim() == source.trim() || newLevel < level) return false
        if (newLevel == level && text == translation) return false
        translation = text
        level = newLevel
        return true
    }

    /**
     * 글에서 숫자만 바뀌었으면(남은 시간·판매량) 번역문의 숫자를 새 숫자로 갈아 끼우고 true.
     * 번역문의 숫자가 원문 숫자와 1:1 로 대응하지 않으면 아무것도 안 바꾸고 false.
     */
    fun renumber(newText: String): Boolean {
        val newKey = ScreenModel.keyOf(newText)
        if (newKey.replace(digits, "#") != key.replace(digits, "#")) return false
        val tr = translation
        if (tr != null) {
            val olds = digits.findAll(key).map { it.value }.toList()
            val news = digits.findAll(newKey).map { it.value }.toList()
            if (digits.findAll(tr).map { it.value }.toList().sorted() != olds.sorted()) return false
            val map = HashMap<String, String>()
            for (i in olds.indices) {
                val before = map.put(olds[i], news[i])
                if (before != null && before != news[i]) return false // 같은 숫자가 서로 다르게 바뀜
            }
            translation = digits.replace(tr) { map[it.value] ?: it.value }
        }
        key = newKey
        source = newText
        forget() // 글이 바뀌어 옛 모습과 비교하지 않음
        return true
    }

    /** 저장한 모습을 버림. */
    fun forget() {
        signature = null
        under = null
    }

    fun takeFrom(old: ScreenItem) {
        translation = old.translation
        level = old.level
    }

    /** 노드가 화면에서 없어졌는데 글자는 그대로 보임: 그림 속 글자처럼 다룸. */
    fun dropNode() {
        node = null
        anchor = null
    }

    private companion object {
        val digits = Regex("[0-9]+")
    }
}

/** 비교 결과 개수(진단용). */
data class Diff(val kept: Int, val moved: Int, val added: Int, val removed: Int)

/** 지금 화면의 글자 항목. 주 스레드에서만 씀. */
class ScreenModel {
    private var nextId = 1 // 지워도 되돌리지 않음(그리기 캐시가 id 를 씀)

    var items: List<ScreenItem> = emptyList()
        private set
    /** 마지막으로 읽은 화면의 접근성 글자들 (화면 바뀜 감지용) */
    var nodeTexts: Set<String> = emptySet()
        private set

    fun clear() {
        items = emptyList()
        nodeTexts = emptySet()
    }

    /** 비교용 글: 문장 부호·공백을 뺀 글과 그 안의 숫자. */
    private class Read(key: String) {
        val core = key.filter { it.isLetterOrDigit() }
        val numbers = number.findAll(key).map { it.value }.toList()
        val han = core.count { it.code in 0x3400..0x9FFF }

        /** 완전히 같은 글. */
        fun equalTo(o: Read) = numbers == o.numbers && core == o.core

        /** OCR 흔들림으로 볼 수 있는 차이. 숫자가 다르거나 짧은 글(한자 5자 이하)이 다르면 아님. */
        fun closeTo(o: Read, limit: Int) = equalTo(o) ||
            (numbers == o.numbers && han >= 6 && o.han >= 6 && distance(core, o.core) <= limit)

        /** 이 글이 whole 의 한 조각(OCR 이 줄을 나눠 읽거나 일부만 읽음). */
        fun partOf(whole: Read) = core.isNotEmpty() && core in whole.core && whole.numbers.containsAll(numbers)

        private fun distance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) {
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                }
                prev = cur.also { cur = prev }
            }
            return prev[b.length]
        }

        private companion object {
            val number = Regex("[0-9]+(\\.[0-9]+)?")
        }
    }

    /**
     * 새로 읽은 화면으로 바꿈. 같은 창끼리만 짝지음. 위에서부터 적용:
     * 1. 같은 글자(부호·공백 차이는 무시): 같은 노드 → 같은 자리 → 가장 가까운 거리.
     * 2. 그림 속 글자가 같은 자리에서 조금 다르게 읽힘(모습이 비슷하거나, 긴 글에서 한 글자): 옛 글·번역을 씀.
     * 3. 못 읽었거나 조각으로 읽혔는데 모습이 비슷한 옛 항목은 유지.
     * 4. 그 밖의 옛 항목은 버리고, 그 밖의 글자는 새 항목.
     * 전체 캡처에는 우리 상자(mask)가 찍힘. now 는 그 자리를 뺀 모습, raws 는 걸친 자리의 찍힌 그대로의 모습.
     * 가려서 비교할 수 없는 옛 항목은 유지하되, 같은 상자 아래의 모습이 달라지면 버림.
     * 자리가 사실상 같으면 옛 rect 를 그대로 씀. 유지하는 동안 저장한 모습은 바꾸지 않음.
     *
     * live: 지금 노드 → (글자 key, 칸 자리). now: rect 자리의 지금 모습(캡처가 없으면 빈 값).
     * keepable: 번역을 그려도 되는 자리. covered: 그 자리 위에 다른 창이 있음.
     */
    fun update(
        seen: List<Seen>, texts: Set<String>, windowId: Int, live: Map<Any, Pair<String, Rect>>,
        tolerance: Int, close: Int, now: Map<Rect, Signature?> = emptyMap(),
        keepable: (Rect) -> Boolean = { true }, covered: (Rect) -> Boolean = { false },
        mask: List<OverlayView.Box> = emptyList(), raws: Map<Rect, Signature?> = emptyMap(),
    ): Diff {
        val old = items
        val keys = seen.map { keyOf(it.text) }
        val reads = keys.map { Read(it) }
        val olds = old.map { Read(it.key) }
        val match = IntArray(seen.size) { -1 }
        val used = BooleanArray(old.size)

        fun near(a: Rect, b: Rect): Boolean = Companion.near(a, b, tolerance)
        fun distance(a: Rect, b: Rect) = abs(a.centerX() - b.centerX()) + abs(a.centerY() - b.centerY())
        fun samePlace(a: Rect, b: Rect, min: Float) = iou(a, b) >= min ||
            (abs(a.centerX() - b.centerX()) <= close && abs(a.centerY() - b.centerY()) <= close)
        // true: 그대로, false: 바뀜, null: 모름(가렸거나 저장한 모습이 없음)
        fun look(o: Int, strict: Boolean): Boolean? {
            val m = old[o]
            val cover = covering(m.rect, mask)
            val base = m.under?.takeIf { cover.isNotEmpty() && it.boxes == cover }
            val raw = raws[m.rect]
            if (base != null && raw != null && !base.raw.same(raw)) return false
            val before = m.signature
            val after = now[m.rect]
            if (before != null && after != null) {
                if (before.comparable(after)) return if (strict) before.same(after) else before.similar(after)
                if (before.anyBig(after)) return false
            }
            return if (base != null && raw != null) true else null
        }
        fun looks(o: Int, strict: Boolean = false) = look(o, strict) == true
        fun pair(n: Int, o: Int) {
            if (match[n] < 0 && !used[o]) {
                match[n] = o
                used[o] = true
            }
        }
        fun pairWhere(ok: (Int, Int) -> Boolean) {
            for (n in seen.indices) {
                if (match[n] >= 0) continue
                val o = old.indices.firstOrNull { !used[it] && seen[n].windowId == old[it].windowId && ok(n, it) }
                if (o != null) pair(n, o)
            }
        }
        fun same(n: Int, o: Int) = reads[n].equalTo(olds[o])
        pairWhere { n, o -> same(n, o) && seen[n].node != null && seen[n].node == old[o].node && near(seen[n].rect, old[o].rect) }
        pairWhere { n, o -> same(n, o) && seen[n].node != null && seen[n].node == old[o].node }
        pairWhere { n, o -> same(n, o) && near(seen[n].rect, old[o].rect) }
        pairWhere { n, o -> same(n, o) && samePlace(seen[n].rect, old[o].rect, 0.6f) }
        // 옮겨 감: 옛 자리의 모습이 그대로면 그 글은 아직 거기 있으므로 옮기지 않음
        seen.indices.filter { match[it] < 0 }
            .flatMap { n ->
                old.indices.filter { !used[it] && seen[n].windowId == old[it].windowId && same(n, it) && !looks(it, strict = true) }
                    .map { n to it }
            }
            .sortedBy { (n, o) -> distance(seen[n].rect, old[o].rect) }
            .forEach { (n, o) -> pair(n, o) }
        // 노드 글자는 정확하므로 다르면 바뀐 것. 아래는 OCR 로만 읽은 글자
        pairWhere { n, o ->
            seen[n].node == null && samePlace(seen[n].rect, old[o].rect, 0.6f) && looks(o) &&
                (reads[n].closeTo(olds[o], max(1, olds[o].core.length / 8)) || reads[n].partOf(olds[o]))
        }
        pairWhere { n, o ->
            seen[n].node == null && samePlace(seen[n].rect, old[o].rect, 0.3f) && reads[n].closeTo(olds[o], 1)
        }

        // 짝이 없는 옛 항목 중 모습이 그대로인 것. 노드가 다른 글이 됐거나 옮겨 갔으면 뺌
        val stay = old.indices.filter { o ->
            val m = old[o]
            if (used[o] || m.windowId != windowId || !keepable(m.rect)) return@filter false
            val seenSame = look(o, strict = m.hidden)
            // 우리 상자에 가려 모르는 항목은 유지(숨긴 것과 다른 창이 덮은 것은 제외)
            val blind = seenSame == null && !m.hidden && !covered(m.rect) && covering(m.rect, mask).isNotEmpty()
            if (seenSame != true && !blind) return@filter false
            val cur = m.node?.let { live[it] } ?: return@filter true
            val anchor = m.anchor
            cur.first == m.key && anchor != null && near(cur.second, anchor)
        }.toMutableSet()
        // 새로 읽은 글자가 유지할 항목 자리에 있으면: 그 조각이면 버리고, 다른 글이면 옛 것을 버림
        val dropped = BooleanArray(seen.size)
        val matched = seen.indices.filter { match[it] >= 0 && looks(match[it]) }.map { match[it] }
        for (n in seen.indices) {
            if (match[n] >= 0) continue
            val s = seen[n]
            if (s.masked) { // 우리 번역 글을 읽었을 수 있음: 새 항목으로 만들지 않음
                dropped[n] = true
                continue
            }
            val under = (stay + matched).filter { o -> max(cover(s.rect, old[o].rect), cover(old[o].rect, s.rect)) >= 0.3f }
            if (under.isEmpty()) continue
            // 여러 줄이 한 줄로 읽힘
            val joined = under.all { olds[it].partOf(reads[n]) } &&
                under.sumOf { olds[it].core.length } >= reads[n].core.length - 1 &&
                reads[n].numbers.all { x -> under.any { x in olds[it].numbers } }
            val piece = under.any { cover(s.rect, old[it].rect) >= 0.5f && reads[n].partOf(olds[it]) }
            if (s.node == null && (joined || piece)) dropped[n] = true else stay.removeAll(under.toSet())
        }

        var kept = 0
        var moved = 0
        var added = 0
        val next = ArrayList<ScreenItem>()
        for (n in seen.indices) {
            if (dropped[n]) continue
            val s = seen[n]
            val o = match[n]
            val prev = old.getOrNull(o)
            var stays = false
            if (prev != null) {
                // 한 번 그린 노드 항목은 칸이 그대로이고 새 OCR 줄이 칸 안이면 자리를 안 바꿈
                val anchor = s.anchor
                val box = anchor?.let { Rect(it).apply { inset(-tolerance, -tolerance) } }
                val fixed = s.node != null && s.node == prev.node && prev.translation != null &&
                    anchor != null && prev.anchor?.let { near(anchor, it) } == true &&
                    box != null && box.contains(prev.rect) && (s.nodeOnly || box.contains(s.rect))
                stays = fixed || near(s.rect, prev.rect) || (samePlace(s.rect, prev.rect, 0.6f) && (s.masked || looks(o)))
            }
            when {
                prev == null -> added++
                stays -> kept++
                else -> moved++
            }
            val rect = if (prev != null && stays) prev.rect else Rect(s.rect)
            // OCR 로만 읽었으면 옛 글을 그대로 씀(다시 번역하지 않게)
            val keepText = prev != null && s.node == null
            val key = if (keepText) prev!!.key else keys[n]
            var node = s.node
            var anchor = s.anchor
            if (keepText) {
                val cur = prev!!.node?.let { live[it] }
                if (cur != null && cur.first == key) {
                    node = prev.node
                    anchor = cur.second
                }
            }
            val item = ScreenItem(prev?.id ?: nextId++, key, if (keepText) prev!!.source else s.text, rect, node, s.windowId, anchor)
            if (prev != null) item.takeFrom(prev)
            val before = prev?.signature
            val current = now[rect]
            // OCR 이 못 찾은 노드 글자: 모습이 달라지고 위에 다른 창이나 다른 글이 있으면 가려진 것
            val differs = before != null && current != null &&
                (if (before.comparable(current)) !before.similar(current) else before.anyBig(current))
            item.hidden = s.nodeOnly && stays && differs &&
                (covered(rect) || seen.indices.any {
                    seen[it].node == null && !seen[it].masked && !reads[it].partOf(reads[n]) &&
                        cover(seen[it].rect, rect) >= 0.5f
                })
            item.signature = when {
                now.isEmpty() -> null
                item.hidden -> before
                stays && before != null -> if (current != null && !differs) before.filled(current) else before
                else -> current
            }
            // 글자로 다시 확인한 항목: 가린 기준을 새로 잡음
            item.under = if (item.hidden) prev?.under else under(rect, mask, raws)
            next.add(item)
        }
        for (o in stay.sorted()) {
            val m = old[o]
            if (m.node?.let { it !in live } == true) m.dropNode()
            m.hidden = false
            // 같은 상자면 처음 기준을 그대로 둠(천천히 바뀌어도 알아냄)
            if (m.under?.boxes != covering(m.rect, mask)) m.under = under(m.rect, mask, raws)
            next.add(m)
            kept++
        }
        items = next
        nodeTexts = texts
        return Diff(kept, moved, added, old.size - kept - moved)
    }

    private fun under(r: Rect, mask: List<OverlayView.Box>, raws: Map<Rect, Signature?>): Under? {
        val cover = covering(r, mask)
        val raw = raws[r]
        return if (cover.isEmpty() || raw == null) null else Under(cover, raw)
    }

    /** 늦게 온 번역: 지금 같은 글자 항목이 있을 때만 적용. 바뀐 항목이 있으면 true. */
    fun offer(key: String, text: String, level: Level): Boolean {
        var changed = false
        for (item in items) if (item.key == key && item.offer(text, level)) changed = true
        return changed
    }

    companion object {
        private val spaces = Regex("\\s+")

        /** 비교에 쓰는 원문: 앞뒤 공백을 빼고 줄바꿈·연속 공백은 하나로. */
        fun keyOf(text: String) = text.trim().replace(spaces, " ")

        /** r 에 걸친 상자들. */
        fun covering(r: Rect, boxes: List<OverlayView.Box>): Set<OverlayView.Box> =
            boxes.filterTo(HashSet()) { Rect.intersects(it.rect, r) }

        /** 상자 위에서 읽은 줄: 가운데가 상자 안이거나 넓이의 30% 이상이 걸림. */
        fun masked(line: Rect, boxes: List<OverlayView.Box>) = boxes.any {
            it.rect.contains(line.centerX(), line.centerY()) || cover(line, it.rect) >= 0.3f
        }

        /** 자리·크기 차이가 모두 tolerance 이하. */
        fun near(a: Rect, b: Rect, tolerance: Int) =
            abs(a.left - b.left) <= tolerance && abs(a.top - b.top) <= tolerance &&
                abs(a.width() - b.width()) <= tolerance && abs(a.height() - b.height()) <= tolerance

        private fun area(a: Rect, b: Rect): Long {
            val w = min(a.right, b.right) - max(a.left, b.left)
            val h = min(a.bottom, b.bottom) - max(a.top, b.top)
            return if (w <= 0 || h <= 0) 0L else w.toLong() * h
        }

        /** inner 넓이 중 outer 와 겹치는 비율. */
        private fun cover(inner: Rect, outer: Rect): Float {
            val size = inner.width().toLong() * inner.height()
            return if (size <= 0) 0f else area(inner, outer) / size.toFloat()
        }

        private fun iou(a: Rect, b: Rect): Float {
            val both = area(a, b)
            val union = a.width().toLong() * a.height() + b.width().toLong() * b.height() - both
            return if (union <= 0) 0f else both / union.toFloat()
        }
    }
}
