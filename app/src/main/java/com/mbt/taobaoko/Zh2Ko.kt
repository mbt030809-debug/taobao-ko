package com.mbt.taobaoko

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 중국어 → 한국어 번역.
 * 1) 타오바오·징동 쇼핑 용어 사전(즉시·자연스러운 한국어)
 * 2) 온라인 고품질 번역(기본 켜짐, 배치 처리로 빠름)
 * 3) 오프라인이거나 차단(중국 등) 시 ML Kit 온디바이스 모델로 자동 전환
 */
object Zh2Ko {
    @Volatile var useOnline = true

    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.CHINESE)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
    )
    private var ready = false

    // 타오바오·징동 자주 쓰는 UI·쇼핑 용어 사전
    private val glossary = mapOf(
        "加入购物车" to "장바구니 담기",
        "立即购买" to "바로 구매",
        "领券购买" to "쿠폰 적용 구매",
        "包邮" to "무료배송",
        "客服" to "고객센터",
        "店铺" to "상점",
        "收藏" to "찜",
        "已收藏" to "찜 완료",
        "评价" to "리뷰",
        "宝贝评价" to "상품 리뷰",
        "全部评价" to "전체 리뷰",
        "规格" to "옵션",
        "颜色分类" to "색상/옵션",
        "选择颜色分类" to "색상/옵션 선택",
        "尺码" to "사이즈",
        "数量" to "수량",
        "发货" to "발송",
        "48小时内发货" to "48시간 내 발송",
        "24小时内发货" to "24시간 내 발송",
        "退货宝" to "반품 배송비 지원",
        "退货包运费" to "반품 배송비 지원",
        "7天无理由退货" to "7일 무료 반품",
        "官方立减" to "공식 즉시할인",
        "到手价" to "최종가",
        "券后价" to "쿠폰 적용가",
        "旗舰店" to "공식 스토어",
        "综合" to "추천순",
        "销量" to "판매순",
        "价格" to "가격순",
        "筛选" to "필터",
        "确认" to "확인",
        "确定" to "확인",
        "取消" to "취소",
        "搜索" to "검색",
        "购物车" to "장바구니",
        "我的淘宝" to "내 타오바오",
        "待付款" to "결제 대기",
        "待发货" to "발송 대기",
        "待收货" to "배송 중",
        "待评价" to "리뷰 작성",
        "退款/售后" to "환불/AS",
        "全部" to "전체",
        "推荐" to "추천",
        "详情" to "상세정보",
        "参数" to "스펙/정보",
        "现货" to "재고 있음",
        "预售" to "예약판매",
        "已选" to "선택됨",
        "满减" to "금액별 할인",
        "限时" to "한정",
        "热卖" to "인기",
        "新品" to "신상품",
        "同款" to "비슷한 상품",
        "找相似" to "유사 상품",
        "去结算" to "결제하기",
        "全选" to "전체 선택",
        "删除" to "삭제",
        "关注" to "팔로우",
        "已关注" to "팔로우 중",
        "进店逛逛" to "상점 보기",
        "问大家" to "구매자 Q&A",
        "买家秀" to "구매 후기",
        "好评" to "호평",
        "中评" to "보통",
        "差评" to "불만",
        "追评" to "추가 리뷰",
        "有图" to "사진 있음",
        "视频" to "동영상",
        "默认" to "기본",
        "领券" to "쿠폰 받기",
        "已领" to "발급됨"
    )

    // 같은 문구 반복 번역 방지 (최근 2000개)
    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 2000
    }

    /** 중국어·한국어 모델이 폰에 받아져 있는지. */
    suspend fun isReady(): Boolean {
        if (ready) return true
        val have = RemoteModelManager.getInstance()
            .getDownloadedModels(TranslateRemoteModel::class.java).await()
            .map { it.language }
        ready = TranslateLanguage.CHINESE in have && TranslateLanguage.KOREAN in have
        return ready
    }

    suspend fun download() {
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        ready = true
    }

    /** 여러 문장을 한 번에 번역해 속도·품질 확보(캐시·사전 우선 → 온라인 배치 → 오프라인 폴백). */
    suspend fun translateBatch(texts: List<String>): List<String> {
        if (texts.isEmpty()) return emptyList()
        val results = arrayOfNulls<String>(texts.size)
        val pendingIndices = ArrayList<Int>()
        val pendingBodies = ArrayList<String>()
        val pendingLeads = ArrayList<String>()
        val pendingTails = ArrayList<String>()

        for (i in texts.indices) {
            val raw = texts[i]
            val trimmed = raw.trim()
            if (!hasChinese(trimmed)) {
                results[i] = raw
                continue
            }
            val g = glossary[trimmed]
            if (g != null) { results[i] = g; continue }
            val c = synchronized(cache) { cache[trimmed] }
            if (c != null) { results[i] = c; continue }

            val (lead, body, tail) = splitEnglishEdges(trimmed)
            pendingIndices.add(i)
            pendingLeads.add(lead)
            pendingBodies.add(body.replace('\n', ' '))
            pendingTails.add(tail)
        }

        if (pendingIndices.isNotEmpty() && useOnline) {
            val chunkSize = 15
            var start = 0
            while (start < pendingIndices.size) {
                val end = minOf(start + chunkSize, pendingIndices.size)
                val chunk = pendingBodies.subList(start, end)
                val online = onlineTranslateBatch(chunk, "zh-CN", "ko")
                if (online != null && online.size == chunk.size) {
                    for (k in chunk.indices) {
                        val idx = pendingIndices[start + k]
                        val out = pendingLeads[start + k] + online[k].trim() + pendingTails[start + k]
                        results[idx] = out
                        synchronized(cache) { cache[texts[idx].trim()] = out }
                    }
                }
                start = end
            }
        }

        // 온라인에서 못 채운 항목은 ML Kit 오프라인으로 채움
        for (k in pendingIndices.indices) {
            val idx = pendingIndices[k]
            if (results[idx] == null) {
                val body = pendingBodies[k]
                val tr = if (isReady()) translator.translate(body).await() else body
                val out = pendingLeads[k] + tr.trim() + pendingTails[k]
                results[idx] = out
                synchronized(cache) { cache[texts[idx].trim()] = out }
            }
        }
        return results.mapIndexed { i, v -> v ?: texts[i] }
    }

    /** 단건 번역(테스트·샘플용). */
    suspend fun translate(text: String): String = translateBatch(listOf(text)).first()

    /** 앞뒤 순수 영어 구간은 보존하고 중국어 포함 구간만 추출. */
    private fun splitEnglishEdges(text: String): Triple<String, String, String> {
        val firstHan = text.indexOfFirst { isHan(it) }
        val lastHan = text.indexOfLast { isHan(it) }
        if (firstHan <= 0 && lastHan >= text.lastIndex) return Triple("", text, "")
        val prefix = if (firstHan > 0) text.substring(0, firstHan) else ""
        val suffix = if (lastHan < text.lastIndex) text.substring(lastHan + 1) else ""
        val keepPrefix = prefix.any { isLatin(it) }
        val keepSuffix = suffix.any { isLatin(it) }
        if (!keepPrefix && !keepSuffix) return Triple("", text, "")
        val lead = if (keepPrefix) prefix else ""
        val tail = if (keepSuffix) suffix else ""
        val body = text.substring(lead.length, text.length - tail.length)
        return Triple(lead, body, tail)
    }
}

