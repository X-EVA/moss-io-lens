plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.moss.lens"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.moss.lens"
        minSdk = 33
        targetSdk = 36
        versionCode = 50
        versionName = "2.0.0"
        ndk { abiFilters += providers.gradleProperty("openrayneo.abis").orElse("arm64-v8a").get().split(',') }
    }
    buildTypes {
        getByName("debug") {
            // 2.0 起包名从 com.openrayneo.android 改成 com.moss.lens，与 1.x 老包并存、互不覆盖。
            // 老包数据目录（SharedPreferences / 记忆 / 录音）不互通，装 2.0 等于全新安装。
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-moss"
        }
        getByName("release") {
            // Signed after assembly by signRelease with the rotated OpenRayneo release key.
            signingConfig = null
            isDebuggable = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    androidResources { noCompress += "onnx" }
    sourceSets.getByName("main").assets.srcDir("../../ThirdParty/SherpaOnnx")
}

val prepareVoiceModels by tasks.registering(Exec::class) {
    val script = listOf(rootProject.file("scripts/prepare-android-voice.sh"), rootProject.file("../scripts/prepare-android-voice.sh"))
        .firstOrNull { it.exists() }
    if (script != null) commandLine("sh", script)
    outputs.files(file("libs/sherpa-onnx-2.0.1.aar"), file("src/main/assets/voice-models/campplus-zh-16k.onnx"),
        file("src/main/assets/voice-models/silero-vad.onnx"), file("src/main/assets/voice-models/segmentation.int8.onnx"))
}
// Windows 构建：语音模型与 AAR 已手工预置，跳过 prepareVoiceModels（脚本依赖 sh）

// Release APKs are signed with the OpenRayneo release key plus a v3 rotation lineage from the original debug key,
// so phones holding debug-signed installs upgrade in place. Key, lineage and the Keychain password stay outside the repo.
val signRelease by tasks.registering(Exec::class) {
    val keys = File(System.getProperty("user.home"), ".openrayneo-signing")
    val apks = layout.buildDirectory.dir("outputs/apk/release").get().asFile
    val apksigner = "${android.sdkDirectory}/build-tools/${android.buildToolsVersion}/apksigner"
    commandLine("sh", "-c", """
        set -eu
        OPENRAYNEO_RELEASE_PASS=${'$'}(security find-generic-password -s openrayneo-android-release -w)
        export OPENRAYNEO_RELEASE_PASS
        "$apksigner" sign --ks "$keys/openrayneo-release.jks" --ks-key-alias openrayneo --ks-pass env:OPENRAYNEO_RELEASE_PASS \
            --min-sdk-version 33 --v1-signing-enabled false --v2-signing-enabled false --lineage "$keys/rotation.lineage" --out "$apks/app-release.apk" "$apks/app-release-unsigned.apk"
        "$apksigner" verify "$apks/app-release.apk"
    """.trimIndent())
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(signRelease) }

dependencies {
    implementation(files("libs/sherpa-onnx-2.0.1.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}


