# Design Document

## Overview

`gemma3n-voicechat` を後継プロジェクト `voicechat` として再構築する。LLM を Gemma 4 E4B
(`gemma-4-E4B-it.litertlm`、約 3.66GB)に、ランタイムを `litertlm-android:0.13.1` に更新し、
パイプラインを本来コンセプトの **マイク PCM → Gemma 4 音声モダリティ → TTS** の 2 段構成に
復帰させる。同時に、レイヤ間をインタフェースで分離して JVM 単体テストを導入し、旧実装で
確認された状態機械の穴・再入バグ・README 乖離を解消する。

### Goals

- Gemma 4 E4B + LiteRT-LM 0.13.1(Kotlin API)での音声直入力会話の動作
- 単一 `Conversation` の保持によるマルチターン会話メモリ
- GPU 優先 + クラッシュマーカーによる CPU 自動フォールバック
- `chat` レイヤを純粋化(インタフェース注入)し、状態遷移を JVM 単体テストで担保
- README / docs を実装と一致させる

### Non-Goals

- モデルの動的ダウンロード、TTS 差し替え実装、NPU 対応、barge-in、履歴永続化
  (requirements の Out of Scope を参照)

## Architecture

### Existing Architecture Analysis(旧 gemma3n-voicechat)

```
[VoiceChatScreen] → [VoiceChatViewModel] → SpeechRecognitionTask (STT) ← 実際の経路
                                         → GemmaEngine.generateFromText (Session API)
                                         → JapaneseTts (object)
            ※ AudioRecorder / GemmaEngine.generateFromAudio (Conversation API) はデッドコード
```

| 問題 | 内容 | 本設計での対処 |
|---|---|---|
| 経路の二重化 | STT 経路(実働)と音声直入力経路(死蔵)が併存 | 音声直入力に一本化、STT 関連を削除 |
| 記憶なし | 毎ターン Session/Conversation を作り直し、履歴破棄 | `Conversation` を保持し続ける |
| 状態機械の穴 | 生成完了で即 IDLE → TTS 再生中に録音可能 | TTS キュー drain まで SPEAKING を維持 |
| 再入バグ | `warming` フラグが成功時に未リセット | `Mutex` + `LoadState` ガードに置換 |
| GPU 恒久封印 | alpha05 の SIGSEGV 回避で CPU 固定 | クラッシュマーカー方式で GPU を安全に再試行 |
| 全部 object | singleton 直結でテスト不能 | interface + クラス化 + 手書き DI |
| Float 往復 | 録音 bytes→Float→bytes の無意味な往復変換 | 録音から `ByteArray`(PCM16)を直接受け渡し |

### Architecture Pattern & Boundary Map

レイヤードアーキテクチャ + 手書き DI(`AppContainer`)。`chat` レイヤは Android 依存を持たず、
インタフェース越しにのみ下位レイヤへアクセスする。

```mermaid
flowchart TB
    subgraph ui[ui レイヤ]
        Screen[VoiceChatScreen<br/>Compose]
    end
    subgraph chat[chat レイヤ - Android 非依存]
        VM[VoiceChatViewModel<br/>状態機械 + パイプライン]
    end
    subgraph boundary[境界インタフェース]
        ILlm[LlmEngine]
        ITts[TtsSpeaker]
        IAudio[AudioSource]
    end
    subgraph infra[インフラ実装レイヤ]
        Gemma[Gemma4Engine<br/>LiteRT-LM 0.13.1]
        Tts[AndroidTtsSpeaker<br/>TextToSpeech + SentenceChunker]
        Rec[AudioRecorder<br/>AudioRecord 16kHz PCM16]
    end
    App[VoiceChatApplication<br/>AppContainer] -. 生成/注入 .-> VM
    Screen --> VM
    VM --> ILlm & ITts & IAudio
    ILlm -.実装.- Gemma
    ITts -.実装.- Tts
    IAudio -.実装.- Rec
```

### 会話ターンの状態機械

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> RECORDING : ボタン押下(Ready 時のみ)
    RECORDING --> PROCESSING : ボタン解放(録音 ≥ 0.3s)
    RECORDING --> IDLE : 録音 < 0.3s(エラー表示)
    PROCESSING --> SPEAKING : 生成完了(isFinal)
    PROCESSING --> IDLE : 生成エラー(表示 + Conversation 再作成)
    SPEAKING --> IDLE : TTS キュー drain(timeout 60s)
