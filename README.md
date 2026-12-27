# ととぶらうざ (Toto Browser)

Android WebView ブラウザ。ねこぶらうざ（neco-browser）をベースに、
構造を段階的に作り直していくプロジェクト。

- 設計原則: [docs/DESIGN.md](docs/DESIGN.md)
- 改善計画: [docs/PLAN.md](docs/PLAN.md)
- 引き継ぎ資料: [AI_HANDOFF.md](AI_HANDOFF.md)

## ビルド

JDK 17 / Android SDK 35。CI（GitHub Actions）で lint + ユニットテスト + debug APK を毎 push 実行する。
Gradle wrapper jar はリポジトリに置かず、CI で生成する。

release ビルドの署名鍵はリポジトリに置かない。環境変数
（`KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`、CI では repository secret）
での指定が必須で、無い場合はビルドが失敗する。
