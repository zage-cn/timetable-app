plugins {
    id("com.android.application") version "8.7.0" apply false
    // 整合后新增：WebView 容器作为独立 library 模块编译
    id("com.android.library") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
}
