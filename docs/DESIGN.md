# ととぶらうざ 設計

## 原則（ねこぶらうざの反省から）

1. **状態の真実は1箇所**。タブ・全画面・PiP・再生速度・現在URLは、それぞれ所有者を1つ決める。
   三重・四重持ちをしない。
2. **PiPは明示的な状態機械**。真偽値の組合せとタイマー競合で遷移しない。
   対象videoの同一性とユーザー意図はネイティブ側で一元管理し、JSは報告者と実行者に徹する。
   自動再開は「指定videoが意図=再生のときに理由不明で止まった場合」だけ。
3. **広告ブロックは層＋測定**。cosmetic / prune / スキップ補助 / 通信遮断を分離し、
   各層の効果を数字（広告表示秒数、初回フレーム、スピナー発生）で見る。
   トグルは最初から正しく効かせる。メディア通知・速度維持は動画機能側として分離する。
4. **注入スクリプトは資産として管理**。assets/scripts/*.js + メタデータ（対象オリジン、タイミング、
   有効化条件）。ブリッジは1本に統合し、ネイティブ側でオリジンを検証する。
5. **テストとCIは初日から**。純粋ロジックは core パッケージに置き単体テスト。
   CIで lint + ユニットテストを毎push実行する。
6. **署名鍵はsecretのみ**。リポジトリに鍵もパスワードも置かない。releaseは鍵指定が無ければ失敗する。

## 構成

依存方向は一方向のみ: `app -> feature -> web/data -> core`。
まずパッケージ境界を正し、安定してからGradleモジュール分割する。

```
core/     純粋Kotlin（Android非依存・単体テスト対象）
  url/      UrlPolicy, HostMatcher
  model/    Tab, Bookmark, HistoryEntry, Settings
  adblock/  AdDecision（純粋関数）, Layers
data/     Repository（codec分離・スキーマ版管理）, DownloadRepository
web/      TabSession, WebViewPool, clients, scripts, bridges
feature/  tabs, address, video（PipController状態機械）, adblock, settings, downloads
app/      MainActivity（薄く。結線のみ）
```

## 現在地（2026-12-27）

新規実装は取りやめ、neco-browser（maru: 鍵除去・ショートPiP修正・広告層分離済み）を
ベースに置き換えた。上記原則は、今後の段階移行（docs/PLAN.md）の到達目標として使う。
新規実装側で作った純粋ロジック（UrlPolicy / PipStateMachine / AdLayers）と単体テストは
core パッケージに残してあり、段階2以降で本体へ接続する。

2026-12-27 磨き込み（担当: docs/・MainActivity・CrashDiagnostics・
BrowserApplication・PipControlReceiver）:
- PipStateMachineの接続可否を既存PiP経路と突き合わせて判断し、**今回は見送り**。
  現在のメディア報告は集約真偽値のみでvideoの同一性・停止理由が無く、
  video指定の実行口も無いため、MainActivity側だけで繋ぐと真実の置き場が
  増えるだけになる。現状経路・接続点・段階移行案・実機確認項目は
  docs/PIP_DESIGN.md に残した。接続はweb/側の同一性付き報告（段階A）から。
- 担当ファイルの低リスク監査を実施（挙動変更なし）: PiP移行失敗の例外理由を
  診断へ記録、破棄済みActivityへの遅延PiP要求と静的参照リークの遮断、
  CrashDiagnosticsのSimpleDateFormat競合・既読キー蓄積・未捕捉例外時の
  元ハンドラ保証、PipControlReceiverの未知action遮断と宛先不在の記録、
  未使用import/write-onlyフィールドの除去。
- 残課題: MediaSessionコールバックが動画を操作しない（対象video指定の
  実行口とセットで直す）、再生中はメタデータ（タイトル/URL）が更新されない、
  診断ログの全量読み書きが呼び出しスレッド上で行われる、
  videoDimensions/Boundsのタブ別記録にタブ終了時の掃除口が無い。

## 広告ブロック実験順序

測定系 → prune最小化（adPlacements/playerAds/adSlotsのみundefined化）
→ XHR経路とShorts reel_watch_sequence経路 → 通信遮断を1カテゴリずつ
→ Save-Data単独検証 → スキップ補助は保険へ格下げし発動回数を数える。
