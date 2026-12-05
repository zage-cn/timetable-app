import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// ============================================================================
// 发布签名（审计 R-01 / R-09）
//
// 1. 发布包一律用独立的发布密钥库：根目录 keystore.properties（不进版本库）。
//    没有这个文件时，release 变体「不签名」而不是偷偷回落到 debug 密钥库 ——
//    这正是本次审计发现的问题（CN=Android Debug、仅 v2）。
// 2. v1 关闭、v2 + v3 + v4 全开：v3 提供密钥轮换能力，v4 供增量安装校验。
// 3. 证书摘要白名单（timetable.certSha256）用于运行时的签名自校验（R-05）：
//    gradle.properties 里填发布证书的 SHA-256，可逗号分隔多个（轮换期并存）。
// ============================================================================

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val hasReleaseKeystore = keystorePropsFile.exists() &&
    !keystoreProps.getProperty("storeFile").isNullOrBlank()

/** 允许的签名证书摘要（64 位十六进制），运行时会拿它和当前 APK 的证书比对 */
val expectedCertSha256: String = (providers.gradleProperty("timetable.certSha256").orNull ?: "")
    .split(',')
    .map { it.trim().replace(":", "") }
    .filter { it.matches(Regex("^[0-9a-fA-F]{64}$")) }
    .joinToString(",")

android {
    namespace = "io.github.zagecn.timetable"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.zagecn.timetable"
        // 审计 R-08：minSdk 由 24 提升到 26（Android 8.0）。
        // 24/25 上的 WebView 内核长期不更新，Safe Browsing 开关也不生效；
        // 26 起系统 WebView 可独立升级，java.time 也无需脱糖。
        minSdk = 26
        targetSdk = 35
        // 1.0.1：边到边（状态栏/手势条）留白修复，版本号同步递增，
        // 便于在「应用信息」里确认手机上装的是不是新包。
        versionCode = 2
        versionName = "1.0.1"

        // R-05：签名证书摘要白名单，由 keystore 的 SHA-256 生成：
        //   keytool -list -v -keystore release.jks | findstr SHA256
        buildConfigField("String", "EXPECTED_CERT_SHA256", "\"$expectedCertSha256\"")
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // R-09：v1 已无必要（minSdk 26 全部支持 v2+），v2/v3/v4 全开
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // R-01：release 绝不可调试（AGP 默认如此，这里显式钉死，防止有人改回）
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
            // debug 变体不签名到发布密钥库，也不参与分发：包名与正式包一致，
            // 因此必须靠「发版只出 release」+ verifyReleaseHardening 卡点来防误发（R-01）。
        }
    }

    compileOptions {
        // minSdk 26 后 java.time 已是系统 API，脱糖保留只为兼容将来降级构建
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        // R-05：需要 BuildConfig.EXPECTED_CERT_SHA256
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}")
    }
}

// ============================================================================
// 发布前卡点（R-01）：把「debuggable 必须为 false」「必须用发布密钥库」
// 变成构建失败，而不是发版检查单上的一行字。
// ============================================================================
val verifyReleaseHardening = tasks.register("verifyReleaseHardening") {
    group = "verification"
    description = "发布前卡点：合并后的清单不得可调试，且必须使用独立发布密钥库（审计 R-01/R-09）"
    dependsOn("processReleaseManifest")

    doLast {
        // 1. 密钥库
        if (!hasReleaseKeystore) {
            throw GradleException(
                "缺少 keystore.properties：发布包必须使用独立发布密钥库，不允许回落到 debug 签名（R-01）。" +
                    "请参照 keystore.properties.example 配置。"
            )
        }
        val storePath = keystoreProps.getProperty("storeFile") ?: ""
        if (storePath.contains("debug.keystore", ignoreCase = true)) {
            throw GradleException("storeFile 指向 debug 密钥库，发布包不接受（R-01）。")
        }

        // 2. 合并后的 release 清单
        val dir = layout.buildDirectory.dir("intermediates/merged_manifests/release").get().asFile
        val manifests = if (dir.exists()) {
            dir.walkTopDown().filter { it.isFile && it.name == "AndroidManifest.xml" }.toList()
        } else {
            emptyList()
        }
        if (manifests.isEmpty()) {
            logger.lifecycle("verifyReleaseHardening：未找到合并后的 release 清单，跳过清单检查")
        }
        manifests.forEach { file ->
            val text = file.readText()
            if (Regex("android:debuggable\\s*=\\s*\"true\"").containsMatchIn(text)) {
                throw GradleException("release 清单出现 android:debuggable=\"true\"（R-01）：${file.absolutePath}")
            }
        }

        // 3. 签名自校验白名单（缺失只告警：不影响出包，但 R-05 会退化为关闭）
        if (expectedCertSha256.isEmpty()) {
            logger.warn(
                "未配置 -Ptimetable.certSha256 或 gradle.properties 里的 timetable.certSha256，" +
                    "运行时签名自校验（R-05）将不可用。"
            )
        }
    }
}

tasks.matching { it.name == "assembleRelease" || it.name == "bundleRelease" }.configureEach {
    dependsOn(verifyReleaseHardening)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    // ===== 整合新增 =====
    // WebView 安全容器（原 B 模块），以 library 模块方式引入，源码不用改包名
    implementation(project(":courseweb"))
    // JS 回传 JSON 的解析（任务要求的 Gson 边界）
    implementation("com.google.code.gson:gson:2.11.0")
    // 加密：不引入第三方库 —— D 模块已用 Android Keystore + AES-256-GCM（CryptoBox），
    // 属于系统 API，符合方案 S-19 与「第三方 SDK 白名单」要求（S-33）。

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    testImplementation("junit:junit:4.13.2")
}
