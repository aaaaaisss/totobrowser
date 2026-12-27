# ととぶらうざ 引き継ぎ資料

## 目的
Android WebViewベースのブラウザ。Google画像検索のポップアップ表示、WebView表示領域、
YouTubeのPiP、動画再生速度、軽量広告ブロックを実装している。
2026-12-27に、ねこぶらうざ（neco-browser、maruブランチ）をベースに置き換えて再出発した。
設計原則は docs/DESIGN.md、改善計画は docs/PLAN.md を参照。

- アプリ名: ととぶらうざ / applicationId・namespace: `io.github.aaaaaisss.toto`

## 現在の重要な実装

- `app/src/main/java/io/github/aaaaaisss/toto/MainActivity.kt`
  - Activity root、Window Insets、全画面動画、PiP、PiP/速度操作UI
- `app/src/main/java/io/github/aaaaaisss/toto/ui/BrowserScreen.kt`
  - Compose UI、WebView配置、全画面開始時の動画操作UI表示
- `app/src/main/java/io/github/aaaaaisss/toto/web/BrowserWebView.kt`
  - WebView設定、popup WebView、PiP用JS、動画速度適用
- `app/src/main/java/io/github/aaaaaisss/toto/web/AdBlockInjector.kt`
  - document-start注入。層分離済み（下記）
- `app/src/main/java/io/github/aaaaaisss/toto/data/BrowserModels.kt`
  - BrowserSettings、タブ、設定ページ
- `app/src/main/java/io/github/aaaaaisss/toto/data/BrowserRepository.kt`
  - DataStore永続化
- `app/src/main/java/io/github/aaaaaisss/toto/core/`
  - 純粋ロジック（UrlPolicy / PipStateMachine / AdLayers）と単体テスト。
    本体未接続。段階移行（docs/PLAN.md 段階2）で接続していく。
- `app/build.gradle.kts`
  - releaseでR8・リソース縮小。署名は環境変数/secretのみ（下記）

## 広告ブロック（現状の実態）
注入スクリプトは層に分かれている: cosmetic CSS / prune+fetchフック（player応答の広告キー削除と
ADUNIT書換え）/ スキップ補助 / Service Worker削除。メディア通知・自動再開・速度維持・
visibility偽装は動画機能層として常時有効。広告トグルOFFでは広告層とSave-Dataだけが止まる
（document-start登録のため切替は新規タブから反映）。
通信遮断（shouldInterceptRequestでの空応答）は入っていない。過去に試してYouTubeが
永久読み込みになったため撤回した経緯がある。実験順序は docs/PLAN.md 参照。
Soul Browserはクローズドソースで、参考にするのは機能・挙動のアイデアまで。

## 設定UI
暗色化と広告ブロックは、それぞれ単一トグル。
暗色化は `WebSettingsCompat.setAlgorithmicDarkeningAllowed()` を使用し、`setForceDark()`は使用していない。

## 動画操作
- ユーザーが設定した許可ホストで動画操作UIを表示
- 全画面動画中もPiPボタン・速度ボタンを表示
- 再生速度は `defaultPlaybackRate` と `playbackRate` の両方を設定し、MutationObserver等で再適用
- PiP自動再開は「画面内比率・サイズ・ミュートで判定した主video」だけに限定
  （ショートの非アクティブリール蘇生による再生/停止ループ対策。実機未検証）

## ビルド
JDK 17 / Android SDK 35。CIで lint + ユニットテスト + debug APK を毎push実行。
Gradle wrapper jar はリポジトリに置かずCIで生成する。ローカル環境ではGradle依存取得が
失敗するため、ビルド検証はCIが正。

署名鍵はリポジトリに置いていない。releaseビルドには環境変数
（KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD、CIではrepository secret）
での鍵指定が必須で、無い場合はビルドが失敗する。新しい鍵で始める方針のため、
旧ねこぶらうざとは別アプリとして再インストールになる。

## 注意
- `local.properties`、`build/`、`.gradle/` は同梱していない。
- ルート直下に旧アップロード由来の重複ファイルがGitHub側に残っている（掃除は後日まとめて）。
