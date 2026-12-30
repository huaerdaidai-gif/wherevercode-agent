// Duty heartbeat lifecycle: AgentService owns screen-off heartbeat;
// Activity onPause pauses only the WebView poll loop.
// stopDuty (service destroy / seat disable) ends heartbeat + wake lock.
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Properties
import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
    id("jacoco")
}

val enableCoverage = providers.gradleProperty("enableCoverage").orNull == "true"

jacoco {
    toolVersion = "0.8.11"
}

// 真实版本信息——提交 SHA 与 UTC 构建时间，烘进 BuildConfig。
// `git rev-parse HEAD` 在 CI 的浅克隆里也能工作（HEAD 提交本身存在）；
// 不在 git 仓库里（例如纯源码导出）或 git 不可用时回退为 "unknown"，构建不失败。
// 注意：不能写 java.io.ByteArrayOutputStream / java.time.Instant——
// Kotlin DSL 脚本里 `java` 会被 Project.java 扩展遮住，必须用 import。
val commitSha: String = providers.gradleProperty("ciCommitSha")
    .orNull?.trim()?.takeIf { it.matches(Regex("[0-9a-f]{40}")) }
    ?: try {
        providers.exec {
            commandLine("git", "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.orNull?.trim()
            ?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }
val buildTimeUtc: String = providers.gradleProperty("ciBuildTimeUtc")
    .orElse(providers.environmentVariable("CI_BUILD_TIME_UTC"))
    .orNull?.trim()?.takeIf { it.isNotEmpty() }
    ?: Instant.now().toString()
fun releaseConfigValue(property: String, environment: String): String =
    providers.gradleProperty(property).orElse(providers.environmentVariable(environment)).getOrElse("")
fun buildConfigString(value: String): String =
    "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

// Public builds default to no platform host, channel IDs, or certificate pin.
// Maintainers may provide these through local Gradle properties or environment
// variables; never commit private deployment values to this repository.
val platformHost = releaseConfigValue("platformHost", "WHEREVERCODE_PLATFORM_HOST")
val platformDefaultChannel = releaseConfigValue("platformDefaultChannel", "WHEREVERCODE_PLATFORM_DEFAULT_CHANNEL")
// Legacy env WHEREVERCODE_PLATFORM_V5_CHANNEL is still honoured as a fallback
// (compat mapping); new setups should use WHEREVERCODE_PLATFORM_CHANNEL.
val platformChannel = providers.gradleProperty("platformChannel")
    .orElse(providers.environmentVariable("WHEREVERCODE_PLATFORM_CHANNEL"))
    .orElse(providers.environmentVariable("WHEREVERCODE_PLATFORM_V5_CHANNEL"))
    .getOrElse("")
val pinnedPlatformHost = releaseConfigValue("pinnedPlatformHost", "WHEREVERCODE_PINNED_PLATFORM_HOST")
val pinnedPlatformSha256 = releaseConfigValue("pinnedPlatformSha256", "WHEREVERCODE_PINNED_PLATFORM_SHA256")
val updateDriveFileId = releaseConfigValue("updateDriveFileId", "WHEREVERCODE_UPDATE_DRIVE_FILE_ID")

// One release counter, independent of workflow-specific run_number values.
val releaseVersion = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val minimumUpgradeVersionCode = releaseVersion.getProperty("minimumUpgradeVersionCode").toInt()
val versionOverride = providers.gradleProperty("appVersionCode")
    .orElse(providers.environmentVariable("WHEREVERCODE_VERSION_CODE")).orNull?.trim()
val appVersionCode = versionOverride?.let {
    it.toIntOrNull() ?: error("appVersionCode / WHEREVERCODE_VERSION_CODE must be an integer")
} ?: releaseVersion.getProperty("versionCode").toInt()
require(appVersionCode in minimumUpgradeVersionCode..2_100_000_000) {
    "versionCode must be at least $minimumUpgradeVersionCode to upgrade installed Build 182"
}
val appVersionName = releaseVersion.getProperty("versionName") + ".$appVersionCode+" +
    commitSha.take(8) + "." + buildTimeUtc.filter { it.isDigit() }.take(14)
val signingKeystoreFile = providers.environmentVariable("ANDROID_KEYSTORE_FILE").orNull?.trim().orEmpty()
if (signingKeystoreFile.isNotEmpty()) {
    val published = providers.environmentVariable("ANDROID_LAST_PUBLISHED_VERSION_CODE").orNull?.toIntOrNull()
    require(published != null && appVersionCode > published) {
        "Maintainer build requires a counter above ANDROID_LAST_PUBLISHED_VERSION_CODE"
    }
    val expectedCertificate = providers.environmentVariable("ANDROID_SIGNING_CERT_SHA256")
        .orNull?.trim()?.lowercase()?.replace(":", "").orEmpty()
    require(expectedCertificate.matches(Regex("[0-9a-f]{64}"))) {
        "Maintainer build requires the full historical ANDROID_SIGNING_CERT_SHA256"
    }
    val password = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get().toCharArray()
    val certificate = try {
        val keystore = KeyStore.getInstance(file(signingKeystoreFile), password)
        val alias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
        require(keystore.isKeyEntry(alias)) { "Maintainer signing alias is not a private-key entry" }
        requireNotNull(keystore.getCertificate(alias)) { "Maintainer certificate is missing" }
    } finally { password.fill('\u0000') }
    val actualCertificate = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString("") { "%02x".format(it) }
    require(actualCertificate == expectedCertificate) { "Maintainer certificate does not match the installed historical certificate" }
}



// Rust core (wc-bindings) shell integration: UniFFI Kotlin bindings are
// generated at build time from the host-built library and
// libwc_bindings.so is cross-compiled for arm64-v8a into a generated
// jniLibs tree (see android/tools/build-wc-bindings.sh). Nothing
// generated is committed; a missing cargo/NDK fails the build closed
// with an explicit message instead of shipping an unloadable core.
// On-device loading remains NOT_RUN.
val wcKotlinBindingsDir = layout.buildDirectory.dir("generated/wc-bindings/kotlin")
val wcJniLibsDir = layout.buildDirectory.dir("generated/wc-bindings/jniLibs")
val buildWcBindings = tasks.register<Exec>("buildWcBindings") {
    description = "Generate UniFFI Kotlin bindings and build libwc_bindings.so (arm64-v8a)"
    inputs.dir(rootProject.projectDir.resolve("../rust/crates/wc-bindings"))
    inputs.dir(rootProject.projectDir.resolve("../rust/crates/wc-task-core"))
    inputs.file(rootProject.projectDir.resolve("../rust/Cargo.toml"))
    inputs.file(rootProject.projectDir.resolve("../rust/Cargo.lock"))
    inputs.file(rootProject.projectDir.resolve("tools/build-wc-bindings.sh"))
    outputs.dir(wcKotlinBindingsDir)
    outputs.dir(wcJniLibsDir)
    commandLine(
        "bash",
        rootProject.projectDir.resolve("tools/build-wc-bindings.sh").absolutePath,
        wcKotlinBindingsDir.get().asFile.absolutePath,
        wcJniLibsDir.get().asFile.absolutePath,
    )
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(buildWcBindings)
}
tasks.matching { it.name.startsWith("ksp") }.configureEach {
    dependsOn(buildWcBindings)
}
tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("JniLibFolders")
}.configureEach {
    dependsOn(buildWcBindings)
}

android {
    namespace = "wherevercode.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "wherevercode.agent"
        // minSdk 26 (Android 8.0+).
        minSdk = 26
        // Deliberate: targetSdk 28 (see android/README.md).
        // Android 10 (API 29+) forbids execve() on files in the app's writable
        // home directory (W^X). Termux kept targetSdk 28 for exactly this reason:
        // npm-installed agent CLIs must stay executable in the sandbox.
        // Cost: no Google Play (Play requires targetSdk 35 since 2025-08-31).
        // Distributed as a sideloaded APK (see SECURITY.md).
        targetSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = appVersionCode
        versionName = appVersionName

        // 真实版本信息（commitSha / buildTimeUtc 见文件顶部）。
        buildConfigField("String", "COMMIT_SHA", "\"$commitSha\"")
        buildConfigField("String", "BUILD_TIME", "\"$buildTimeUtc\"")
        buildConfigField("String", "PLATFORM_HOST", buildConfigString(platformHost))
        buildConfigField("String", "PLATFORM_DEFAULT_CHANNEL", buildConfigString(platformDefaultChannel))
        buildConfigField("String", "PLATFORM_CHANNEL", buildConfigString(platformChannel))
        buildConfigField("String", "PINNED_PLATFORM_HOST", buildConfigString(pinnedPlatformHost))
        buildConfigField("String", "PINNED_PLATFORM_SHA256", buildConfigString(pinnedPlatformSha256))
        buildConfigField("String", "UPDATE_DRIVE_FILE_ID", buildConfigString(updateDriveFileId))

        ndk {
            // arm64-v8a only; one ABI keeps the APK small.
            val requestedAbis = providers.gradleProperty("androidAbis")
                .getOrElse("arm64-v8a").split(",")
            require(requestedAbis.isNotEmpty() && requestedAbis.all { it in setOf("arm64-v8a", "x86_64") }) {
                "androidAbis supports arm64-v8a and x86_64 only"
            }
            abiFilters += requestedAbis
        }
    }

    // With AGP 8.1, extract page-aligned ELF libraries during installation.
    packaging.jniLibs.useLegacyPackaging = true

    buildFeatures {
        // 新版 AGP 默认不生成 BuildConfig；打开它才能读 COMMIT_SHA / BUILD_TIME。
        buildConfig = true
        // 监督卡：席位监督仪表盘用 Jetpack Compose 渲染。
        compose = true
    }

    composeOptions {
        // 与 Kotlin 1.9.0 对应的 Compose 编译器扩展版本。
        kotlinCompilerExtensionVersion = "1.5.2"
    }

    // Production builds only use an explicitly supplied historical maintainer
    // key. Missing key means unsigned, never an automatic debug-key replacement.
    signingConfigs {
        if (signingKeystoreFile.isNotEmpty()) {
            create("maintainer") {
                storeFile = file(signingKeystoreFile)
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").get()
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // CI/debug installs coexist with the established app and its data.
            applicationIdSuffix = ".ci"
            enableUnitTestCoverage = enableCoverage
            buildConfigField("boolean", "MAINTAINER_SIGNED", "false")
        }
        create("compat") {
            initWith(getByName("debug"))
            applicationIdSuffix = ""
            matchingFallbacks += listOf("debug")
            signingConfig = if (signingKeystoreFile.isNotEmpty()) signingConfigs.getByName("maintainer") else null
            buildConfigField("boolean", "MAINTAINER_SIGNED", signingKeystoreFile.isNotEmpty().toString())
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (signingKeystoreFile.isNotEmpty()) signingConfigs.getByName("maintainer") else null
            buildConfigField("boolean", "MAINTAINER_SIGNED", signingKeystoreFile.isNotEmpty().toString())
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            // Robolectric tests inflate real views/drawables; this
            // makes AGP package the app resources for unit tests.
            isIncludeAndroidResources = true
        }
    }

    // Generated UniFFI Kotlin sources + generated jniLibs (libwc_bindings.so).
    sourceSets {
        getByName("main") {
            java.srcDir(wcKotlinBindingsDir)
            jniLibs.srcDir(wcJniLibsDir)
        }
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    maxParallelForks = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    jvmArgs(
        "-Xmx1280m",
        "-XX:+TieredCompilation",
        "-XX:TieredStopAtLevel=1",
        "-Drobolectric.logging.enabled=false",
    )
    extensions.findByType(org.gradle.testing.jacoco.plugins.JacocoTaskExtension::class.java)?.apply {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}

tasks.register<org.gradle.testing.jacoco.tasks.JacocoReport>("jacocoTestDebugUnitTestReport") {
    dependsOn("testDebugUnitTest")
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
    val excludes = listOf(
        "**/R.class",
        "**/R$*.class",
        "**/BuildConfig.*",
        "**/Manifest*.*",
        "**/*Test*.*",
        "android/**/*.*",
        "**/*_Impl*.*",
        "**/*_Factory*.*",
        "**/ComposableSingletons*.*",
    )
    classDirectories.setFrom(
        files(
            fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) { exclude(excludes) },
            fileTree(layout.buildDirectory.dir("intermediates/javac/debug/classes")) { exclude(excludes) },
        )
    )
    sourceDirectories.setFrom(files("$projectDir/src/main/java"))
    executionData.setFrom(
        fileTree(layout.buildDirectory) {
            include(
                "outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec",
                "jacoco/testDebugUnitTest.exec",
            )
        }
    )
}


dependencies {
    // JNA runtime for the generated UniFFI Kotlin bindings
    // (com.wherevercode.bindings loads libwc_bindings.so through JNA).
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    // 监督卡：Compose BOM 统一版本；仅 ui/ui-graphics/
    // foundation/material3 四件，不引 activity-compose（宿主接线另行处理）。
    implementation(platform("androidx.compose:compose-bom:2024.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    // SIWC OAuth: Custom Tabs opens the ChatGPT sign-in page in the
    // user's browser for the SIWC authorization flow. No other new deps:
    // token storage reuses security-crypto, HTTP reuses HttpsURLConnection.
    implementation("androidx.browser:browser:1.8.0")
    // 网关探针 WebView 代理：ProxyController（365 真机缺此依赖恒 ClassNotFound）。
    implementation("androidx.webkit:webkit:1.9.0")
    // Brain Engine + core: coroutines for the engine's Flow-based
    // chat loop, Room for the task store (kapt, see below), security-crypto
    // for Keystore-backed EncryptedSharedPreferences (brain keys).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // ChatViewModel survives Activity recreation (theme switch /
    // rotation) so an in-flight engine turn and its transcript are not lost.
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.5.1")
    implementation("androidx.lifecycle:lifecycle-livedata-core:2.5.1")
    // “+”菜单附件拷贝用 lifecycleScope（Activity 销毁时自动取消；
    // lifecycleScope 在 lifecycle-runtime-ktx 里）。
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.5.1")
    implementation("androidx.room:room-runtime:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // SSH 一键装 Hand：mwiede JSch 0.2.21（JSch 0.1.55 的
    // 维护分支，支持 curve25519/chacha20/rsa-sha2；POM 无运行时依赖、
    // 自包含，不带 BouncyCastle）。只用于安装流程，密码/私钥只放内存。
    implementation("com.github.mwiede:jsch:0.2.21")
    // 扫码配对：ZXing core 二维码解码（Camera2 取帧，本模块只用 core）。
    implementation("com.google.zxing:core:3.5.3")
    // OCR 文字定位：ML Kit 中文文本识别（设备端，模型随包）。
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // NOTE: no BouncyCastle dependency. DeviceKeys uses a pure-Kotlin
    // RFC 7748 X25519 ladder instead (minSdk 26; JCA "XDH" needs API 31+),
    // so the crypto works identically in JVM unit tests and on the phone.
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.2.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    testImplementation("org.robolectric:robolectric:4.11.1")
    // 监督页整页滚动 Compose UI 回归（Robolectric 下跑）。
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // Real org.json for unit tests: the android.jar on the unit-test
    // classpath only has stubs that throw RuntimeException ("Stub!").
    // testImplementation only — the APK keeps using the framework copy.
    testImplementation("org.json:json:20240303")
    // Real JS execution for WebSeat extract behaviour fixtures
    // (332 P1-2): Rhino runs the generated script against a DOM
    // tree in JVM unit tests. testImplementation only.
    testImplementation("org.mozilla:rhino:1.8.1")
}
// Generated seat scripts avoid for-of (Rhino fixture compat).

// Heartbeat keepalive: independent 15s seat heartbeat; Android foreground
// service holds a partial wake lock while on duty, released on stop.
