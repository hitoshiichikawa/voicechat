# 実装ノート: Gemma 4 移行 + 音声直入力復帰リファクタ

## 実装サマリ

`../gemma3n-voicechat` を後継プロジェクト `voicechat` として新規リポジトリに再構築した。
LLM を Gemma 4 E4B(`gemma-4-E4B-it.litertlm`)、ランタイムを `litertlm-android:0.13.1` に
移行し、パイプラインを本来コンセプトの音声直入力(マイク PCM → Gemma 4 → TTS)に一本化。
STT(`SpeechRecognizer`)関連コードは持ち込んでいない。

旧実装の既知問題への対処:

| 旧問題 | 対処 |
|---|---|
| README と実装の乖離(STT 経路が実働) | 音声直入力に一本化し README も新実装に一致 |
| マルチターン記憶なし | `Conversation` を永続化(リセット/エラー時のみ再作成) |
| 生成完了で即 IDLE(TTS 中に録音可能) | TTS キュー排出を `isSpeaking` で検知し drain まで SPEAKING 維持 |
| `warming` フラグ未リセット(release 後再ロード不能) | `Mutex` + `engine != null` ガードに置換 |
| GPU 恒久封印(alpha05 SIGSEGV 回避) | GPU クラッシュマーカー方式で安全に再試行 |
| エラー文字列をトークンとして流す(TTS が読み上げる) | Flow 例外(`LlmException`)で伝搬 |
| 録音 bytes→Float→bytes の往復変換 | PCM16 `ByteArray` 直渡し |
| `collectLatest` 誤用 / 50ms ポーリング watcher | `collect` + `shouldKeepRecording` クロージャ |

### LiteRT-LM 0.13.1 API の確定方法

公式ドキュメントとコミュニティ情報に齟齬があったため、Google Maven から AAR を直接取得し
`javap` でシグネチャを確定してから実装した(再現手順):

```bash
curl -sfLO "https://dl.google.com/android/maven2/com/google/ai/edge/litertlm/litertlm-android/0.13.1/litertlm-android-0.13.1.aar"
unzip -q litertlm-android-0.13.1.aar -d aar && unzip -q aar/classes.jar -d classes
javap -cp classes com.google.ai.edge.litertlm.EngineConfig  # など
```

確定した主要 API: `EngineConfig(modelPath, backend, visionBackend, audioBackend,
maxNumTokens, maxNumImages, cacheDir)` / `Backend.GPU()` `Backend.CPU()`(クラス呼び出し)/
`ConversationConfig(systemInstruction: Contents, …, samplerConfig, …)` /
`Contents.of(vararg Content)` / `Message.user(Contents)` /
`Conversation.sendMessageAsync(Message, MessageCallback)` + `cancelProcess()`。
旧 alpha05 の `Message.of(List)` ベース構築や `InputData` ベースの Session 利用は
Conversation API に置き換えた。

### 作成ファイル一覧

| ファイル | 内容 | 主な対応 Req |
|---|---|---|
| `app/build.gradle.kts` ほか Gradle 一式 | Kotlin 2.2.20 / AGP 8.7.0 / litertlm-android 0.13.1 | 1.2, 1.3, NFR 1 |
| `app/src/main/AndroidManifest.xml` | RECORD_AUDIO + GPU 用 uses-native-library。STT queries なし | 2.5 |
| `llm/LlmEngine.kt` | 境界 IF + LoadState(backend 付き Ready)/ TokenChunk / LlmException | 6.1, 5.6 |
| `llm/Gemma4Engine.kt` | Conversation 永続化 / GPU マーカー / CPU フォールバック / callbackFlow | 1.1, 1.4, 3.1–3.3, 5.1–5.5 |
| `tts/SentenceChunker.kt` | 文分割純粋ロジック | 4.1, 6.3 |
| `tts/TtsSpeaker.kt` / `tts/AndroidTtsSpeaker.kt` | 境界 IF + TTS 実装(drain 検知 `isSpeaking`) | 4.1, 4.2, 4.4 |
| `audio/AudioSource.kt` | 境界 IF + `PcmFormat` 純粋計算 | 2.3, 6.3 |
| `audio/AudioRecorder.kt` | AudioRecord 実装(PCM16 直 emit、30 秒切り詰め) | 2.1, 2.3 |
| `chat/VoiceChatViewModel.kt` | 状態機械 + パイプライン(プレーン ViewModel + 注入) | 2.2, 2.4, 2.6, 4.3–4.5, 6.1, 6.2 |
| `ui/VoiceChatScreen.kt` | PTT UI + リセットボタン + backend 表示 | 1.5, 2.6, 3.2, 5.6 |
| `di/AppContainer.kt` / `VoiceChatApplication.kt` / `MainActivity.kt` | 手書き DI / プリロード | 6.1, 6.4 |
| `app/src/test/**`(3 ファイル) | JVM 単体テスト 17 件 | 6.2, 6.3, NFR 1.2 |
| `README.md` / `CLAUDE.md` | 実装と一致するドキュメント | 6.5 |