```

- `PROCESSING` 中も文確定ごとに TTS は発声を開始する(NFR 2)。フェーズの意味は
  「PROCESSING = LLM 生成中(TTS 並走あり)」「SPEAKING = 生成完了済み・TTS 排出待ち」
- `RECORDING` 以外でのボタン押下、`IDLE` 以外での `startTalking()` は無視(再入防止)

### 設計判断 1: Conversation の永続化(Open Question「記憶」への回答)

- 旧実装はターンごとに Session/Conversation を再作成 → 記憶なし
- 新設計では `Gemma4Engine` が `Conversation` を 1 個保持し、全ターンで使い回す
  (LiteRT-LM が KV キャッシュ込みで履歴を管理する)。`.litertlm` パッケージの実効
  コンテキストは最大 32K。音声 30 秒 ≒ 200 トークン弱 + 応答 2〜3 文のため、
  数十ターンは収まる。溢れ時はランタイムのエラーを「生成エラー」として扱い、
  Conversation 再作成で回復する(明示的なトリミングは Out of Scope)
- リセット操作・生成エラー時は `conversation.close()` → null 化 → 次ターンで再作成

### 設計判断 2: GPU クラッシュマーカー(Open Question「マーカー粒度」への回答)

alpha05 + Tensor G5 で GPU 初期化が **SIGSEGV(プロセス死、try/catch 不能)** した実績が
あるため、「try して dameなら catch」では防げない。次のプローブ方式を採る:

```
warmUp():
  marker = filesDir/gpu_probe_pending
  if marker が存在     → 前回 GPU 試行がプロセス死した痕跡 → CPU で初期化
  else                → marker 作成 → GPU で初期化
                        ├ 成功      → marker 削除(以後も GPU)
                        └ 例外失敗  → marker 残置 + 同一プロセス内で CPU 再初期化
