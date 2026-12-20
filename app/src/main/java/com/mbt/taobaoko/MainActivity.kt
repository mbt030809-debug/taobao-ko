package com.mbt.taobaoko

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private lateinit var status: TextView
    private lateinit var keyResult: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Zh2Ko.load(filesDir)
        val pad = (16 * resources.displayMetrics.density).toInt()
        status = TextView(this)
        val guide = TextView(this).apply {
            text = """
                사용 순서
                1. [번역 모델 받기] — 오프라인용 중→한·한→영 모델을 받아 두세요(인터넷 안 될 때 자동 사용).
                2. [접근성 설정 열기] → 설치된 앱 → 타오바오 번역 켜기
                   · '제한된 설정' 안내가 뜨면: 설정 > 애플리케이션 > 타오바오 번역 > 오른쪽 위 ⋮ > 제한된 설정 허용 후 다시 켜기
                3. 타오바오·징동을 열면 오른쪽 아래에 '한'·'영' 버튼이 뜸
                   · '한' 짧게 누르기: 번역 켜기/끄기 (파랑 = 켜짐, 번역 중 '…', 모델 받는 중 '↓')
                   · '한' 꾹 누르기: 진동 후 끌어서 위치 이동 ('영' 버튼도 함께 이동, 자리 기억)
                   · '영' 누르기: 입력창에 적은 한글을 영어로 바꿔 넣기 (직접 입력이 안 되는 창은 클립보드에 복사)
                   · 번역 위를 눌러도 아래 앱 버튼이 눌림
                4. 안 되면 이 화면 맨 위 '마지막 실행' 문구를 알려 주세요
            """.trimIndent()
        }
        val download = Button(this).apply {
            text = "오프라인 번역 모델 받기 (중→한 · 한→영)"
            setOnClickListener { downloadModel() }
        }
        val a11y = Button(this).apply {
            text = "접근성 설정 열기"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        val prefs = getSharedPreferences(TranslateService.PREFS, MODE_PRIVATE)
        val auto = Switch(this).apply {
            text = "자동 번역 (앱 열면 바로, 페이지 바뀌면 다시)"
            isChecked = prefs.getBoolean(TranslateService.KEY_AUTO, true)
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean(TranslateService.KEY_AUTO, v).apply() }
        }
        val online = Switch(this).apply {
            text = "고품질 온라인 번역 (안 되면 오프라인 모델 자동 사용)"
            isChecked = prefs.getBoolean(TranslateService.KEY_ONLINE, true)
            Zh2Ko.useOnline = isChecked
            setOnCheckedChangeListener { _, v ->
                Zh2Ko.useOnline = v
                prefs.edit().putBoolean(TranslateService.KEY_ONLINE, v).apply()
            }
        }
        val keyBox = EditText(this).apply {
            hint = "Gemini API 키 (없으면 Google 번역)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            setText(prefs.getString(TranslateService.KEY_GEMINI, ""))
        }
        val keySave = Button(this).apply {
            text = "Gemini 키 저장하고 시험"
            setOnClickListener { saveKey(keyBox.text.toString().trim()) }
        }
        keyResult = TextView(this)
        val sysResult = TextView(this).apply { setTextIsSelectable(true) }
        val sysCheck = Button(this).apply {
            text = "시스템 번역 점검"
            setOnClickListener {
                sysResult.text = "점검 중…"
                scope.launch { sysResult.text = SystemTranslateCheck.run(this@MainActivity) }
            }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(status)
            addView(download)
            addView(a11y)
            addView(auto)
            addView(online)
            addView(keyBox)
            addView(keySave)
            addView(keyResult)
            addView(sysCheck)
            addView(sysResult)
            addView(guide)
        }
        // 안드로이드 15는 화면이 상태바·제목줄 밑까지 그려져 위쪽 버튼이 가려짐 → 그만큼 띄움
        val root = ScrollView(this).apply { addView(body) }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        scope.launch {
            val zhModel = try {
                if (Zh2Ko.isReady()) "받음" else "없음"
            } catch (e: Exception) {
                "확인 실패 (${e.message})"
            }
            val enModel = try {
                if (Ko2En.isReady()) "받음" else "없음"
            } catch (e: Exception) {
                "확인 실패 (${e.message})"
            }
            status.text = """
                접근성 서비스: ${if (TranslateService.running) "켜짐" else "꺼짐"}
                번역 모델: 중→한($zhModel) · 한→영($enModel)
                마지막 실행: ${TranslateService.lastStatus}
            """.trimIndent()
        }
    }

    private fun saveKey(key: String) {
        getSharedPreferences(TranslateService.PREFS, MODE_PRIVATE).edit().putString(TranslateService.KEY_GEMINI, key).apply()
        Zh2Ko.setKey(key)
        if (key.isEmpty()) {
            keyResult.text = "키를 지웠습니다. Google 번역을 씁니다."
            return
        }
        keyResult.text = "시험 중…"
        scope.launch {
            val started = System.currentTimeMillis()
            val useOnline = Zh2Ko.useOnline
            Zh2Ko.useOnline = true
            val ko = try {
                Zh2Ko.forget("2026新款无线蓝牙耳机 超长续航")
                Zh2Ko.translate("2026新款无线蓝牙耳机 超长续航")
            } catch (e: Exception) {
                e.message.orEmpty()
            } finally {
                Zh2Ko.useOnline = useOnline
            }
            keyResult.text = if (Zh2Ko.geminiError.isEmpty()) "성공 (${System.currentTimeMillis() - started}ms): $ko"
            else "Gemini 실패: ${Zh2Ko.geminiError}"
        }
    }

    private fun downloadModel() {
        status.text = "모델 받는 중… (중→한, 한→영)"
        scope.launch {
            try {
                Zh2Ko.download()
                Ko2En.download()
                val sampleKo = Zh2Ko.translate("淘宝欢迎你")
                val sampleEn = Ko2En.translate("안녕하세요")
                status.text = "모델 준비됨: $sampleKo / $sampleEn"
            } catch (e: Exception) {
                status.text = "모델 받기 실패: ${e.message}"
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
