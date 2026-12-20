package com.mbt.taobaoko

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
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
    private var ready = false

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

    suspend fun translate(text: String): String {
        cache[text]?.let { return it }
        val out = translator.translate(text).await()
        cache[text] = out
        return out
    }
}

/** 한국어 → 영어 오프라인 번역(ML Kit). 입력창 한글을 영어로 바꿀 때 사용. */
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
        cache[text]?.let { return it }
        val out = translator.translate(text).await()
        cache[text] = out
        return out
    }
}

private val HAN = Regex("[\\u3400-\\u9fff]")
private val HANGUL = Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E]")
fun hasChinese(s: CharSequence?) = s != null && HAN.containsMatchIn(s)
fun hasKorean(s: CharSequence?) = s != null && HANGUL.containsMatchIn(s)
