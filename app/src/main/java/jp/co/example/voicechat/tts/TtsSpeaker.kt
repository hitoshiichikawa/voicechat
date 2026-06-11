package jp.co.example.voicechat.tts

import kotlinx.coroutines.flow.StateFlow

/**
 * 音声出力の境界インタフェース。
 * VOICEVOX / Style-BERT-VITS2 等へ差し替える場合はこの契約を満たす実装を用意する。
 */
interface TtsSpeaker {
    /**
     * 読み上げキューに未完了の発話が残っているか。
     * ViewModel はこれが false になるのを待ってから待機状態へ戻る(発話衝突防止)。
     */
    val isSpeaking: StateFlow<Boolean>

    /** 応答ストリームの増分を受け取り、文末が確定した分を即時読み上げキューへ追加する */
    fun feedPartial(delta: String)

    /** 生成完了時に未確定の残りバッファを強制発話する */
    fun finishTurn()

    /** 読み上げの即時停止とバッファ・キューの破棄 */
    fun stop()

    fun release()
}
