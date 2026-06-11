package jp.co.example.voicechat.chat

import jp.co.example.voicechat.audio.AudioSource
import jp.co.example.voicechat.chat.VoiceChatViewModel.Phase
import jp.co.example.voicechat.llm.InferenceBackend
import jp.co.example.voicechat.llm.LlmEngine
import jp.co.example.voicechat.llm.LlmException
import jp.co.example.voicechat.llm.LoadState
import jp.co.example.voicechat.llm.TokenChunk
import jp.co.example.voicechat.tts.TtsSpeaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceChatViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private lateinit var engine: FakeLlmEngine
    private lateinit var tts: FakeTtsSpeaker
    private lateinit var audio: FakeAudioSource
    private lateinit var vm: VoiceChatViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        engine = FakeLlmEngine()
        tts = FakeTtsSpeaker()
        audio = FakeAudioSource()
        vm = VoiceChatViewModel(engine, tts, audio)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `正常系で IDLE→RECORDING→…→IDLE と遷移し応答が蓄積される`() = runTest(dispatcher) {
        vm.startTalking()
        assertEquals(Phase.RECORDING, vm.state.value.phase)

        advanceUntilIdle()

        assertEquals(Phase.IDLE, vm.state.value.phase)
        assertEquals("こんにちは。元気です。", vm.state.value.partialAnswer)
        assertNull(vm.state.value.errorMessage)
        assertEquals("こんにちは。元気です。", tts.fed.toString())
        assertEquals(1, tts.finishTurnCount)
        assertNotNull(engine.lastAudio)
    }

    @Test
    fun `モデル未ロード時は startTalking を無視する`() {
        engine.loadState.value = LoadState.Loading
        vm.startTalking()
        assertEquals(Phase.IDLE, vm.state.value.phase)
        assertEquals(0, audio.recordCalls)
    }

    @Test
    fun `IDLE 以外での startTalking は無視する(再入防止)`() = runTest(dispatcher) {
        vm.startTalking()
        assertEquals(Phase.RECORDING, vm.state.value.phase)
        vm.startTalking() // 2 回目は無視される
        advanceUntilIdle()
        assertEquals(1, audio.recordCalls)
    }

    @Test
    fun `短すぎる録音は推論せずエラー表示して IDLE に戻る`() = runTest(dispatcher) {
        audio.pcm = ByteArray(1_000) // 約 0.03 秒 < 0.3 秒
        vm.startTalking()
        advanceUntilIdle()

        assertEquals(Phase.IDLE, vm.state.value.phase)
        assertNotNull(vm.state.value.errorMessage)
        assertNull(engine.lastAudio) // 推論は呼ばれない
    }

    @Test
    fun `生成エラーで TTS 停止と会話リセットを行い IDLE に戻る`() = runTest(dispatcher) {
        engine.chunks = listOf(TokenChunk("途中まで", isFinal = false))
        engine.error = LlmException("生成に失敗しました")

        vm.startTalking()
        advanceUntilIdle()

        assertEquals(Phase.IDLE, vm.state.value.phase)
        assertEquals("生成に失敗しました", vm.state.value.errorMessage)
        assertTrue(tts.stopCount >= 1)
        // engine 内部(onError)+ VM の catch で計 2 回。resetConversation は冪等
        assertEquals(2, engine.resetCount)
    }

    @Test
    fun `生成完了後は TTS キューの排出を待ってから IDLE に遷移する`() = runTest(dispatcher) {
        tts.holdQueueOnFinish = true // finishTurn 後も読み上げ継続をシミュレート

        vm.startTalking()
        runCurrent()

        assertEquals(Phase.SPEAKING, vm.state.value.phase) // 排出待ちで止まっている

        tts.isSpeaking.value = false // 読み上げ完了
        runCurrent()

        assertEquals(Phase.IDLE, vm.state.value.phase)
        assertEquals(0, tts.stopCount) // 強制停止はしていない
    }

    @Test
    fun `TTS 排出が 60 秒以内に完了しなければ強制停止して IDLE に戻る`() = runTest(dispatcher) {
        tts.holdQueueOnFinish = true

        vm.startTalking()
        advanceUntilIdle() // 仮想時間がタイムアウトまで進む

        assertEquals(Phase.IDLE, vm.state.value.phase)
        assertEquals(1, tts.stopCount) // タイムアウトによる強制停止
    }

    @Test
    fun `リセット操作は IDLE 時のみ engine に委譲される`() = runTest(dispatcher) {
        vm.resetConversation()
        assertEquals(1, engine.resetCount)

        vm.startTalking()
        assertEquals(Phase.RECORDING, vm.state.value.phase)
        vm.resetConversation() // RECORDING 中は無視
        assertEquals(1, engine.resetCount)
        advanceUntilIdle()
    }

    // ---- Fakes ----

    private class FakeLlmEngine : LlmEngine {
        override val loadState =
            MutableStateFlow<LoadState>(LoadState.Ready(InferenceBackend.CPU))
        var chunks: List<TokenChunk> = listOf(
            TokenChunk("こんにちは。", isFinal = false),
            TokenChunk("元気です。", isFinal = false),
            TokenChunk("", isFinal = true),
        )
        var error: Throwable? = null
        var lastAudio: ByteArray? = null
        var resetCount = 0

        override suspend fun warmUp() {}

        override fun generateFromAudio(pcm16: ByteArray): Flow<TokenChunk> = flow {
            lastAudio = pcm16
            chunks.forEach { emit(it) }
            error?.let {
                resetConversation() // 実 Gemma4Engine は onError で内部リセットする(挙動を模倣)
                throw it
            }
        }

        override fun resetConversation() {
            resetCount++
        }

        override fun release() {}
    }

    private class FakeTtsSpeaker : TtsSpeaker {
        override val isSpeaking = MutableStateFlow(false)
        val fed = StringBuilder()
        var finishTurnCount = 0
        var stopCount = 0

        /** true の場合、finishTurn 後に読み上げが続いている状態を再現する */
        var holdQueueOnFinish = false

        override fun feedPartial(delta: String) {
            fed.append(delta)
        }

        override fun finishTurn() {
            finishTurnCount++
            if (holdQueueOnFinish) isSpeaking.value = true
        }

        override fun stop() {
            stopCount++
            isSpeaking.value = false
        }

        override fun release() {}
    }

    private class FakeAudioSource : AudioSource {
        var pcm: ByteArray = ByteArray(32_000) // 1 秒分
        var recordCalls = 0

        override fun record(shouldKeepRecording: () -> Boolean): Flow<ByteArray> = flow {
            recordCalls++
            emit(pcm)
        }
    }
}