```

- プローブ範囲は **「Engine.initialize() 完了まで」** とする。初回推論成功までを範囲に
  含めると、初期化成功後にユーザがアプリを終了しただけで誤って CPU に降格するため
- 限界: 推論中の GPU クラッシュは検出できない(既知事例は初期化時のため許容し、
  発生時の手動回避として CPU 強制フラグ `FORCE_CPU` 定数を用意する)
- マーカー残置後は恒久的に CPU(アプリデータ消去で再試行可能)。UI にバックエンド表示を
  出すため状態は確認可能(Req 5.6)

### 設計判断 3: 音声バイト形式(Open Question「AudioBytes 形式」への回答)

- `Content.AudioBytes` には **生 16-bit LE PCM(16kHz / モノラル)** を渡す。
  旧実装の Conversation 経路が同形式で動作していた実績を踏襲(WAV ヘッダは付与しない)
- 公式仕様が確認できないリスクは残るため、実機スモークテストの必須項目とし、
  失敗時の代替案(WAV ヘッダ付与 / `Content.AudioFile`)を impl-notes に引き継ぐ
- 録音は最初から `ByteArray` で蓄積し、旧実装の bytes→Float→bytes 往復変換を廃止

### 設計判断 4: DI は手書き AppContainer(Hilt 不採用)

注入点が 3 つ(LlmEngine / TtsSpeaker / AudioSource)しかない単一画面アプリのため、
Hilt はオーバーキル。`VoiceChatApplication` が `AppContainer` を保持し、
`ViewModelProvider.Factory` を提供する。ViewModel は `AndroidViewModel` をやめ、
プレーンな `ViewModel` + コンストラクタ注入にして JVM テスト可能にする(Req 6.2)。

### 設計判断 5: TTS 完了検知

`UtteranceProgressListener` で発話 ID ごとの完了を数え、
「enqueue 数 > 完了数(done + error)」を `isSpeaking: StateFlow<Boolean>` として公開する。
ViewModel は生成完了後 `isSpeaking == false` を待って IDLE へ遷移する(timeout 60 秒、
Req 4.5)。文分割は純粋クラス `SentenceChunker` に切り出して単体テストする。

### Technology Stack

| レイヤ | 旧 | 新 | 備考 |
|---|---|---|---|
| LLM | Gemma 3n E4B int4(`.litertlm`) | **Gemma 4 E4B**(`gemma-4-E4B-it.litertlm` 約 3.66GB) | `litert-community/gemma-4-E4B-it-litert-lm` |
| 推論ランタイム | `litertlm:0.0.0-alpha05`(廃止系列) | **`litertlm-android:0.13.1`** | Conversation API。Session API は新ドキュメントから消滅 |
| Kotlin | 2.0.21 | **2.2.20** | 0.13.x の Kotlin 2.2 系メタデータ要件に追従 |
| AGP / Gradle | 8.7.0 / 8.10.2 | 8.7.0 / 8.10.2(維持) | ビルド失敗時のみ追従更新 |
| SDK | compile/target 35, min 31 | 維持 | |
| UI | Compose BOM 2024.10.01 | 維持 | |
| 音声入力 | AudioRecord 16kHz/16bit/mono ≤30s | 維持(ByteArray 直渡しに変更) | |
| STT | SpeechRecognizer(実働経路) | **削除** | |
| 音声出力 | TextToSpeech (ja_JP) | 維持(interface 化) | |
| テスト | なし | JUnit4 + kotlinx-coroutines-test 1.8.1 | JVM 単体テスト新設 |

## File Structure Plan

```
voicechat/
├── docs/specs/1-refactor-gemma4-audio-direct/   # 本スペック一式
├── settings.gradle.kts / build.gradle.kts / gradle.properties / gradle/wrapper
├── CLAUDE.md                                    # ビルド・テスト・モデル配置の開発者ガイド
├── README.md                                    # 利用者向け(実装と一致させる / Req 6.5)
├── models/                                      # モデル置き場(git 管理外)
└── app/
    ├── build.gradle.kts                         # litertlm-android 0.13.1 / test 依存
    ├── src/main/AndroidManifest.xml             # RECORD_AUDIO + uses-native-library(GPU)
    ├── src/main/res/                            # 旧プロジェクトから流用(strings は更新)
    ├── src/main/java/jp/co/example/voicechat/
    │   ├── VoiceChatApplication.kt              # AppContainer 保持 + warmUp 起動
    │   ├── MainActivity.kt
    │   ├── di/AppContainer.kt                   # 手書き DI + ViewModelFactory
    │   ├── llm/
    │   │   ├── LlmEngine.kt                     # interface + LoadState/TokenChunk/Backend
    │   │   └── Gemma4Engine.kt                  # LiteRT-LM 実装(Conversation 永続化)
    │   ├── audio/
    │   │   ├── AudioSource.kt                   # interface + PcmFormat(純粋計算)
    │   │   └── AudioRecorder.kt                 # AudioRecord 実装
    │   ├── tts/
    │   │   ├── TtsSpeaker.kt                    # interface
    │   │   ├── SentenceChunker.kt               # 純粋ロジック: 文分割バッファ
    │   │   └── AndroidTtsSpeaker.kt             # TextToSpeech 実装(drain 検知)
    │   ├── chat/VoiceChatViewModel.kt           # 状態機械 + パイプライン
    │   └── ui/VoiceChatScreen.kt                # Compose UI(リセットボタン追加)
    └── src/test/java/jp/co/example/voicechat/
        ├── audio/PcmFormatTest.kt
        ├── tts/SentenceChunkerTest.kt
        └── chat/VoiceChatViewModelTest.kt       # Fake 3 依存で状態遷移を検証
