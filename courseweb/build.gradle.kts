// ============================================================================
// courseweb —— 课程表 App 的 WebView 安全容器（Android Library 模块）
//
// 设计约束（对应《课程表 App 产品设计方案》第七章安全规范）：
//   * 零后端：本模块不包含任何 HTTP 客户端，不具备把数据发出去的能力
//   * 零第三方 SDK：不引入统计 / 广告 / 崩溃上报（S-33 / S-34）
//   * 只用 Android Framework API，无外部依赖，构建可复现（S-35）
// ============================================================================

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.local.courseweb"

    compileSdk = 35

    defaultConfig {
        // 审计 R-08：随宿主一起提升到 minSdk 26（Android 8.0）。
        // 24/25 的 WebView 内核跟随系统更新，长期不修；26 起 Safe Browsing 与
        // 独立 WebView 更新才真正可用。
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 注意：本模块自己不做日志，日志开关在运行时按「debuggable + 配置」判断
            consumerProguardFiles("consumer-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 如果宿主工程使用 Kotlin 2.1+，把下面这段换成：
    // kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        // 审计 R-07：WebView 远程调试开关改成编译期常量，需要 BuildConfig.DEBUG
        buildConfig = true
    }
}

dependencies {
    // 刻意留空：
    // 1) 不引入 OkHttp / Retrofit —— 从依赖层面保证「解析结果不可能被上传」
    // 2) 不引入任何埋点、广告、崩溃 SDK —— 满足 S-34 与隐私清单「第三方 SDK：无」
    // 3) 只用 android.* 框架 API 与 org.json
}
