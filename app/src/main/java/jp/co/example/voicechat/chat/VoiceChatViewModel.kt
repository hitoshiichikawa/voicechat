package jp.co.example.voicechat.chat

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import jp.co.example.voicechat.audio.AudioSource
import jp.co.example.voicechat.audio.PcmFormat
import jp.co.example.voicechat.llm.LlmEngine
import jp.co.example.voicechat.llm.LoadState
import jp.co.example.voicechat.tts.TtsSpeaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会話 1 ターンの状態機械とパイプライン。
 *
 * 状態遷移:
 *   IDLE → RECORDING(録音) → PROCESSING(LLM 生成、TTS 並走) → SPEAKING(TTS 排出待ち) → IDLE
 *
 * パイプライン:
 *   1. ボタン押下で録音開始。離されるまで PCM16 を蓄積(30 秒上限)
 *   2. 録音音声を STT を介さず LLM へ直接入力(音声直入力)
 *   3. 増分トークンを画面表示しつつ、文確定ごとに TTS へ流す
 *   4. 生成完了後、TTS キューが空になるのを待って IDLE へ戻る(発話衝突防止)
 *
 * Android 依存はインタフェース越しにのみ持つため、JVM 単体テストで検証できる。
 */
class VoiceChatViewModel(
    private val engine: LlmEngine,
    private val tts: TtsSpeaker,
    private val audioSource: AudioSource,
) : ViewModel() {

    enum class Phase { IDLE, RECORDING, PROCESSING, SPEAKING }

    data class UiState(
        val phase: Phase = Phase.IDLE,
        val partialAnswer: String = "",
        val errorMessage: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val loadState: StateFlow<LoadState> = engine.loadState

    private val isRecording = AtomicBoolean(false)
    private var pipelineJob: Job? = null

    /** Push-to-talk 押下。IDLE かつモデル Ready のときのみ受け付ける */
    fun startTalking() {
        if (_state.value.phase != Phase.IDLE) return
        if (engine.loadState.value !is LoadState.Ready) return
        isRecording.set(true)
        _state.value = UiState(phase = Phase.RECORDING)
        pipelineJob = viewModelScope.launch { runTurn() }
    }

    /** Push-to-talk 解放。録音ループが自然終了し、推論へ進む */
    fun stopTalking() {
        isRecording.set(false)
    }

    /** 会話履歴のリセット(IDLE 時のみ有効) */
    fun resetConversation() {
        if (_state.value.phase != Phase.IDLE) return
        engine.resetConversation()
        _state.value = UiState()
    }

    private suspend fun runTurn() {
        try {
            // 1) 録音(ボタン解放まで)
            val pcm = audioSource.record { isRecording.get() }.first()
            if (PcmFormat.durationSeconds(pcm.size) < MIN_DURATION_SEC) {
                _state.value = UiState(
                    errorMessage = "録音できませんでした。ボタンを押しながら話してください"
                )
                return
            }

            // 2) 音声直入力で生成。増分を表示しつつ文確定ごとに TTS へ
            _state.value = UiState(phase = Phase.PROCESSING)
            val accumulated = StringBuilder()
            engine.generateFromAudio(pcm).collect { chunk ->
                if (chunk.text.isNotEmpty()) {
                    tts.feedPartial(chunk.text)
                    accumulated.append(chunk.text)
                }
                if (chunk.isFinal) {
                    tts.finishTurn()
                    _state.value = _state.value.copy(phase = Phase.SPEAKING)
                } else {
                    _state.value = _state.value.copy(partialAnswer = accumulated.toString())
                }
            }

            // 3) TTS キューの排出を待って IDLE へ(Req 4.4 / 4.5)
            val drained = withTimeoutOrNull(TTS_DRAIN_TIMEOUT_MS) {
                tts.isSpeaking.first { speaking -> !speaking }
            }
            if (drained == null) {
                Log.w(TAG, "TTS drain timeout; forcing IDLE")
                tts.stop()
            }
            _state.value = _state.value.copy(phase = Phase.IDLE)
        } catch (e: CancellationException) {
            // パイプライン中断時もフェーズを残さない(ViewModel が生き続けるケースへの備え)
            _state.value = UiState()
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "turn failed", t)
            tts.stop()
            engine.resetConversation()
            _state.value = UiState(errorMessage = t.message ?: "エラーが発生しました")
        } finally {
            isRecording.set(false)
        }
    }

    override fun onCleared() {
        isRecording.set(false)
        pipelineJob?.cancel()
        tts.stop()
        super.onCleared()
    }

    private companion object {
        const val TAG = "VoiceChatVM"

        /** これ未満の録音は誤タップとみなして推論しない */
        const val MIN_DURATION_SEC = 0.3f

        /** TTS 完了通知が来ない場合の強制復帰(Req 4.5) */
        const val TTS_DRAIN_TIMEOUT_MS = 60_000L
    }
}
