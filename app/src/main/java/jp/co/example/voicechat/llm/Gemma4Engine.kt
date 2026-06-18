package jp.co.example.voicechat.llm

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import jp.co.example.voicechat.audio.PcmFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemma 4 E4B の推論エンジン(LiteRT-LM 0.13.1 / Conversation API)。
 *
 *  - 音声バイト列(16kHz / 16-bit LE PCM / mono を WAV 化)+ テキスト指示 → ストリーミング日本語応答
 *  - [Conversation] を 1 個保持し続けることでマルチターンの文脈を維持する(Req 3.1)。
 *    リセット操作・生成エラー時のみ作り直す
 *  - GPU バックエンドは初期化時に SIGSEGV する端末事例があるため、試行マーカーを
 *    永続化してから初期化する。プロセス死で再起動した場合はマーカーが残るため
 *    CPU に自動フォールバックする(design 設計判断 2)
 *
 * 必要モデル: huggingface.co/litert-community/gemma-4-E4B-it-litert-lm の
 * `gemma-4-E4B-it.litertlm`(音声エンコーダ込み)。adb push で [MODEL_PATH] に配置。
 */
class Gemma4Engine(
    context: Context,
    private val modelPath: String = MODEL_PATH,
) : LlmEngine {

    private val appContext = context.applicationContext

    private val _loadState = MutableStateFlow<LoadState>(LoadState.NotLoaded)
    override val loadState: StateFlow<LoadState> = _loadState.asStateFlow()

    private val warmUpMutex = Mutex()

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var conversation: Conversation? = null

    override suspend fun warmUp() {
        warmUpMutex.withLock {
            if (engine != null) return
            withContext(Dispatchers.IO) { initialize() }
        }
    }

    private fun initialize() {
        _loadState.value = LoadState.Loading

        if (!File(modelPath).exists()) {
            Log.w(TAG, "Model not found at $modelPath")
            _loadState.value = LoadState.Failed("モデルファイルが見つかりません: $modelPath")
            return
        }

        var lastError: Throwable? = null
        for (backend in backendCandidates()) {
            try {
                engine = createEngine(backend)
                _loadState.value = LoadState.Ready(backend)
                Log.i(TAG, "Gemma 4 (LiteRT-LM) loaded with $backend backend.")
                return
            } catch (t: Throwable) {
                // 例外で捕捉できた GPU 失敗はマーカーを残したまま CPU を試す(Req 5.4)
                Log.e(TAG, "Engine init failed on $backend", t)
                lastError = t
            }
        }
        _loadState.value = LoadState.Failed(lastError?.message ?: "モデル読み込みに失敗しました")
    }

    /**
     * GPU 初期化の SIGSEGV(プロセス死)は try/catch では検知できないため、
     * マーカーが残っている = 前回の GPU 試行が完遂しなかった痕跡として CPU を選ぶ。
     */
    private fun backendCandidates(): List<InferenceBackend> {
        if (FORCE_CPU) return listOf(InferenceBackend.CPU)
        return if (gpuProbeMarker().exists()) {
            Log.w(TAG, "GPU probe marker found; using CPU backend.")
            listOf(InferenceBackend.CPU)
        } else {
            listOf(InferenceBackend.GPU, InferenceBackend.CPU)
        }
    }

    private fun createEngine(backend: InferenceBackend): Engine {
        val marker = gpuProbeMarker()
        if (backend == InferenceBackend.GPU) marker.writeText("pending")

        val config = EngineConfig(
            modelPath = modelPath,
            backend = backend.toLiteRt(),
            // 音声/視覚サブモデルは初回利用時にロードされ、クラッシュしても
            // 初期化プローブで検知できないため常に CPU 固定とする(設計判断 2 の限界対応)
            visionBackend = Backend.CPU(),
            audioBackend = Backend.CPU(),
            maxNumTokens = MAX_NUM_TOKENS,
            cacheDir = appContext.cacheDir.absolutePath,
        )
        val eng = Engine(config)
        Log.i(TAG, "Engine ctor done; calling initialize() on $backend (heavy)...")
        eng.initialize()
        if (backend == InferenceBackend.GPU) marker.delete()
        return eng
    }

    private fun gpuProbeMarker(): File = File(appContext.filesDir, GPU_PROBE_MARKER)

    private fun InferenceBackend.toLiteRt(): Backend = when (this) {
        InferenceBackend.GPU -> Backend.GPU()
        InferenceBackend.CPU -> Backend.CPU()
    }

    /** 保持中の Conversation を返す。なければ作る(マルチターン文脈の正体) */
    @Synchronized
    private fun obtainConversation(engine: Engine): Conversation =
        conversation ?: engine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(SYSTEM_PROMPT),
                samplerConfig = SamplerConfig(TOP_K, TOP_P, TEMPERATURE),
            )
        ).also {
            conversation = it
            Log.i(TAG, "New conversation created.")
        }

    override fun generateFromAudio(pcm16: ByteArray): Flow<TokenChunk> = callbackFlow {
        val eng = engine
        if (eng == null) {
            close(LlmException("エンジンが初期化されていません"))
            return@callbackFlow
        }
        Log.i(
            TAG,
            "generateFromAudio: ${pcm16.size} bytes " +
                "(${"%.2f".format(PcmFormat.durationSeconds(pcm16.size))}s)"
        )

        val conv = try {
            obtainConversation(eng)
        } catch (t: Throwable) {
            Log.e(TAG, "createConversation failed", t)
            close(LlmException("会話の作成に失敗しました: ${t.message}", t))
            return@callbackFlow
        }

        // litert-lm の miniaudio デコーダはコンテナを要求するため WAV ヘッダを前置する
        // (生 PCM 直渡しは MA_INVALID_FILE(-10) で拒否される。実機検証 task 10 で判明)
        val userMessage = Message.user(
            Contents.of(
                Content.AudioBytes(PcmFormat.toWav(pcm16)),
                Content.Text(USER_PROMPT_AFTER_AUDIO),
            )
        )

        val finished = AtomicBoolean(false)
        try {
            conv.sendMessageAsync(userMessage, object : MessageCallback {
                override fun onMessage(message: Message) {
                    val delta = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                    if (delta.isNotEmpty()) trySend(TokenChunk(delta, isFinal = false))
                }

                override fun onDone() {
                    Log.i(TAG, "generation done (history=${runCatching { conv.getTokenCount() }.getOrNull()} tokens)")
                    finished.set(true)
                    trySend(TokenChunk("", isFinal = true))
                    close()
                }

                override fun onError(throwable: Throwable) {
                    Log.e(TAG, "generation error", throwable)
                    finished.set(true)
                    // 壊れた可能性のある会話を破棄し、次ターンを正常化する(Req 3.3)
                    resetConversation()
                    close(LlmException(throwable.message ?: "応答の生成に失敗しました", throwable))
                }
            })
        } catch (t: Throwable) {
            Log.e(TAG, "sendMessageAsync failed", t)
            finished.set(true)
            resetConversation()
            close(LlmException(t.message ?: "応答の生成に失敗しました", t))
        }

        awaitClose {
            // 完了前にコレクタが消えた(ViewModel 破棄など)場合のみ生成を中断し、
            // 中途半端な履歴が残らないよう会話も破棄する
            if (!finished.get()) {
                Log.w(TAG, "collector cancelled mid-generation; cancelling process")
                runCatching { conv.cancelProcess() }
                resetConversation()
            }
        }
    }.buffer(Channel.UNLIMITED)

    override fun resetConversation() {
        val conv = synchronized(this) {
            conversation.also { conversation = null }
        } ?: return
        runCatching { conv.close() }
            .onFailure { Log.w(TAG, "conversation close failed", it) }
        Log.i(TAG, "Conversation reset.")
    }

    override fun release() {
        resetConversation()
        runCatching { engine?.close() }
            .onFailure { Log.w(TAG, "engine close failed", it) }
        engine = null
        _loadState.value = LoadState.NotLoaded
    }

    companion object {
        private const val TAG = "Gemma4Engine"

        const val MODEL_PATH = "/data/local/tmp/llm/gemma-4-E4B-it.litertlm"

        /** GPU が推論中にクラッシュする端末向けの手動逃し弁(設計判断 2 の限界対応) */
        private const val FORCE_CPU = false

        /** マルチターン履歴 + 音声トークン(約 200 tok/30 秒)を見込んだ上限 */
        private const val MAX_NUM_TOKENS = 4096

        private const val TOP_K = 40
        private const val TOP_P = 0.95
        private const val TEMPERATURE = 0.7

        private const val GPU_PROBE_MARKER = "gpu_probe_pending"

        private val SYSTEM_PROMPT = """
            あなたは親しみやすい日本語の対話アシスタントです。
            ユーザの音声入力を聞き取り、自然で簡潔な日本語で応答してください。
            回答は 2〜3 文程度に収め、句読点を明確に区切ってください。
        """.trimIndent()

        private const val USER_PROMPT_AFTER_AUDIO =
            "ユーザの音声に対して、自然な日本語で簡潔に応答してください。"
    }
}
