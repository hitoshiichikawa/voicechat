# CLAUDE.md

## プロジェクト概要

オンデバイス日本語音声会話デモ(Android / Kotlin / Compose)。
マイク PCM → Gemma 4 E4B(LiteRT-LM 0.13.1、音声直入力)→ TextToSpeech の 2 段パイプライン。
`../gemma3n-voicechat` の後継リファクタ。

## ビルド・テスト

```bash
./gradlew :app:assembleDebug          # ビルド(コンパイル検証を兼ねる)
./gradlew :app:testDebugUnitTest      # JVM 単体テスト(実装変更時は必ず実行)
./gradlew :app:installDebug           # 実機インストール
```

- JDK 17+ / Android SDK 35 / 実機は API 31+
- モデル(3.66GB)は git 管理外。README の手順で `/data/local/tmp/llm/` に adb push する
- 実機がなくても assembleDebug + 単体テストまでは検証可能

## アーキテクチャの要点

- `chat/VoiceChatViewModel` は Android 非依存。依存は境界インタフェース
  (`llm/LlmEngine`・`tts/TtsSpeaker`・`audio/AudioSource`)経由でコンストラクタ注入
  (`di/AppContainer`、Hilt 不使用)
- `llm/Gemma4Engine`: Conversation 永続化 = マルチターン記憶。GPU クラッシュマーカー
  (`filesDir/gpu_probe_pending`)で SIGSEGV 端末を CPU に自動フォールバック
- エラーはテキストトークンとして流さず Flow 例外で伝える(TTS が読み上げる事故防止)
- 状態機械: IDLE → RECORDING → PROCESSING(生成中、TTS 並走)→ SPEAKING(TTS 排出待ち)→ IDLE

## 開発プロセス(idd-claude 流)

- 仕様変更は `docs/specs/<N>-<slug>/` に requirements(EARS)/ design / tasks を起こしてから実装する
- 実装後は impl-notes.md(AC カバレッジ + 検証結果)と review-notes.md を残す
- 既存スペック: `docs/specs/1-refactor-gemma4-audio-direct/`

## 注意事項

- `litertlm-android` の Kotlin API はドキュメントが追いついていないことがある。
  シグネチャ不明時は AAR を javap で確認する(impl-notes に手順あり)
- 実機での音声入力検証(AudioBytes バイト形式)は spec #1 の deferrable task 10 として未実施
