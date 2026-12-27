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

## MVP

タブ、アドレスバー検索、履歴/ブックマーク、ダウンロード、暗色化、
PiP/動画速度、YouTube広告層（cosmetic + prune最小化から）。

後回し: 同期、拡張機能、フィルターリスト更新機構（ライセンス表示とセットで検討）。

## 広告ブロック実験順序

測定系 → prune最小化（adPlacements/playerAds/adSlotsのみundefined化）
→ XHR経路とShorts reel_watch_sequence経路 → 通信遮断を1カテゴリずつ
→ Save-Data単独検証 → スキップ補助は保険へ格下げし発動回数を数える。