/** 한국어 → 영어 번역(온라인 고품질 우선, 오프라인 시 ML Kit 자동 전환). */
object Ko2En {
    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.KOREAN)
            .setTargetLanguage(TranslateLanguage.ENGLISH)
            .build()
    )
    private var ready = false

    private val cache = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 500
    }

    suspend fun isReady(): Boolean {
        if (ready) return true
        val have = RemoteModelManager.getInstance()
            .getDownloadedModels(TranslateRemoteModel::class.java).await()
            .map { it.language }
        ready = TranslateLanguage.KOREAN in have && TranslateLanguage.ENGLISH in have
        return ready
    }

    suspend fun download() {
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        ready = true
    }

    suspend fun translate(text: String): String {
        synchronized(cache) { cache[text] }?.let { return it }
        if (Zh2Ko.useOnline) {
            val online = onlineTranslateBatch(listOf(text.replace('\n', ' ')), "ko", "en")?.firstOrNull()
            if (!online.isNullOrBlank()) {
                synchronized(cache) { cache[text] = online }
                return online
            }
        }
        if (!isReady()) download()
        val out = translator.translate(text).await()
        synchronized(cache) { cache[text] = out }
        return out
    }
}

/** Google 무료 번역 엔드포인트 배치 호출(실패·타임아웃 시 null 반환 → ML Kit 폴백). */
private suspend fun onlineTranslateBatch(lines: List<String>, sl: String, tl: String): List<String>? =
    withContext(Dispatchers.IO) {
        runCatching {
            val joined = lines.joinToString("\n")
            val q = URLEncoder.encode(joined, "UTF-8")
            val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$q")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            try {
                if (conn.responseCode != 200) return@withContext null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONArray(body)
                val segs = root.getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until segs.length()) {
                    sb.append(segs.getJSONArray(i).optString(0, ""))
                }
                val outLines = sb.toString().split("\n")
                if (outLines.size == lines.size) outLines else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

private fun isHan(c: Char) = c in '\u3400'..'\u9FFF'
private fun isLatin(c: Char) = c in 'A'..'Z' || c in 'a'..'z'
private val HANGUL = Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E]")

/**
 * 실제 번역할 중국어인지 판별.
 * 영어 문장에 기호('-', 'O' 등)가 한자 1~2글자로 잘못 인식(OCR 오인식)된 경우는 제외.
 */
fun hasChinese(s: CharSequence?): Boolean {
    if (s.isNullOrEmpty()) return false
    var han = 0
    var latin = 0
    for (i in 0 until s.length) {
        val c = s[i]
        if (isHan(c)) han++
        else if (isLatin(c)) latin++
    }
    if (han == 0) return false
    if (latin >= 2 && han == 1) return false
    if (latin >= 4 && latin > han * 3) return false
    return true
}

fun hasKorean(s: CharSequence?) = s != null && HANGUL.containsMatchIn(s)
