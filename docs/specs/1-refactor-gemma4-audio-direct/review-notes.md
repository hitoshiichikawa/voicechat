# Review Notes

<!-- idd-claude:review round=1 model=claude-fable-5 timestamp=2026-06-12T00:00:00Z -->

## Reviewed Scope

- Branch: main(ローカルリポジトリ、PR なし運用)
- Reviewed HEAD: 437fec4(spec + task 1〜9 のコミット一式)
- 指摘対応コミット: 754ab2e(round 1 の F-2 / F-3 / F-4 反映)
- 対象: `app/src/main/java/jp/co/example/voicechat/**`(12 ファイル)、
  `app/src/test/**`(3 ファイル)、Gradle 設定一式、`AndroidManifest.xml`、
  `README.md` / `CLAUDE.md` / `docs/specs/1-refactor-gemma4-audio-direct/`

## Verified Requirements

すべての AC について実装上の証跡を確認した(詳細な file:line 対応は
[impl-notes.md](impl-notes.md) の AC カバレッジマップと一致することを照合済み):

- 1.1–1.5 — `Gemma4Engine.MODEL_PATH` / `litertlm-android:0.13.1` 依存 / 旧系列・MediaPipe 非依存 /
  モデル不在時の `LoadState.Failed(パス付き)` / `isModelReady` によるマイク有効化
- 2.1–2.6 — 16kHz/16bit/mono(`PcmFormat` + `AudioRecorder`)/ `record()` 結果を
  `generateFromAudio()` へ直接入力(STT なし)/ `MAX_BYTES` 打ち切り + 切り詰め /
  0.3 秒未満ガード / `grep SpeechRecognizer|RecognitionService` 0 件 / `partialAnswer` 逐次表示
- 3.1–3.3 — `obtainConversation()` による Conversation 永続化 / IDLE 時のみのリセット操作
  (UI ↻ ボタン)/ `onError` での Conversation 再作成
- 4.1–4.5 — `SentenceChunker` 文末確定 → 即 `speak(QUEUE_ADD)` / `finishTurn()` の強制発話 /
  `gestureBlocked`(PROCESSING/SPEAKING)+ IDLE ガード / `isSpeaking` drain 待ち /
  60 秒タイムアウト強制復帰
- 5.1–5.6 — マーカーなし時 GPU 優先 / 試行前マーカー永続化・成功時削除 / マーカー残存時 CPU /
  捕捉可能な GPU 失敗の同一プロセス CPU フォールバック / `release()` 後の再 `warmUp()` /
  バックエンドのステータス表示
- 6.1–6.5 — 3 境界インタフェースのコンストラクタ注入 / `VoiceChatViewModelTest`(8 件)/
  `SentenceChunker`・`PcmFormat` の純粋分離(9 件)/ デッドコード非移植 / README 整合
- NFR 1.1/1.2 — assembleDebug・testDebugUnitTest 成功(指摘対応後に再実行し 17 件グリーン)
- NFR 2.1 — 生成中(PROCESSING)から文確定ごとに発声開始
- NFR 3.1 — 当初 `review-notes.md` 不在で部分不満足(F-1)→ 本ファイル追加で解消

並行性(Mutex / AtomicBoolean / synchronized / callbackFlow + trySend / StateFlow 更新)を
重点確認したが、重大な競合状態は発見されなかった。`stop()` と `enqueue()` の TOCTOU で
停止直後の 1 発話が再生され得る点は確認したが、`pendingUtterances` のガードにより
状態整合は保たれ、設計上も厳密停止を要求していないため許容とした。

## Boundary Check

design.md File Structure Plan に列挙された全ファイルが存在し、計画外のソースはない。
禁止事項の不在を確認:

- `SpeechRecognizer` / `RecognitionService` — 0 件
- 旧 `com.google.ai.edge.litertlm:litertlm`(〜alpha05)/ MediaPipe `tasks-genai` — 依存宣言なし
- `Application.instance` companion / `generateFromText` / `SpeechRecognitionHelper` — 不在
- 旧リポジトリ `../gemma3n-voicechat` — 無変更(Out of Modification 遵守)

## Findings

| ID | 区分 | 内容 | 対応 |
|---|---|---|---|
| F-1 | should-fix | NFR 3.1 の `review-notes.md` が不在 | 本ファイル追加で解消 |
| F-2 | should-fix | `runTurn()` の `CancellationException` 再スロー時にフェーズが IDLE に戻らない(将来 `cancel()` を onCleared 以外から呼ぶと UI が固まるリスク) | 754ab2e: rethrow 前に `UiState()` へ復帰 |
| F-3 | should-fix | `生成エラー` テストの Fake が実エンジンの onError 内部リセットを模倣しておらず、リセット回数の検証が実態(2 回・冪等)と乖離 | 754ab2e: Fake が模倣し `resetCount == 2` を検証 |
| F-4 | nit | `DEFAULT_TERMINATORS` の全角/半角がフォントによって判別しづらい | 754ab2e: コメントで明示 |
| F-5 | nit | ヘッダのフェーズ表示とカード内固定文言の軽微な重複 | 実害なしのため据え置き |

## Summary

critical 0 / should-fix 3 / nit 2。should-fix はすべて round 1 内で対応し、
対応後に `assembleDebug` + `testDebugUnitTest`(17 件)の成功を再確認した。
状態機械・GPU クラッシュマーカー・Conversation 永続化・TTS drain 検知・境界分離は
design.md に忠実で、boundary 逸脱なし。実機依存の検証(AudioBytes 形式・GPU/CPU 実動作・
マルチターン体感)は deferrable task 10 として impl-notes.md に引き継がれている。

RESULT: approve
