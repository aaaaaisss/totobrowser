plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.aaaaaisss.toto"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.aaaaaisss.toto"
        minSdk = 26
        targetSdk = 35
        // GitHub Actions の連番で更新順序を管理する。
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("VERSION_NAME") ?: "1.0.0"
        // 端末用 APK にエミュレータ専用の x86 / x86_64 ネイティブコードを入れない。
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        create("release") {
            // 署名鍵はリポジトリに置かない。CI secret / ローカル環境変数からのみ渡す。
            // 環境変数が無い場合、releaseビルドは下のチェックで失敗する（未署名APKを黙って作らない）。
            val envKeyStore = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
            storeType = "PKCS12"
            if (envKeyStore != null) {
                storeFile = file(envKeyStore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            // 固定鍵が渡されている場合はdebugも同じ鍵で署名する。
            // debuggableなまま上書き更新でき、debug/release間でも署名が一致する。
            // 未設定時は従来の自動生成debug鍵のまま（CIを壊さない）。
            if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    // Document Start、暗色化、renderer crash handlingの互換性を最新安定版に揃える。
    implementation("androidx.webkit:webkit:1.17.0")
    // 1.2.1は安定版。Preferences APIを維持しつつ、DataStoreのR8・起動時I/O修正を取り込む。
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.core:core-splashscreen:1.0.1")
    // 2.11.2はAndroid 15以降のネットワーク制約・定期work再スケジュール修正を含む。
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("androidx.media:media:1.7.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}

// release成果物を作るタスクが実行計画に入ったら、署名鍵の指定が無い時点で止める。
gradle.taskGraph.whenReady {
    val buildsRelease = allTasks.any {
        it.name in setOf("assembleRelease", "bundleRelease", "packageRelease")
    }
    if (buildsRelease && System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
        throw GradleException(
            "KEYSTORE_FILE is not set. Release builds require the signing key via " +
                "KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD " +
                "(CI: repository secrets). The key is intentionally not stored in this repository."
        )
    }
}
