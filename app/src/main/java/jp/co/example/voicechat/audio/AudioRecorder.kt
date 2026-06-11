package jp.co.example.voicechat.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.ByteArrayOutputStream

/**
 * AudioRecord による [AudioSource] 実装(Push-to-talk 想定)。
 * VAD はあえて入れない(押している間だけ録る)。
 * 旧実装からの変更点: Float への往復変換を廃止し、PCM16 バイト列を直接返す。
 */
class AudioRecorder : AudioSource {

    private val bufferSize: Int by lazy {
        AudioRecord.getMinBufferSize(PcmFormat.SAMPLE_RATE, CHANNEL, ENCODING)
            .coerceAtLeast(PcmFormat.SAMPLE_RATE * PcmFormat.BYTES_PER_SAMPLE) // 1 秒分以上
    }

    @SuppressLint("MissingPermission") // 呼び出し側(UI)で RECORD_AUDIO 許可を確認済み
    override fun record(shouldKeepRecording: () -> Boolean): Flow<ByteArray> = flow {
        val recorder = createRecorder()
        if (recorder == null) {
            Log.e(TAG, "Failed to create AudioRecord on any source")
            emit(ByteArray(0))
            return@flow
        }

        val raw = ByteArrayOutputStream()
        var negativeReadCount = 0
        try {
            recorder.startRecording()
            Log.i(TAG, "startRecording: recordingState=${recorder.recordingState}")
            val tmp = ByteArray(bufferSize)
            while (shouldKeepRecording() && raw.size() < PcmFormat.MAX_BYTES) {
                val read = recorder.read(tmp, 0, tmp.size)
                when {
                    read > 0 -> raw.write(tmp, 0, read)
                    read == 0 -> Unit
                    else -> {
                        negativeReadCount++
                        Log.e(TAG, "read returned error: $read")
                        if (negativeReadCount > 5) break
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Recording error", t)
        } finally {
            try {
                recorder.stop()
            } catch (_: IllegalStateException) {
                // startRecording 失敗時は stop が投げる。release はするので無視
            }
            recorder.release()
        }

        // 最終バッファ書き込みで上限を僅かに超え得るため 30 秒ちょうどに切り詰める
        val pcm = raw.toByteArray().let {
            if (it.size > PcmFormat.MAX_BYTES) it.copyOf(PcmFormat.MAX_BYTES) else it
        }
        Log.i(
            TAG,
            "Recorded ${pcm.size} bytes (${"%.2f".format(PcmFormat.durationSeconds(pcm.size))} s)"
        )
        emit(pcm)
    }.flowOn(Dispatchers.IO)

    @SuppressLint("MissingPermission")
    private fun createRecorder(): AudioRecord? {
        // VOICE_RECOGNITION → MIC → DEFAULT の順で試す。端末によっては前者が初期化できない
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT,
        )
        for (src in sources) {
            try {
                val recorder = AudioRecord(src, PcmFormat.SAMPLE_RATE, CHANNEL, ENCODING, bufferSize)
                if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioRecord initialized with source=$src")
                    return recorder
                }
                Log.w(TAG, "AudioRecord state=${recorder.state} for source=$src; trying next")
                recorder.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord ctor failed for source=$src: ${t.message}")
            }
        }
        return null
    }

    private companion object {
        const val TAG = "AudioRecorder"
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
