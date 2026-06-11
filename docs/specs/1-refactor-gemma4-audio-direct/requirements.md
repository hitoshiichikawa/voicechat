# Requirements Document

## Introduction

`gemma3n-voicechat`(オンデバイス日本語音声会話デモ)を後継プロジェクト `voicechat` として
リファクタし、LLM を **Gemma 3n E4B → Gemma 4 E4B** に、推論ランタイムを
**`litertlm:0.0.0-alpha05`(廃止系列)→ `litertlm-android:0.13.1`** に移行する。

旧実装には次の問題があり、本リファクタで同時に解消する:

1. **README と実装の乖離**: README は「STT を省略した音声直入力(マイク → Gemma → TTS)」を
   謳うが、実装は alpha05 ランタイムの不安定さを回避するため STT(`SpeechRecognizer`)→
   テキスト推論に落ちており、音声直入力経路(`AudioRecorder` + `generateFromAudio`)は
   デッドコード化している。Gemma 4 E2B/E4B は音声入力を正式サポートするため、
   本来コンセプトの音声直入力に復帰する。
2. **マルチターン記憶の欠如**: コメント上は「履歴持ち越しは ViewModel 側で再構築」と
   あるが実装が存在せず、毎ターン文脈が破棄される。
3. **状態機械の穴**: 生成完了直後に IDLE へ遷移するため、TTS 読み上げ中にマイク入力が
   可能になり、スピーカ音声を拾うフィードバックの恐れがある。
4. **再入バグ**: `GemmaEngine.warmUp()` の `warming` フラグが成功時にリセットされず、
   `release()` 後に再ロード不能になる。
5. **GPU クラッシュ回避が恒久化**: alpha05 + Tensor G5 で GPU バックエンドが SIGSEGV した
   事例を受けて CPU 固定になっており、新ランタイムでの GPU 活用経路がない。

## Requirements

### Requirement 1: Gemma 4 E4B / LiteRT-LM 0.13.1 への移行

**Objective:** As a アプリ利用者, I want 最新の Gemma 4 E4B によるオンデバイス推論, so that 従来同様ローカル完結のまま、より高品質な応答を得られる

#### Acceptance Criteria

1. The LLM Engine shall `/data/local/tmp/llm/gemma-4-E4B-it.litertlm` をモデルファイルとして読み込む
2. The アプリ shall `com.google.ai.edge.litertlm:litertlm-android` 0.13.1 を推論ランタイムとして使用する
3. The アプリ shall 廃止系列の `com.google.ai.edge.litertlm:litertlm`(〜alpha05)および MediaPipe `tasks-genai` に依存しない
4. If モデルファイルが存在しない場合, the LLM Engine shall 期待パスを含む読み込み失敗メッセージを UI に通知する
5. When モデル読み込みが完了したとき, the UI shall マイク操作を有効化する

### Requirement 2: 音声直入力パイプラインへの復帰(STT 廃止)

**Objective:** As a アプリ利用者, I want 話した音声がテキスト変換を介さずそのまま Gemma 4 に渡ること, so that STT の誤認識に影響されず、声のニュアンスを含めて会話できる

#### Acceptance Criteria

1. While マイクボタンが押されている間, the AudioRecorder shall 16kHz / 16-bit / モノラル PCM で録音を継続する
2. When マイクボタンが離されたとき, the VoiceChat パイプライン shall 録音音声をテキスト変換なしで LLM Engine に直接入力する
3. The AudioRecorder shall 録音長を 30 秒で打ち切る
4. If 録音結果が 0.3 秒未満の場合, the VoiceChat パイプライン shall 推論を行わずエラーメッセージを表示して待機状態に戻る
5. The アプリ shall Android `SpeechRecognizer`(STT)関連のコードおよびマニフェスト宣言を含まない
6. While LLM が応答生成中, the UI shall 生成済みトークンを逐次表示する

### Requirement 3: マルチターン会話メモリ

**Objective:** As a アプリ利用者, I want 直前までのやり取りを踏まえた応答, so that 文脈のつながった自然な連続会話ができる

#### Acceptance Criteria

1. While 同一会話セッション中, the LLM Engine shall 過去ターンの文脈を保持した状態で応答を生成する
2. When ユーザが会話リセット操作を行ったとき, the LLM Engine shall 会話履歴を破棄し新しい会話を開始する
3. If 応答生成中にエラーが発生した場合, the LLM Engine shall 会話を再作成し、次ターンを正常に開始できる状態へ復帰する

### Requirement 4: 応答音声再生と発話衝突防止

**Objective:** As a アプリ利用者, I want 応答が文単位で即時読み上げられ、読み上げ中に誤録音が起きないこと, so that テンポ良く、かつスピーカ音声の回り込みなしに会話できる

