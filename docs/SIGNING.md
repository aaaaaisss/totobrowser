# 署名の固定（上書き更新できる形）

## なぜ必要か

CI の debug APK は runner ごとに自動生成される debug 鍵で署名されるため、
ビルドのたびに署名が変わり、実機へ上書き更新できない（アンインストールが必要）。
固定した鍵で署名すれば、以後は上書き更新できる。鍵は release だけでなく
debug ビルドにも使う（`app/build.gradle.kts` で、環境変数が設定されている
場合に debug の signingConfig へも同じ固定鍵を設定する）。これで
debuggable なまま上書き更新でき、debug/release 間でも署名が一致する。
環境変数が未設定の場合は従来の自動生成 debug 鍵のままなので、secret
登録前でも CI は壊れない。

鍵そのものとパスワードはリポジトリに置かない。GitHub の repository secret
にだけ置き、CI が実行時に復元する（`.github/workflows/android-ci.yml`）。
secret が未設定の間は従来どおり debug APK が成果物になるので、設定前でも CI は壊れない。

## 一度だけやること（鍵の作成と secret 登録）

鍵は自分の手元で作り、バックアップを取ること。**この鍵を失うと、以後その
アプリを上書き更新できなくなる**（再インストールになる）。

```sh
# 1. 鍵を作る（パスワードは対話で入力。alias は toto）
keytool -genkeypair -v \
  -keystore toto-release.p12 -storetype PKCS12 \
  -alias toto -keyalg RSA -keysize 4096 -validity 10950 \
  -dname "CN=toto"

# 2. base64 化する（改行なし）
base64 -w0 toto-release.p12 > toto-release.p12.b64   # macOS: base64 -i toto-release.p12 | tr -d '\n' > toto-release.p12.b64
```

GitHub リポジトリ `aaaaaisss/totobrowser` の
Settings → Secrets and variables → Actions → New repository secret で4つ登録する。

| secret 名 | 値 |
|---|---|
| `KEYSTORE_BASE64` | `toto-release.p12.b64` の中身 |
| `KEYSTORE_PASSWORD` | keystore のパスワード |
| `KEY_ALIAS` | `toto` |
| `KEY_PASSWORD` | 鍵のパスワード（keytool で keystore と同じにした場合は同じ値） |

登録したら `toto-release.p12` とパスワードを、リポジトリ外の安全な場所に
バックアップする。`.b64` ファイルは secret 登録後に消してよい。

## その後

- push のたびに CI が固定鍵で署名した debug APK（成果物
  `toto-browser-debug-apk`、保持30日）を出す。versionCode は CI の
  run number で単調増加する。release APK が必要な場合は同じ secret で
  `assembleRelease` を回せばよく、署名は debug と一致する。
- 最初の1回だけ、今入っている debug 署名版とは署名が違うので
  アンインストールして入れ直す。以後は上書き更新できる。
- ローカルで固定鍵署名の debug/release を作る場合は環境変数で渡す:
  `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD`。
  未設定のまま release を作ろうとするとビルドが失敗する（未署名 APK を黙って作らない）。
