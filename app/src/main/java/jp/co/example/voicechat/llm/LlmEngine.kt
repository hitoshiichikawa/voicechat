package jp.co.example.voicechat.llm

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 推論バックエンド種別(UI 表示と GPU プローブに使用) */
enum class InferenceBackend { GPU, CPU }

sealed class LoadState {
    data object NotLoaded : LoadState()
    data object Loading : LoadState()
    data class Ready(val backend: InferenceBackend) : LoadState()
    data class Failed(val message: String) : LoadState()
}

/** 部分応答。[text] は増分(delta)。[isFinal]=true が生成完了通知(text は空) */
data class TokenChunk(val text: String, val isFinal: Boolean)

/** LLM 生成・初期化の失敗 */
class LlmException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * LLM の境界インタフェース。
 * 旧実装と異なり、エラーは `"[エラー: …]"` のようなテキストトークンとして流さず
 * Flow の例外として伝える(TTS がエラー文を読み上げる事故を防ぐため)。
 */
interface LlmEngine {
    val loadState: StateFlow<LoadState>

    /** モデルロード。多重呼び出し安全で、[release] 後の再呼び出しでも再初期化できる */
    suspend fun warmUp()

    /**
     * 16kHz / 16-bit LE / モノラルの生 PCM を音声モダリティとして直接入力し、
     * 応答テキストの増分ストリームを返す。生成エラー時は Flow が [LlmException] で終了する。
     * 同時に実行できる生成は 1 つ(呼び出し側の状態機械で直列化する)。
     */
    fun generateFromAudio(pcm16: ByteArray): Flow<TokenChunk>

    /** 会話履歴を破棄して次ターンから新しい会話を開始する。生成中でない時に呼ぶこと */
    fun resetConversation()

    fun release()
}