### コミット対応

spec コミット 1 件 + tasks.md のタスク 1〜7 が 1:1 で feat コミットに対応(計 8 件)。
タスク 8(ビルド検証)は修正 2 点を含めて各コミットに織り込み、タスク 9(ドキュメント)は
本ノートを含む docs コミット。

## AC カバレッジマップ

| AC | 担保箇所 |
|---|---|
| **1.1** モデルパス | `Gemma4Engine.MODEL_PATH = "/data/local/tmp/llm/gemma-4-E4B-it.litertlm"` |
| **1.2** litertlm-android 0.13.1 | `app/build.gradle.kts` dependencies |
| **1.3** 旧系列に非依存 | 依存宣言に `litertlm:`(無印)/ `tasks-genai` なし |
| **1.4** モデル不在エラー | `Gemma4Engine.initialize()` → `Failed("モデルファイルが見つかりません: $modelPath")` |
| **1.5** Ready でマイク有効化 | `VoiceChatScreen` `MicButton(enabled = isModelReady)` + `startTalking()` の Ready ガード |
| **2.1** 16kHz/16bit/mono 録音 | `AudioRecorder` + `PcmFormat`(SAMPLE_RATE 16000 / ENCODING_PCM_16BIT / CHANNEL_IN_MONO) |
| **2.2** テキスト変換なしで直接入力 | `runTurn()`: `record()` の戻り値をそのまま `generateFromAudio(pcm)` へ |
| **2.3** 30 秒打ち切り | 録音ループ `raw.size() < PcmFormat.MAX_BYTES` + `copyOf(MAX_BYTES)` 切り詰め |
| **2.4** 0.3 秒未満ガード | `runTurn()`: `durationSeconds < MIN_DURATION_SEC` → エラー表示 + IDLE。VM テストで検証 |
| **2.5** STT 排除 | `grep -ri "SpeechRecognizer\|RecognitionService" app/src/main` → 0 件(下記ログ) |
| **2.6** 逐次表示 | `collect` → `partialAnswer` 累積 → Card 表示 |
| **3.1** 文脈保持 | `obtainConversation()`: `conversation ?: create` で全ターン使い回し |
| **3.2** リセット | `Gemma4Engine.resetConversation()` + VM(IDLE 時のみ)+ UI ↻ ボタン |
| **3.3** エラー時再作成 | `onError` → `resetConversation()` → 次ターンで新規作成。VM テストで検証 |
| **4.1** 文末で即キュー追加 | `SentenceChunker.feed`(terminators: 。!?!?\n)→ `enqueue`。Chunker テストで検証 |
| **4.2** 残バッファ強制発話 | `finishTurn()` → `chunker.flush()` → `enqueue` |
| **4.3** 生成・読み上げ中の入力抑止 | `MicButton` の `gestureBlocked`(PROCESSING/SPEAKING)+ `startTalking()` の IDLE ガード |
| **4.4** キュー空で IDLE | `runTurn()`: `tts.isSpeaking.first { !it }` 待ち。VM テストで検証 |
| **4.5** 60 秒タイムアウト | `withTimeoutOrNull(TTS_DRAIN_TIMEOUT_MS)` → `tts.stop()` + IDLE。VM テストで検証 |
| **5.1** GPU 優先 | `backendCandidates()`: マーカーなし → `[GPU, CPU]` |
| **5.2** 試行マーカー | `createEngine()`: GPU 時 `marker.writeText` → `initialize()` 成功後 `marker.delete()` |
| **5.3** マーカー残存→CPU | `backendCandidates()`: `marker.exists()` → `[CPU]` |
| **5.4** 例外失敗→CPU フォールバック | `initialize()` の backend ループ(GPU 例外 → CPU 試行、マーカー残置) |
| **5.5** release 後の再 warmUp | `warmUp()` は `engine == null` なら再初期化(旧 `warming` フラグ廃止) |
| **5.6** バックエンド表示 | `LoadState.Ready(backend)` → `statusLabel` "待機中 · GPU/CPU" |
| **6.1** 境界 IF 経由 | `VoiceChatViewModel(engine: LlmEngine, tts: TtsSpeaker, audioSource: AudioSource)` |
| **6.2** VM の JVM テスト | `VoiceChatViewModelTest` 8 件(Fake 3 種 + StandardTestDispatcher) |
| **6.3** 純粋ロジック分離 | `SentenceChunker`(7 件)/ `PcmFormat`(2 件) |
| **6.4** デッドコード非移植 | SpeechRecognitionHelper / generateFromText / `Application.instance` は存在しない |
| **6.5** README 整合 | `README.md` を新実装(Gemma 4 / 音声直入力 / マルチターン)で書き下ろし |
| **NFR 1.1/1.2** ビルド・テスト | 下記「テスト・lint・build」参照(両方成功) |
| **NFR 2.1** 文確定で発声開始 | `feedPartial` は生成中(PROCESSING)から呼ばれ即 `speak(QUEUE_ADD)` |
| **NFR 3.1** スペック一式 | `docs/specs/1-refactor-gemma4-audio-direct/`(本ノート含む) |

