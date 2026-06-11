# Implementation Plan

- [x] 1. プロジェクト雛形の構築
  - Gradle 設定一式(root/app の build.gradle.kts、settings.gradle.kts、gradle.properties、wrapper 8.10.2)を新規作成。Kotlin 2.2.20 / AGP 8.7.0 / compileSdk 35 / minSdk 31
  - 依存: `litertlm-android:0.13.1`、Compose BOM 2024.10.01、coroutines 1.8.1、accompanist-permissions 0.36.0、test 依存(junit 4.13.2 / kotlinx-coroutines-test 1.8.1)。旧 `litertlm` / MediaPipe は宣言しない
  - AndroidManifest: RECORD_AUDIO、GPU 用 `uses-native-library`(required=false)。STT 用 `<queries>` は含めない
  - res(theme/colors/icons)は旧プロジェクトから流用、strings の app_name は「Gemma 4 Voice」
  - `unitTests.isReturnDefaultValues = true` を設定
  - _Requirements: 1.2, 1.3, 2.5, NFR 1.1_

- [x] 2. 純粋ロジックの実装と単体テスト
- [x] 2.1 `tts/SentenceChunker.kt` + `SentenceChunkerTest` (P)
  - feed/flush/reset。終端文字 {。!?!?\n}。design の契約どおり「確定文リストを返す」
  - テスト観点: 増分供給 / 複数文一括 / 終端なし保留 / flush 残量 / 半角終端 / 空入力
  - _Requirements: 4.1, 4.2, 6.3, NFR 2.1_
  - _Boundary: SentenceChunker_
- [x] 2.2 `audio/AudioSource.kt`(interface + PcmFormat)+ `PcmFormatTest` (P)
  - PcmFormat: SAMPLE_RATE/BYTES_PER_SAMPLE/MAX_DURATION_SEC/maxBytes/durationSeconds
  - テスト観点: duration 計算 / 30 秒上限境界
  - _Requirements: 2.3, 6.3_
  - _Boundary: AudioSource_

- [x] 3. LLM 境界と Gemma4Engine の実装
  - `llm/LlmEngine.kt`: interface + LoadState(Ready に backend)/ TokenChunk / InferenceBackend
  - `llm/Gemma4Engine.kt`: warmUp(Mutex + GPU クラッシュマーカー + CPU フォールバック + release 後再初期化)、Conversation 永続化、resetConversation、generateFromAudio(callbackFlow、onError は Conversation 破棄 + 例外終了)
  - モデルパス `/data/local/tmp/llm/gemma-4-E4B-it.litertlm`、maxNumTokens=4096、sampler topK40/topP0.95/temp0.7
  - _Requirements: 1.1, 1.4, 3.1, 3.2, 3.3, 5.1, 5.2, 5.3, 5.4, 5.5_
  - _Depends: 1_

- [x] 4. TTS 境界と AndroidTtsSpeaker の実装
  - `tts/TtsSpeaker.kt`: interface(isSpeaking/feedPartial/finishTurn/stop/release)
  - `tts/AndroidTtsSpeaker.kt`: TextToSpeech(ja_JP) + SentenceChunker 内包 + UtteranceProgressListener による drain 検知。初期化失敗時は graceful degradation
  - _Requirements: 4.1, 4.2, 4.4, 6.1, NFR 2.1_
  - _Depends: 2.1_

- [x] 5. AudioRecorder の実装
  - `audio/AudioRecorder.kt`: AudioSource 実装。旧実装踏襲(ソース順試行/30 秒打ち切り/IO)、Float 往復変換を廃止し ByteArray を直接 emit
  - _Requirements: 2.1, 2.3_
  - _Depends: 2.2_

- [x] 6. ViewModel(状態機械)の実装と単体テスト
  - `chat/VoiceChatViewModel.kt`: プレーン ViewModel + 3 依存注入。design のパイプライン(録音→0.3 秒ガード→生成 collect→TTS drain 待ち 60s timeout→IDLE)。collectLatest は使わない
  - `VoiceChatViewModelTest`: Fake 3 依存で design の Testing Strategy 記載 6 観点を検証
  - _Requirements: 2.2, 2.4, 2.6, 3.2, 4.3, 4.4, 4.5, 6.1, 6.2_
  - _Depends: 3, 4, 5_

- [x] 7. UI / DI / Application 配線
  - `ui/VoiceChatScreen.kt`: 旧 UI 踏襲 + タイトル「Gemma 4 Voice」+ backend 表示 + IDLE 時のみ有効なリセットボタン + 録音中固定文言
  - `di/AppContainer.kt` + `VoiceChatApplication.kt` + `MainActivity.kt`(instance companion は持ち込まない)
  - _Requirements: 1.5, 2.6, 3.2, 4.3, 5.6, 6.1, 6.4_
  - _Depends: 6_

- [x] 8. ビルド検証と API 整合
  - `./gradlew :app:assembleDebug` を成功させる(LiteRT-LM 0.13.1 の実 API にコード追従。必要なら AAR のクラスシグネチャを確認して修正)
  - `./gradlew :app:testDebugUnitTest` を成功させる
  - `grep -r "SpeechRecognizer\|RecognitionService" app/src/main` が 0 件であることを確認
  - _Requirements: 2.5, NFR 1.1, NFR 1.2_
  - _Depends: 7_

- [x] 9. ドキュメント整備
  - `README.md`(Gemma 4 構成・モデル取得/配置・ビルド・制約)と `CLAUDE.md`(開発者ガイド)を作成
  - `impl-notes.md`(AC カバレッジマップ + 検証結果)を docs/specs に追加
  - _Requirements: 6.5, NFR 3.1_
  - _Depends: 8_

- [ ]* 10. 実機スモークテスト
  - design の Manual Smoke Tests 1〜6 を実機(モデル push 済み)で実施し、結果を impl-notes.md に追記
  - AudioBytes 形式(生 PCM)の実機検証を含む(設計判断 3 のリスク解消)
  - _Requirements: 2.2, 3.1, 4.3, 4.4, 5.6_
