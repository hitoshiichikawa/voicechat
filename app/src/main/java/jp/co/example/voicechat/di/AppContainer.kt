package jp.co.example.voicechat.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import jp.co.example.voicechat.audio.AudioRecorder
import jp.co.example.voicechat.audio.AudioSource
import jp.co.example.voicechat.chat.VoiceChatViewModel
import jp.co.example.voicechat.llm.Gemma4Engine
import jp.co.example.voicechat.llm.LlmEngine
import jp.co.example.voicechat.tts.AndroidTtsSpeaker
import jp.co.example.voicechat.tts.TtsSpeaker

/**
 * 手書き DI(design 設計判断 4)。
 * 注入点が 3 つしかない単一画面アプリのため Hilt は使わない。
 */
class AppContainer(context: Context) {

    val engine: LlmEngine = Gemma4Engine(context)
    val tts: TtsSpeaker = AndroidTtsSpeaker(context)
    val audioSource: AudioSource = AudioRecorder()

    val viewModelFactory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(VoiceChatViewModel::class.java)) {
                "Unknown ViewModel class: ${modelClass.name}"
            }
            return VoiceChatViewModel(engine, tts, audioSource) as T
        }
    }
}
