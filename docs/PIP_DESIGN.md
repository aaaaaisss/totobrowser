# PiP状態機械の接続設計メモ

2026-12-27 時点の判断: **今回は接続しない**。
`core/video/PipStateMachine` は未接続のまま残し、接続は web/ 側のメディア報告を
拡張する段階移行（下記）で行う。理由は「接続に必要な情報が現在のブリッジに無く、
MainActivity 側だけで繋ぐと、状態機械の目的（対象videoの同一性で自動再開を絞る）
を果たせないまま真実の置き場が増える」ため。

## 現状の経路

自動再開・主video判定・ユーザー意図は、すべて注入JS側にある。

- `web/AdBlockInjector.kt` の `MEDIA_JS`（YouTube originのみ、常時有効）:
  - 主video判定 `primaryVideo()` / `isPrimaryVideo()`: 画面内比率0.5以上・
    120x68以上・ミュート除外（広告ミュートは例外）でスコア最大のvideo。
  - 自動再開: `pause` イベント監視（400ms後に再確認して `play()`）と
    2秒ポーリングの二重。条件は「主video・意図がpauseでない・広告表示中でない・
    seekingでない」。**PiP中かどうかは条件に入っていない**（インラインでも再開する）。
  - ユーザー意図 `userIntent`: pointerdown / Space・kキー / ネイティブからの
    `toto-user-intent` カスタムイベントで更新。直近3秒の操作もpause扱いにする。
  - メディア報告 `notifyMediaState()`: 「実再生中のvideoが1つでもあるか」の
    集約真偽値だけを `TotoMediaBridge.onMediaPlay(title, url)` /
    `onMediaPause()` / `onMediaEnded()` で送る。2秒ごとに強制再通知する。
- `web/BrowserWebView.kt` のブリッジ `TotoMediaBridge`: オリジン検証後に
  `MainActivity.onWebMediaPlay/Pause/Ended` へ渡す。**videoの同一性・tabId・
  停止理由（ユーザー操作か否か）は渡らない**（tabIdはクロージャにあるが未使用）。
- `MainActivity`: `webMediaPlaying`（真偽値）と `PipPhase`
  （IDLE / AWAITING_FULLSCREEN / AUTO_FULLSCREEN。全画面経由の局面だけを表す）、
  `pictureInPictureActive`、`pictureInPictureTransitionRequested`、
  `pipSavedHostParams`、`isInPictureInPictureMode` の複数でPiP状態を持つ。
  `onWebMediaPause` は遷移中・非RESUMED時に報告を捨てる（意図の記録には使えない）。
- PiP入口は3経路＋自動: 全画面custom view経由（ブラウザtask先行起動）、
  インライン隔離CSS経由（`prepareInlinePipContent`）、全画面化タップ横取り経由
  （`requestVideoFullscreenByTap`、ショートは除外）、Android 12+ の
  `setAutoEnterEnabled` と `onUserLeaveHint`。
- 実行側（`BrowserWebViewRegistry`）: `toggleVideoPlayback`（再生中先頭 or
  `media[0]` をトグル）、`seekVideo`（全videoに適用）、
  `prepareInlinePipContent`（再生中先頭 or 最大面積。主video判定とは別の選び方）。
  **videoを指定して再生/停止する実行口は無い**。
- PiPリモート操作は `PipControlReceiver` → `handlePipPlayPause/Seek` → 上記トグル/シーク。
  MediaSessionのコールバック（onPlay/onPause/onStop）は状態表示だけで動画を操作しない。

## 接続を見送る根拠

1. **同一性が無い**: 状態機械の核は `targetVideoId` と「指定外videoの停止に
   反応しない」こと。現在の報告は集約真偽値のみで、どのvideoが止まったか
   分からない。合成ID（例: 常に "primary"）で繋ぐと非対象リール保護が無効化され、
   ショートPiPループ対策として作った意味が消える。
2. **実行口が無い**: `Effect.PlayVideo(id)` / `PauseVideo(id)` を実行できる
   レジストリAPIが無く、あるのはトグルだけ。再生中にPlayVideoをトグルで
   代用すると停止してしまう。
3. **意図の真実がJS側にある**: userIntent・広告表示中・seeking・ended の判定は
   JSにしか無い。ネイティブ側に影の意図を持たせると二重管理になり、
   `onWebMediaPause` の報告破棄（遷移中・非RESUMED）で影は実態とずれる。
   これは DESIGN.md 原則1（状態の真実は1箇所）に反する。
