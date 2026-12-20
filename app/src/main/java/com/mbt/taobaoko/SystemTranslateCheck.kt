package com.mbt.taobaoko

import android.content.Context
import android.icu.util.ULocale
import android.os.Build
import android.os.CancellationSignal
import android.view.translation.TranslationContext
import android.view.translation.TranslationManager
import android.view.translation.TranslationRequest
import android.view.translation.TranslationRequestValue
import android.view.translation.TranslationSpec
import android.annotation.TargetApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** 안드로이드 시스템 번역(TranslationManager)을 이 폰에서 쓸 수 있는지 점검. */
object SystemTranslateCheck {
    suspend fun run(ctx: Context): String {
        if (Build.VERSION.SDK_INT < 31) return "안드로이드 12 이상에서만 됩니다."
        return try {
            check(ctx)
        } catch (e: Exception) {
            "점검 실패: ${e.javaClass.simpleName} ${e.message}"
        }
    }

    @TargetApi(31)
    private suspend fun check(ctx: Context): String {
        val tm = ctx.getSystemService(TranslationManager::class.java)
            ?: return "시스템 번역 서비스가 없습니다."
        val caps = withContext(Dispatchers.IO) {
            tm.getOnDeviceTranslationCapabilities(TranslationSpec.DATA_FORMAT_TEXT, TranslationSpec.DATA_FORMAT_TEXT)
        }
        val zhKo = caps.filter { it.sourceSpec.locale.language == "zh" && it.targetSpec.locale.language == "ko" }
        val head = "지원 조합 ${caps.size}개 · 중→한 " +
            if (zhKo.isEmpty()) "목록에 없음" else zhKo.joinToString { "${it.sourceSpec.locale}(상태 ${it.state})" }
        val source = zhKo.firstOrNull()?.sourceSpec
            ?: TranslationSpec(ULocale.SIMPLIFIED_CHINESE, TranslationSpec.DATA_FORMAT_TEXT)
        val target = zhKo.firstOrNull()?.targetSpec
            ?: TranslationSpec(ULocale.KOREAN, TranslationSpec.DATA_FORMAT_TEXT)
        // 서비스가 답을 안 주는 경우가 있어 시간 제한을 둠
        val tried = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<String> { cont ->
                val context = TranslationContext.Builder(source, target).build()
                tm.createOnDeviceTranslator(context, ctx.mainExecutor) { translator ->
                    if (translator == null) {
                        if (cont.isActive) cont.resume("번역기 만들기 거절됨")
                        return@createOnDeviceTranslator
                    }
                    val request = TranslationRequest.Builder()
                        .setTranslationRequestValues(listOf(TranslationRequestValue.forText("2026新款无线蓝牙耳机 超长续航")))
                        .build()
                    translator.translate(request, CancellationSignal(), ctx.mainExecutor) { res ->
                        if (!cont.isActive) return@translate
                        val values = res.translationResponseValues
                        val text = if (values.size() > 0) values.valueAt(0).text else null
                        cont.resume("시험 번역(응답 ${res.translationStatus}): ${text ?: "결과 없음"}")
                        translator.destroy()
                    }
                }
            }
        } ?: "시험 번역: 15초 동안 응답 없음"
        return "$head\n$tried"
    }
}