## テスト・lint・build

開発機(macOS / JDK 21 / Android SDK 35、実機なし)での検証結果:

```
./gradlew :app:assembleDebug        → BUILD SUCCESSFUL(警告 0)
./gradlew :app:testDebugUnitTest    → BUILD SUCCESSFUL
  SentenceChunkerTest    tests=7 failures=0
  VoiceChatViewModelTest tests=8 failures=0
  PcmFormatTest          tests=2 failures=0
./gradlew :app:lintDebug             → BUILD SUCCESSFUL(エラー 0)
grep -ri "SpeechRecognizer|RecognitionService" app/src/main → 0 件
APK: app/build/outputs/apk/debug/app-debug.apk(78MB、LiteRT native lib 含む)
```

lint 警告は依存の新バージョン案内・ChromeOS 向け x86_64 ABI・`allowBackup` 非推奨・
未使用色リソース等の旧プロジェクト由来の軽微なもののみ(機能影響なし、据え置き)。

## design.md からの差分・実装中の判断

1. **`Conversation.tokenCount`** は Kotlin API ではプロパティでなく関数
   `getTokenCount()` だった(コンパイルエラーで判明し修正)。設計影響なし
2. **`UtteranceProgressListener.onError(String?)`** のオーバーライドは
   `@Deprecated` 注釈だけでは K2 の `OVERRIDE_DEPRECATION` 警告が消えないため
   `@Suppress` を併用(2 引数版 onError も実装済みで動作影響なし)
3. **vision/audio サブモデルのバックエンドは常に CPU 固定**とした(design 設計判断 2 の
   「プローブ範囲は initialize() まで」の帰結。サブモデルは初回利用時ロードのため
   GPU クラッシュをプローブで検知できない)。design に記載済みの方針を踏襲

## 確認事項・引き継ぎ(deferrable task 10 = 実機スモーク)

実機とモデルファイル(3.66GB)が手元にないため、以下は未実施。実施手順は README と
design.md「Manual Smoke Tests」に記載済み:

1. **`Content.AudioBytes` のバイト形式検証**(最重要)。生 16-bit LE PCM で応答が返るか。
   万一失敗する場合の代替案: (a) WAV ヘッダ(44 byte)を付与する、
   (b) `Content.AudioFile` でキャッシュファイル経由にする
2. GPU / CPU 両バックエンドでの起動とマーカー動作(`adb shell run-as` で
   `files/gpu_probe_pending` の有無を確認可能)
3. マルチターン文脈の実機確認(「名前を覚えているか」シナリオ)
4. TTS 読み上げ中のボタン無効と drain 後の IDLE 復帰
5. GPU が**推論中に**クラッシュする端末が見つかった場合は `Gemma4Engine.FORCE_CPU = true`
   の逃し弁を使う(マーカーは初期化時クラッシュのみ検知するため)

### 派生タスク候補(次スペック)

- モデルの動的ダウンロード(WorkManager)
- barge-in(SPEAKING 中の割り込み発話)
- E2B / NPU ビルド対応とモデル自動検出
- コンテキスト 32K 接近時の自動リセット or トリミング
