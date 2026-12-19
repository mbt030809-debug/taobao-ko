package com.mbt.taobaoko

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.tasks.await

/** 중국어 → 한국어 오프라인 번역(ML Kit). 모델은 한 번 받으면 인터넷 없이 동작. */
object Zh2Ko {
    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.CHINESE)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
    )

    // 같은 문구 반복 번역 방지 (최근 2000개)
    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 2000
    }

    suspend fun download() {
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
    }

    suspend fun translate(text: String): String {
        cache[text]?.let { return it }
        val out = translator.translate(text).await()
        cache[text] = out
        return out
    }
}

private val HAN = Regex("[\\u3400-\\u9fff]")
fun hasChinese(s: CharSequence?) = s != null && HAN.containsMatchIn(s)
