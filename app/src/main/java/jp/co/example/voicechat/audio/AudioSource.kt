package jp.co.example.voicechat.audio

import kotlinx.coroutines.flow.Flow

/**
 * Gemma 4 の音声入力仕様に合わせた録音フォーマット定義と純粋計算。
 *  - サンプリングレート: 16,000 Hz / 16-bit PCM (Little-Endian) / モノラル
 *  - 録音時間上限: 30 秒
 */
object PcmFormat {
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_SAMPLE = 2
    const val MAX_DURATION_SEC = 30

    /** 30 秒上限に相当するバイト数 */
    const val MAX_BYTES = SAMPLE_RATE * BYTES_PER_SAMPLE * MAX_DURATION_SEC

    fun durationSeconds(byteCount: Int): Float =
        byteCount / (SAMPLE_RATE * BYTES_PER_SAMPLE).toFloat()
}

/** Push-to-talk 録音の境界インタフェース(chat レイヤはこれにのみ依存する) */
interface AudioSource {
    /**
     * 録音を開始し、[shouldKeepRecording] が false を返すか 30 秒上限に達したら停止する。
     * 停止時に PCM16(LE / mono / 16kHz)を 1 回だけ emit して完了する。
     * 録音デバイスを初期化できない場合は空配列を emit する(例外は投げない)。
     */
    fun record(shouldKeepRecording: () -> Boolean): Flow<ByteArray>
}
