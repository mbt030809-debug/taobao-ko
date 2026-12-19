package com.mbt.taobaoko

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowInsets
import android.widget.Button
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        status = TextView(this)
        val guide = TextView(this).apply {
            text = """
                사용 순서
                1. [번역 모델 받기] — 중국 가기 전에 한국에서 받아 두세요 (중국에선 구글 서버가 막혀 못 받을 수 있음). 안 받았으면 처음 번역할 때 자동으로 받아요
                2. [접근성 설정 열기] → 설치된 앱 → 타오바오 번역 켜기
                   · '제한된 설정' 안내가 뜨면: 설정 > 애플리케이션 > 타오바오 번역 > 오른쪽 위 ⋮ > 제한된 설정 허용 후 다시 켜기
                3. 타오바오·징동을 열면 오른쪽 아래에 '한' 버튼이 뜸
                   · 파랑 = 번역 켜짐: 스크롤·페이지 이동 뒤 자동으로 다시 번역
                   · 누르면 켜기/끄기, 번역 중엔 '…', 모델 받는 중엔 '↓'
                   · 끌어서 옮기면 그 자리 기억
                   · 번역 위를 눌러도 아래 앱 버튼이 눌림
                4. 안 되면 이 화면 맨 위 '마지막 실행' 문구를 알려 주세요
            """.trimIndent()
        }
        val download = Button(this).apply {
            text = "번역 모델 받기 (중국어→한국어)"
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
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(status)
            addView(download)
            addView(a11y)
            addView(auto)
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
            val model = try {
                if (Zh2Ko.isReady()) "받음" else "없음 — 아래 버튼으로 받기"
            } catch (e: Exception) {
                "확인 실패 (${e.message})"
            }
            status.text = """
                접근성 서비스: ${if (TranslateService.running) "켜짐" else "꺼짐"}
                번역 모델: $model
                마지막 실행: ${TranslateService.lastStatus}
            """.trimIndent()
        }
    }

    private fun downloadModel() {
        status.text = "모델 받는 중… (수십 MB)"
        scope.launch {
            try {
                Zh2Ko.download()
                status.text = "모델 준비됨: " + Zh2Ko.translate("淘宝欢迎你")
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
