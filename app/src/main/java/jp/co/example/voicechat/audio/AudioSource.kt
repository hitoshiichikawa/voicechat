package jp.co.example.voicechat.audio

import kotlinx.coroutines.flow.Flow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Gemma 4 の音声入力仕様に合わせた録音フォーマット定義と純粋計算。
 *  - サンプリングレート: 16,000 Hz / 16-bit PCM (Little-Endian) / モノラル
 *  - 録音時間上限: 30 秒
 */
object PcmFormat {
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_SAMPLE = 2
    const val NUM_CHANNELS = 1
    const val BITS_PER_SAMPLE = BYTES_PER_SAMPLE * 8
    const val MAX_DURATION_SEC = 30

    /** 30 秒上限に相当するバイト数 */
    const val MAX_BYTES = SAMPLE_RATE * BYTES_PER_SAMPLE * MAX_DURATION_SEC

    /** WAV (RIFF/PCM) ヘッダのバイト数 */
    const val WAV_HEADER_BYTES = 44

    fun durationSeconds(byteCount: Int): Float =
        byteCount / (SAMPLE_RATE * BYTES_PER_SAMPLE).toFloat()

    /**
     * 生 16-bit LE PCM を WAV (RIFF/PCM) コンテナで包んで返す。
     *
     * litert-lm 0.13.1 の音声入力は内部の miniaudio デコーダでコンテナを解析するため、
     * ヘッダ無しの生 PCM は `MA_INVALID_FILE (-10)` で拒否される(実機検証 task 10 で判明)。
     * 44 バイトの標準 WAV ヘッダ(mono / 16kHz / 16-bit)を前置して解決する。
     */
    fun toWav(
        pcm: ByteArray,
        sampleRate: Int = SAMPLE_RATE,
        numChannels: Int = NUM_CHANNELS,
        bitsPerSample: Int = BITS_PER_SAMPLE,
    ): ByteArray {
        val byteRate = sampleRate * numChannels * (bitsPerSample / 8)
        val blockAlign = numChannels * (bitsPerSample / 8)
        val dataLen = pcm.size
        return ByteBuffer.allocate(WAV_HEADER_BYTES + dataLen).apply {
            order(ByteOrder.LITTLE_ENDIAN)
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataLen)                 // ファイル全体 - 8
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)                           // fmt チャンクサイズ (PCM)
            putShort(1)                          // オーディオ形式 = PCM
            putShort(numChannels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataLen)
            put(pcm)
        }.array()
    }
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