#### Acceptance Criteria

1. When 応答ストリームに文末記号(。!?!?または改行)が現れたとき, the TTS Speaker shall 確定した文を即座に読み上げキューへ追加する
2. When 応答生成が完了したとき, the TTS Speaker shall 未確定の残りバッファを強制的に読み上げる
3. While LLM 生成中または TTS 読み上げ中, the UI shall マイク入力の受付を抑止する
4. When TTS の読み上げキューが空になったとき, the VoiceChat パイプライン shall 待機状態(IDLE)に遷移する
5. If TTS キューの完了通知が 60 秒以内に届かない場合, the VoiceChat パイプライン shall 強制的に待機状態へ復帰する

### Requirement 5: 推論バックエンドの自動選択と耐クラッシュ性

**Objective:** As a アプリ利用者, I want GPU による高速推論と、GPU 起因のクラッシュループからの自動回復, so that 端末ごとの相性差があっても安心して使える

#### Acceptance Criteria

1. When 過去に GPU 初期化の失敗痕跡がない状態でエンジン初期化を行うとき, the LLM Engine shall GPU バックエンドを優先して試行する
2. The LLM Engine shall GPU 初期化の試行前に試行マーカーを永続化し、初期化成功時に削除する
3. If 前回の GPU 初期化が完了しなかった痕跡(マーカー)が存在する場合, the LLM Engine shall CPU バックエンドで初期化する
4. If GPU 初期化が例外で失敗した場合, the LLM Engine shall 同一プロセス内で CPU バックエンドへフォールバックする
5. When `release()` 後に再度 `warmUp()` が呼ばれたとき, the LLM Engine shall エンジンを再初期化できる
6. The UI shall 使用中のバックエンド(GPU / CPU)を確認できる表示を持つ

### Requirement 6: 構造リファクタリングとテスト可能性

**Objective:** As a 開発者, I want 境界が明確で差し替え・テスト可能な構造, so that TTS 差し替え(VOICEVOX 等)や将来のモデル更新を安全に行える

#### Acceptance Criteria

1. The chat レイヤ shall LLM・TTS・録音への依存をインタフェース(`LlmEngine` / `TtsSpeaker` / `AudioSource`)経由で持つ
2. The ViewModel shall コンストラクタ注入された依存のみで動作し、JVM 単体テストで状態遷移を検証できる
3. The 文分割ロジック(SentenceChunker)と PCM フォーマット計算 shall 純粋ロジックとして分離され JVM 単体テストを持つ
4. The コードベース shall 旧実装のデッドコード(`SpeechRecognitionHelper`、テキスト推論経路、未使用の `Application.instance`)を含まない
5. The README shall 実装と一致した構成・モデル取得手順・既知の制約を記載する

## Non-Functional Requirements

### NFR 1: ビルド・テスト検証

1. The プロジェクト shall `./gradlew :app:assembleDebug` が開発機(JDK 17+ / Android SDK 35)で成功する
2. The プロジェクト shall `./gradlew :app:testDebugUnitTest` が成功する

### NFR 2: 応答レイテンシ体感

1. While 応答生成中, the TTS Speaker shall 生成完了を待たず最初の文の確定時点で発声を開始する(ストリーミング維持)

### NFR 3: ドキュメント整合

1. The リポジトリ shall `docs/specs/1-refactor-gemma4-audio-direct/` に requirements / design / tasks / impl-notes / review-notes を保持する

## Out of Scope

- モデルファイルの動的ダウンロード(サーバ配信 + WorkManager)。引き続き `adb push` 前提
- VOICEVOX / Style-BERT-VITS2 等への TTS 差し替えの実装(インタフェース分離のみ行う)
- NPU バックエンド対応(Tensor G5 / Qualcomm 専用 `.litertlm` ビルドの利用)
- E2B / 12B variant のサポート・モデル自動検出
- AICore / Gemini Nano 経路の利用
- 30 秒超の発話の VAD 分割・連続対話(push-to-talk 維持)
- SPEAKING 中の割り込み発話(barge-in)
- 会話履歴の永続化(Room 等)・多言語対応・CI 整備

## Open Questions

- **`Content.AudioBytes` のバイト形式**: 生 16-bit PCM か WAV コンテナかの公式仕様が
  LiteRT-LM ドキュメントに見当たらない。旧実装(alpha05 Conversation 経路)は生 16-bit
  LE PCM で動作していたため踏襲する方針だが、design で判断し実機検証項目とする
- **サンプリングパラメータと maxNumTokens の既定値**: マルチターン + 音声トークンを
  考慮したコンテキスト長配分を design で決定する
- **GPU 試行マーカーの粒度**: 「初期化成功まで」をプローブ範囲とするか「初回推論成功まで」
  とするかを design で決定する