```

### Out of Modification(明示的に持ち込まない・触らないもの)

- 旧 `../gemma3n-voicechat` リポジトリ(参照のみ。一切変更しない)
- `SpeechRecognitionHelper.kt` / `generateFromText` 経路 / `VoiceChatApplication.instance`
  (新リポジトリへ移植しない)

## Requirements Traceability

| Req | 設計要素 |
|---|---|
| 1.1–1.4 | `Gemma4Engine`(MODEL_PATH 定数 / 依存宣言 / LoadState.Failed) |
| 1.5 | `VoiceChatScreen`(`LoadState.Ready` で MicButton 有効化) |
| 2.1–2.4 | `AudioRecorder` / `PcmFormat.durationSeconds` / `VoiceChatViewModel` |
| 2.5 | Manifest から `<queries>` 削除、STT コード非移植 |
| 2.6 | `TokenChunk` ストリーム → `UiState.partialAnswer` |
| 3.1–3.3 | `Gemma4Engine` の Conversation 保持 / `resetConversation()` |
| 4.1–4.2 | `SentenceChunker` + `AndroidTtsSpeaker.feedPartial/finishTurn` |
| 4.3–4.5 | 状態機械(PROCESSING/SPEAKING でジェスチャ抑止、drain 待ち + 60s timeout) |
| 5.1–5.5 | `Gemma4Engine.warmUp`(マーカー方式 + Mutex) |
| 5.6 | `LoadState.Ready(backend)` → ステータスラベル表示 |
| 6.1–6.3 | 境界インタフェース / プレーン ViewModel / SentenceChunker・PcmFormat 分離 |
| 6.4–6.5 | File Structure Plan(STT 非移植)/ README 更新 |
| NFR 1 | assembleDebug + testDebugUnitTest をタスク完了条件に含める |
| NFR 2 | SentenceChunker の文確定即 enqueue |

## Components and Interfaces

### llm/LlmEngine.kt(境界契約)

```kotlin
enum class InferenceBackend { GPU, CPU }

sealed class LoadState {
    data object NotLoaded : LoadState()
    data object Loading : LoadState()
    data class Ready(val backend: InferenceBackend) : LoadState()
    data class Failed(val message: String) : LoadState()
}

/** 部分応答。text は増分(delta)。isFinal=true が生成完了通知 */
data class TokenChunk(val text: String, val isFinal: Boolean)

interface LlmEngine {
    val loadState: StateFlow<LoadState>
    /** モデルロード。多重呼び出し安全・release() 後の再呼び出し可(Req 5.5) */
    suspend fun warmUp()
    /**
     * 16kHz/16bit/mono の生 PCM を直接入力し、応答テキストをストリームで返す。
     * 生成エラー時は Flow が例外で終了する(エラー文字列を流さない)。
     */
    fun generateFromAudio(pcm16: ByteArray): Flow<TokenChunk>
    /** 会話履歴を破棄(Req 3.2)。生成中でない時に呼ぶこと */
    fun resetConversation()
    fun release()
}
```

旧実装はエラーを `"[エラー: …]"` という**テキストトークン**として流していたが、
TTS がエラー文を読み上げてしまうため、例外で終了する契約に変更する。

### llm/Gemma4Engine.kt

- `EngineConfig(modelPath, backend, …, maxNumTokens = 4096, cacheDir)` で初期化。
  `maxNumTokens` はマルチターン余地を考慮し 1024 → 4096 に拡大(音声 ≒200 tok/turn)
- Sampler: topK=40 / topP=0.95 / temperature=0.7(旧値踏襲)
- システムプロンプト(旧値踏襲、応答 2〜3 文・句読点明確の指示)+
  音声後続テキスト指示 `"ユーザの音声に対して、自然な日本語で簡潔に応答してください。"`
- `generateFromAudio` は `callbackFlow` で実装し、`sendMessageAsync` のコールバックを
  Flow に変換する。`onError` 時は Conversation を破棄してから `close(LlmException)`
- スレッド: `warmUp` は `Dispatchers.IO` で実行。生成コールバックはランタイムのスレッド
  から `trySend`(Channel 経由で安全)

### tts/TtsSpeaker.kt + AndroidTtsSpeaker.kt

```kotlin
interface TtsSpeaker {
    /** 読み上げキューに未完了発話が残っているか(enqueue 数 > done+error 数) */
    val isSpeaking: StateFlow<Boolean>
    fun feedPartial(delta: String)  // 文末確定分を即 enqueue(Req 4.1)
    fun finishTurn()                // 残バッファ強制発話(Req 4.2)
    fun stop()                      // 即時停止 + バッファ/カウンタ破棄
    fun release()
}
```

- `AndroidTtsSpeaker` は `SentenceChunker` を内包。`UtteranceProgressListener.onDone/onError`
  と `speak()` 呼び出し回数の差分で `isSpeaking` を維持
- TTS 初期化失敗(エンジンなし / 言語非対応)時は警告ログのみで `isSpeaking` は常に
  false(会話はテキスト表示のみで継続 = graceful degradation)

### tts/SentenceChunker.kt(純粋ロジック)

```kotlin
class SentenceChunker(terminators: Set<Char> = DEFAULT_TERMINATORS) {
    fun feed(delta: String): List<String>  // 確定した文のリスト(なければ空)
    fun flush(): String?                   // 残バッファ(空なら null)。バッファはクリア
    fun reset()
}
```

`DEFAULT_TERMINATORS = {'。','!','?','!','?','\n'}`(半角終端を追加。`.` は数値小数点
誤爆のため含めない)。

### audio/AudioSource.kt + AudioRecorder.kt

```kotlin
object PcmFormat {  // 純粋計算(テスト対象)
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_SAMPLE = 2
    const val MAX_DURATION_SEC = 30
    val maxBytes: Int
    fun durationSeconds(byteCount: Int): Float
}

