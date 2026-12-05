pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "TimetableApp"

// :app    —— 课表展示 / 本地加密存储 / 抓取入口（原 D 模块 + 整合层）
// :courseweb —— 教务 WebView 安全容器（原 B 模块，独立库模块，可直接复用）
include(":app")
include(":courseweb")
