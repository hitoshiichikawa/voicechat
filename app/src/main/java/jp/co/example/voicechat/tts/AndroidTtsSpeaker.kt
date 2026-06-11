package jp.co.example.voicechat.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 標準 TextToSpeech による [TtsSpeaker] 実装(ja_JP)。
 *
 *  - [SentenceChunker] で文末確定分を `speak(QUEUE_ADD)` に流し込み、最初の文の再生中に
 *    次の文を生成・追加できるようにする(レイテンシ最適化)
 *  - `speak()` した数と [UtteranceProgressListener] の完了数の差分で [isSpeaking] を維持し、
 *    キュー排出の完了を ViewModel へ通知する
 *  - TTS 初期化失敗・日本語音声データ非搭載の場合は読み上げをスキップし、
 *    テキスト表示のみで会話を継続させる(graceful degradation)
 */
class AndroidTtsSpeaker(context: Context) : TtsSpeaker {

    private val chunker = SentenceChunker()
    private val utteranceCounter = AtomicLong()

    @Volatile
    private var ready = false

    @Volatile
    private var tts: TextToSpeech? = null

    /** speak() で積んだ数 - 完了(onDone/onError)した数。lock で保護 */
    private var pendingUtterances = 0
    private val lock = Any()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status != TextToSpeech.SUCCESS) {
                Log.e(TAG, "TTS init failed: $status")
                return@TextToSpeech
            }
            val engine = tts ?: return@TextToSpeech
            val langResult = engine.setLanguage(Locale.JAPAN)
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                Log.e(TAG, "Japanese voice data unavailable: $langResult")
                return@TextToSpeech
            }
            engine.setSpeechRate(1.05f) // やや速めで自然
            engine.setPitch(1.0f)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) = onUtteranceFinished()

                @Deprecated("Deprecated in API 33")
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) = onUtteranceFinished()

                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.w(TAG, "TTS error: $utteranceId code=$errorCode")
                    onUtteranceFinished()
                }
            })
            ready = true
            Log.i(TAG, "TTS ready (ja_JP)")
        }
    }

    override fun feedPartial(delta: String) {
        val sentences = synchronized(chunker) { chunker.feed(delta) }
        sentences.forEach(::enqueue)
    }

    override fun finishTurn() {
        val tail = synchronized(chunker) { chunker.flush() }
        tail?.let(::enqueue)
    }

    private fun enqueue(sentence: String) {
        val engine = tts
        if (!ready || engine == null) {
            Log.w(TAG, "TTS unavailable; skipping utterance: ${sentence.take(20)}")
            return
        }
        val id = "u-${utteranceCounter.incrementAndGet()}"
        synchronized(lock) {
            pendingUtterances++
            _isSpeaking.value = true
        }
        val result = engine.speak(sentence, TextToSpeech.QUEUE_ADD, null, id)
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "speak() failed: $result")
            onUtteranceFinished()
        }
    }

    private fun onUtteranceFinished() {
        synchronized(lock) {
            if (pendingUtterances > 0) pendingUtterances--
            _isSpeaking.value = pendingUtterances > 0
        }
    }

    override fun stop() {
        runCatching { tts?.stop() }
        synchronized(chunker) { chunker.reset() }
        synchronized(lock) {
            pendingUtterances = 0
            _isSpeaking.value = false
        }
    }

    override fun release() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    private companion object {
        const val TAG = "AndroidTtsSpeaker"
    }
}