interface AudioSource {
    /** 録音し、停止時に PCM16(LE/mono/16kHz)を 1 回だけ emit する */
    fun record(shouldKeepRecording: () -> Boolean): Flow<ByteArray>
}
```

`AudioRecorder` は旧実装を踏襲(VOICE_RECOGNITION → MIC → DEFAULT のソース順試行、
30 秒打ち切り、IO ディスパッチャ)。Float 変換を廃止し `ByteArray` を直接返す。

### chat/VoiceChatViewModel.kt

```kotlin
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
    val state: StateFlow<UiState>
    val loadState: StateFlow<LoadState>  // engine の転送
    fun startTalking(); fun stopTalking(); fun resetConversation(); // IDLE 時のみ有効
}
```

パイプライン(1 ターン):

1. `startTalking()`: phase==IDLE && Ready でなければ無視 → RECORDING。
   `audioSource.record { isRecording }` を開始
2. `stopTalking()`: `isRecording=false`(録音ループが自然終了)
3. 録音結果 < 0.3 秒 → IDLE + エラーメッセージ(Req 2.4)
4. PROCESSING へ。`engine.generateFromAudio(bytes).collect`:
   増分を `tts.feedPartial` + `partialAnswer` 累積。`isFinal` で `tts.finishTurn()` → SPEAKING
5. `withTimeoutOrNull(60s) { tts.isSpeaking.first { !it } }` → IDLE(Req 4.4 / 4.5)
6. 例外 catch → `tts.stop()` + `engine.resetConversation()` + IDLE + エラーメッセージ

`collectLatest` は使わない(増分処理に再起動セマンティクスは不要・誤用だったため `collect`)。

### ui/VoiceChatScreen.kt

- 旧 UI 踏襲(push-to-talk の MicButton、フェーズ別カラー、ステータスラベル)
- 変更点: タイトル「Gemma 4 Voice」/ ステータスに backend 表示(例「待機中 · GPU」)/
  IDLE 時のみ有効な会話リセットボタン(Icons.Default.Refresh)/
  録音中表示は STT 文字起こしの代わりに「聞き取り中…(離すと送信)」固定文言
- MicButton のジェスチャキー設計(押下中の recomposition で `tryAwaitRelease` が
  キャンセルされない工夫)は旧実装の知見をそのまま維持

### di/AppContainer.kt + VoiceChatApplication.kt

- `AppContainer(context)` が `Gemma4Engine` / `AndroidTtsSpeaker` / `AudioRecorder` を生成
- `viewModelFactory` で `VoiceChatViewModel` に注入
- `VoiceChatApplication.onCreate` で `appScope.launch { container.engine.warmUp() }`
  (旧実装の `instance` companion は持ち込まない)

## Data Models

本アプリに永続データモデルはない。ランタイム状態のみ:

| 型 | 保持場所 | 内容 |
|---|---|---|
| `LoadState` | Gemma4Engine | NotLoaded / Loading / Ready(backend) / Failed(message) |
| `UiState` | VoiceChatViewModel | phase / partialAnswer / errorMessage |
| `TokenChunk` | Flow 経由 | 増分テキスト + isFinal |
| GPU プローブマーカー | `filesDir/gpu_probe_pending` | 存在 = 前回 GPU 初期化が未完遂 |

## Error Handling

### Error Strategy

ユーザ操作で回復可能なエラーは UI メッセージ + IDLE 復帰、エンジン初期化系は
`LoadState.Failed` で表示し再起動を促す。エラー文字列をトークンストリームに混ぜない
(旧実装からの変更点 — TTS がエラー文を読み上げる事故を防ぐ)。

### Error Categories and Responses

| 状況 | 検知箇所 | 応答 |
|---|---|---|
| モデルファイル不在 | warmUp | `Failed("モデルファイルが見つかりません: <path>")` 表示(Req 1.4) |
| GPU 初期化 SIGSEGV(プロセス死) | 次回起動時のマーカー | CPU で初期化(Req 5.3) |
| GPU 初期化の捕捉可能な失敗 | warmUp の try/catch | 同一プロセスで CPU 再試行(Req 5.4) |
| CPU 初期化も失敗 | warmUp | `Failed(message)` |
| 録音デバイス初期化失敗 / 0.3 秒未満 | ViewModel | 「録音できませんでした/短すぎます」+ IDLE(Req 2.4) |
| 生成エラー(onError) | Gemma4Engine → Flow 例外 | Conversation 再作成 + エラー表示 + IDLE(Req 3.3) |
| TTS 初期化失敗 | AndroidTtsSpeaker | ログのみ。テキスト表示で会話継続 |
| TTS drain 通知が来ない | ViewModel timeout 60s | 強制 IDLE(Req 4.5) |
| マイク権限なし | UI(accompanist) | ボタン押下で権限リクエスト |

## Testing Strategy

### Unit Tests(JVM / `./gradlew :app:testDebugUnitTest`)

| テスト | 観点 |
|---|---|
| `SentenceChunkerTest` | 増分供給での文確定 / 複数文一括 / 終端なし保留 / flush / 半角終端 / 空入力 |
| `PcmFormatTest` | durationSeconds 計算 / maxBytes(30 秒上限)境界 |
| `VoiceChatViewModelTest` | 正常系遷移 IDLE→RECORDING→PROCESSING→SPEAKING→IDLE / 短録音→エラー+IDLE / 生成例外→reset 呼び出し+エラー+IDLE / TTS drain 待ち / busy 中 startTalking 無視 / リセット操作の委譲 |

ViewModel テストは `Dispatchers.setMain(StandardTestDispatcher)` + Fake 実装
(FakeLlmEngine / FakeTtsSpeaker / FakeAudioSource)で行う。`android.util.Log` は
`unitTests.isReturnDefaultValues = true` で無害化する。

### Manual Smoke Tests(実機 / impl-notes に結果記録)

1. モデル push → 起動 → `Ready (GPU or CPU)` 表示
2. PTT で日本語質問 → 音声のみで応答が返る(STT 経由でないこと)
3. 連続 2 ターンで文脈維持(例「私の名前は◯◯」→「私の名前は?」)
4. リセット → 文脈消失を確認
5. TTS 読み上げ中にボタンが反応しないこと / 読み上げ終了で IDLE 復帰
6. モデルなし起動 → パス付きエラー表示

※ 本リファクタ時点では手元に実機・モデルファイルがないため、実機スモークは
deferrable タスクとし、手順を README / impl-notes に明記する。

### Static Checks

- `./gradlew :app:assembleDebug`(コンパイルで LiteRT-LM 0.13.1 の実 API と整合確認)
- `grep -r "SpeechRecognizer\|RecognitionService" app/src/main` が 0 件(Req 2.5)

## Documentation Updates

- `README.md`: 構成表(Gemma 4 E4B / litertlm-android 0.13.1)、モデル取得
  (`litert-community/gemma-4-E4B-it-litert-lm`)と `adb push` 手順、動作要件、
  レイテンシ設計、既知の制約(30 秒上限・barge-in なし・GPU マーカー仕様)
- `CLAUDE.md`(新規): ビルド/テストコマンド、アーキテクチャ概要、スペック参照

## Open Questions(requirements の Open Questions への設計判断)

| 論点 | 判断 |
|---|---|
| AudioBytes のバイト形式 | 生 16-bit LE PCM を踏襲(設計判断 3)。実機スモーク必須項目 |
| sampler / maxNumTokens | topK40 / topP0.95 / temp0.7 維持、maxNumTokens=4096 に拡大 |
| GPU マーカー粒度 | 「initialize() 完了まで」をプローブ範囲とする(設計判断 2) |
