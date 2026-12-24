package com.mbt.taobaoko

import android.graphics.Rect
import kotlin.math.abs

/**
 * 화면에서 읽은 글자 하나. node 는 접근성 노드(같은 칸인지 보는 보조 값, 그림 속 글자는 null).
 * anchor 는 그 노드의 칸 자리(rect 는 OCR 줄 자리일 수 있음). nodeOnly 는 OCR 이 못 찾은 노드 글자.
 */
class Seen(
    val rect: Rect, val text: String, val node: Any?, val windowId: Int,
    val anchor: Rect? = null, val nodeOnly: Boolean = false,
)

/** 번역 단계. 올라가기만 함: 없음 → 초벌(Google·오프라인) → 확정(Gemini·사전·저장). */
enum class Level { NONE, DRAFT, FINAL }

/** 화면 항목. rect 는 바꾸지 않음(자리가 바뀌면 새 항목을 만듦). */
class ScreenItem(
    val id: Int, key: String, source: String, val rect: Rect, val node: Any?, val windowId: Int,
    val anchor: Rect? = null,
) {
    var key = key
        private set
    var source = source
        private set

    /** true: 움직였거나 확인하지 못해 화면에 안 그림. 다시 확인하면 false. */
    var hidden = false
    /** 마지막으로 확인했을 때 rect 자리의 화면 픽셀 해시. 0 = 모름. */
    var pixels = 0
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
        pixels = 0 // 글이 바뀌어 옛 픽셀과 비교하지 않음
        return true
    }

    fun takeFrom(old: ScreenItem) {
        translation = old.translation
        level = old.level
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

    /**
     * 새로 읽은 화면으로 바꿈. 같은 창 · 같은 글자만 짝지음.
     * 짝 우선순위: 같은 노드 → 자리 차이가 tolerance 이하 → 가장 가까운 거리.
     * 유지(자리 같음)는 옛 자리와 번역을 그대로, 이동은 새 자리에 번역만 옮김. 짝 없는 옛 항목은 버림.
     * pixels 는 옛 자리·새 자리의 화면 픽셀 해시(캡처가 없으면 빈 값).
     * OCR 이 못 찾은 노드 글자는 그 자리 픽셀이 전과 다르면 가려진 것일 수 있어 숨긴 채 둠.
     */
    fun update(seen: List<Seen>, texts: Set<String>, tolerance: Int, pixels: Map<Rect, Int> = emptyMap()): Diff {
        val old = items
        val keys = seen.map { keyOf(it.text) }
        val match = IntArray(seen.size) { -1 }
        val used = BooleanArray(old.size)

        fun same(n: Int, o: Int) = keys[n] == old[o].key && seen[n].windowId == old[o].windowId
        fun near(a: Rect, b: Rect): Boolean = Companion.near(a, b, tolerance)
        fun distance(a: Rect, b: Rect) = abs(a.centerX() - b.centerX()) + abs(a.centerY() - b.centerY())
        fun pair(n: Int, o: Int) {
            if (match[n] < 0 && !used[o]) {
                match[n] = o
                used[o] = true
            }
        }
        fun pairWhere(ok: (Int, Int) -> Boolean) {
            for (n in seen.indices) {
                if (match[n] >= 0) continue
                val o = old.indices.firstOrNull { !used[it] && same(n, it) && ok(n, it) }
                if (o != null) pair(n, o)
            }
        }
        pairWhere { n, o -> seen[n].node != null && seen[n].node == old[o].node && near(seen[n].rect, old[o].rect) }
        pairWhere { n, o -> seen[n].node != null && seen[n].node == old[o].node }
        pairWhere { n, o -> near(seen[n].rect, old[o].rect) }
        seen.indices.filter { match[it] < 0 }
            .flatMap { n -> old.indices.filter { !used[it] && same(n, it) }.map { n to it } }
            .sortedBy { (n, o) -> distance(seen[n].rect, old[o].rect) }
            .forEach { (n, o) -> pair(n, o) }

        var kept = 0
        var moved = 0
        var added = 0
        items = seen.indices.map { n ->
            val s = seen[n]
            val prev = old.getOrNull(match[n])
            val stays = prev != null && near(s.rect, prev.rect)
            when {
                prev == null -> added++
                stays -> kept++
                else -> moved++
            }
            val rect = if (prev != null && stays) prev.rect else Rect(s.rect)
            ScreenItem(prev?.id ?: nextId++, keys[n], s.text, rect, s.node, s.windowId, s.anchor)
                .also { item ->
                    if (prev != null) item.takeFrom(prev)
                    val now = pixels[rect] ?: 0
                    item.hidden = s.nodeOnly && prev != null && prev.pixels != 0 && now != 0 && now != prev.pixels
                    // 확인 못 한 항목은 마지막으로 확인한 픽셀을 남김(가린 화면을 기준으로 삼지 않게)
                    item.pixels = if (item.hidden) prev?.pixels ?: 0 else now
                }
        }
        nodeTexts = texts
        return Diff(kept, moved, added, old.size - kept - moved)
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

        /** 자리·크기 차이가 모두 tolerance 이하. */
        fun near(a: Rect, b: Rect, tolerance: Int) =
            abs(a.left - b.left) <= tolerance && abs(a.top - b.top) <= tolerance &&
                abs(a.width() - b.width()) <= tolerance && abs(a.height() - b.height()) <= tolerance
    }
}