4. **意味論が現行挙動と違う**: 状態機械はインラインでの自動再開を禁止するが、
   現行JSはインラインでも再開する（バックグラウンド再生の安全弁として働いている
   可能性がある）。そのまま接続すると日常挙動が変わる。どちらが正かは
   実機確認と方針決定が先。
5. **次元が足りない**: 状態機械に tabId・複数Activity（ブラウザtaskの別インスタンス）・
   広告・ended/seeking の概念が無い。`PipPhase`（全画面経由の局面）と
   状態機械の `Mode`（INLINE/FULLSCREEN/PIP）は直交する軸で、単純置換できない。
   `Effect.EnterPip/ExitPip` も、実際の入口3経路＋自動進入と、終了時の復元処理
   （host params・隔離CSS・自動全画面の解除）に対応していない。

MainActivity内だけの「影の状態機械」接続（報告を流してログだけ出す等）も
見送る。判断に使えない影は、ずれたときに原因調査を惑わせるだけのため。
影を入れるなら下記段階Aの「同一性付き報告」とセットにする。

## 接続点（段階移行で触る場所）

- 報告（web/）: `MEDIA_JS` に video要素ごとの安定IDを付け
  （WeakMapで要素→ID。ただしYouTubeは同じ要素を使い回して次のリールを
  流すことがあるため、`emptied`/`src`変化で世代を進める）、主video変化・
  再生・停止を `videoId + userInitiated + ended/seeking/adShowing` 付きで報告する。
  ブリッジは tabId を付けて `MainActivity` へ渡す。
- 判断（core/）: `PipStateMachine` に tabId 次元（タブごと、または対象タブ1つに
  限定する決定）と、インライン自動再開の方針（禁止のままか、条件付き許可か）を
  入れてから接続する。広告中・seeking・ended は報告側で弾くか状態機械で弾くか決める。
- 実行（web/）: `playVideo(tabId, videoId)` / `pauseVideo(tabId, videoId)` を
  レジストリに追加し、JS側はIDが現在の要素対応と一致する場合だけ実行する。
  `toggleVideoPlayback` / `seekVideo` も主video対象へ寄せる。
- 入口・出口（MainActivity）: `PipPhase` と `Mode` を `PipController` に統合し、
  `pictureInPictureActive` 等は導出値にする。MediaSessionとPiPリモート操作は
  `onUserIntent` 経由にして、意図の入口を1つにする。

## 段階移行案

- 段階A（挙動不変・web/）: 同一性付き報告を追加し、ネイティブは状態機械を
  影で回して「JSが再開した場面で状態機械は何と言ったか」を診断カウンタに残す。
  自動再開の実行はJSのまま。ここでIDの安定性（リール使い回し）と
  userInitiated判定の精度を実測する。
- 段階B（判断の移管）: インライン方針を決めた上で、自動再開の判断を
  状態機械へ移し、JSは報告者と実行者に徹する。ポーリングは報告用ハートビートに
  格下げする。対象はまずPiP中・全画面中から（現行JSとの差が小さい範囲）。
- 段階C（状態の一本化）: `PipPhase`/`Mode`/真偽値群を統合し、
  MediaSession・リモート操作・シークを対象videoへ寄せる。
  `webMediaPlaying` は状態機械と報告から導出する。
- 各段階で特性テスト（core単体）と実機確認（下記）を挟む。一括置換はしない。

## 実機確認項目（接続前・段階ごとに）

- ショートPiP: スワイプで次リールへ進んだとき止まらない／旧リールが蘇生しない／
  ループ周期が無いこと。PiPのまま長時間放置。
- 通常動画PiP: 全画面経由・インライン経由・YouTube内PiPボタン・ホーム離脱
  （Android 12+自動進入と、それ未満の明示進入）の各入口と、復帰時の表示崩れ。
- ユーザー停止の尊重: PiPリモートの再生/停止・±10秒、ページ内タップ停止、
  通知/MediaSessionからの操作（現状は動画を操作しない点も含め確認）。
- 意図不明の停止: 通知シェード開閉、他アプリの音声フォーカス、画面ロック復帰で
  再開すべきか／すべきでないか（インライン方針の判断材料）。
- 広告表示中の停止・終了直後・次動画への自動遷移で誤再開しないこと。
- タブ切替・ホームタブ表示中に背後の動画で誤PiPしないこと。別taskの
  ブラウザ画面を開いた状態でのPiP操作の宛先。
- ミュート自動プレビューや小さい埋め込み動画を主videoと誤認しないこと。
