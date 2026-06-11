# Gemma 4 Voice Chat (Android, Kotlin)

オンデバイスで完結する日本語音声会話デモ。Gemma 4 の音声直入力機能を使い、STT を省略して
**マイク → Gemma 4 → TTS** の 2 段パイプラインで会話する。会話履歴は端末内の
LLM コンテキストとして保持され、マルチターンの文脈がつながる。

[gemma3n-voicechat](../gemma3n-voicechat) の後継。移行の経緯・設計判断は
[docs/specs/1-refactor-gemma4-audio-direct/](docs/specs/1-refactor-gemma4-audio-direct/) を参照。

## 構成

| レイヤ | 実装 |
|---|---|
| LLM | Gemma 4 E4B `gemma-4-E4B-it.litertlm`(約 3.66GB、混合量子化済み) |
| 推論 | LiteRT-LM `com.google.ai.edge.litertlm:litertlm-android:0.13.1`(Conversation API) |
| 音声入力 | `AudioRecord` 16kHz / 16-bit PCM / mono / ≤30 秒(音声直入力、STT なし) |
| 音声出力 | Android `TextToSpeech` (ja_JP)、文単位ストリーミング再生 |
| UI | Jetpack Compose(push-to-talk) |
| 言語 | Kotlin 2.2 |
| 最低 SDK | API 31 (Android 12) |

## 動作要件

- 推奨: RAM 8GB 以上(E4B のピークメモリ約 3.3GB)、Snapdragon 8 Gen 2 以降 / Tensor G3 以降
- ストレージ: モデル領域として 4GB 以上

## モデルの取得と配置

```bash
# 1) ダウンロード(litert-community org。Gemma ライセンスへの同意が必要な場合あり)
huggingface-cli download \
  litert-community/gemma-4-E4B-it-litert-lm \
  gemma-4-E4B-it.litertlm \
  --local-dir ./models

# 2) 端末に転送
adb shell mkdir -p /data/local/tmp/llm/
adb push ./models/gemma-4-E4B-it.litertlm /data/local/tmp/llm/gemma-4-E4B-it.litertlm
```

モデルパスを変える場合は `Gemma4Engine.MODEL_PATH` を変更する。

> 本番リリースでは APK 同梱は不可(3.66GB)。サーバ配信 + 初回起動時ダウンロード +
> WorkManager で再開可能化、が定石(本デモではスコープ外)。

## ビルドと実行

```bash
./gradlew :app:assembleDebug          # ビルド
./gradlew :app:testDebugUnitTest      # JVM 単体テスト
./gradlew :app:installDebug
adb shell am start -n jp.co.example.voicechat/.MainActivity
```

初回起動時にモデルをロード(10〜30 秒)。ヘッダに「待機中 · GPU」等が出たら、
マイクボタンを**押しながら**話し、**離すと**音声がそのまま Gemma 4 に送られ応答が返る。
右上の ↻ ボタンで会話履歴をリセット。

## アーキテクチャ

```
ui/VoiceChatScreen ── chat/VoiceChatViewModel(状態機械: IDLE→RECORDING→PROCESSING→SPEAKING)
                          │ LlmEngine          │ TtsSpeaker            │ AudioSource   ← 境界 IF
                          │ llm/Gemma4Engine   │ tts/AndroidTtsSpeaker │ audio/AudioRecorder
```

- `chat` レイヤは Android 非依存(インタフェース注入)。状態遷移は JVM 単体テストで検証
- `Gemma4Engine` は `Conversation` を 1 個保持し続けることでマルチターン記憶を実現。
  リセット操作・生成エラー時のみ再作成
- TTS 差し替え(VOICEVOX / Style-BERT-VITS2 等)は `TtsSpeaker` の実装追加だけで可能

## レイテンシ最適化

1. **モデルプリロード**: `Application.onCreate` で `warmUp()` を呼び、初回推論の遅延を吸収
2. **文単位 TTS ストリーミング**: 応答ストリームの文末(。!?)検出で即座に
   `TextToSpeech.speak(QUEUE_ADD)` へフラッシュ。発声開始は生成完了を待たない
3. **GPU バックエンド + クラッシュマーカー**: GPU を優先試行しつつ、初期化試行前に
   マーカーを永続化。GPU 初期化がプロセス死(SIGSEGV)した場合も次回起動で自動的に
   CPU へフォールバックし、クラッシュループに陥らない

## 既知の制約

- 音声入力は **30 秒上限**。長時間発話は push-to-talk の押し直しで分割する
- 応答読み上げ中の割り込み発話(barge-in)は不可(読み上げ完了まではマイク無効)
- `Content.AudioBytes` に渡すバイト形式は生 16-bit LE PCM(旧実装の動作実績踏襲)。
  公式仕様が未公開のため、実機での動作確認項目になっている(specs の deferrable task 10)
- GPU マーカーが一度残ると以後 CPU 固定(アプリのデータ消去で GPU 再試行)
- `.litertlm` パッケージの実効コンテキストは最大 32K。長い会話はリセットを推奨

## 拡張ポイント

- TTS を VOICEVOX Core / Style-BERT-VITS2 に差し替え → `TtsSpeaker` 実装を追加し
  `AppContainer` で差し替えるだけ
- 会話履歴の永続化: Room + Flow
- E2B(軽量版 2.58GB)/ NPU 専用ビルド(Tensor G5 / Snapdragon 8 Elite)への切り替え
