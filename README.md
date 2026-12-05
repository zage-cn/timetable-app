# 课表夹 · TimetableApp

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![minSdk](https://img.shields.io/badge/minSdk-26-brightgreen.svg)](#自己编译)
[![CI](https://github.com/zage-cn/timetable-app/actions/workflows/android.yml/badge.svg)](https://github.com/zage-cn/timetable-app/actions/workflows/android.yml)

把课表留在自己手机里的 Android 课表 App。没有账号、没有服务器、没有统计 SDK，课表用系统 Keystore 加密后只存在本机。

---

## 功能

- **星期 × 节次网格**：跨节次的课合并成一个色块，横向可滚动，自适应高度。
- **周次视图**：按开学日自动换算"现在是第几周"，可在「全部 / 单周 / 双周」之间切换——单双周是固定布局视图，不是翻页。
- **手动增删改**：点课程改、长按删；同一时间排了两门课会给出冲突提示。
- **从教务系统导入**：内置受限 WebView，由你自己录入学校教务地址，抓取页面上的课表结构化导入；首次访问会展示证书信息供确认，指纹变化时告警。
- **导入导出 JSON**：导出默认脱敏，走 MediaStore / SAF，不需要存储权限。
- **一键清空**：删得干净，且可验证。

## 下载

到 [Releases](https://github.com/zage-cn/timetable-app/releases/latest) 下载最新 APK。安装前建议核对两件事：

1. 发布页给出的 APK `SHA-256` 与你本地算出来的一致；
2. 发布页给出的签名证书 SHA-256 与 `apksigner verify --print-certs` 输出一致。

官方包只由作者密钥签名；第三方重新打包的版本无法覆盖安装，也不代表本项目。

## 隐私

一句话：**你的课表不会被上传到任何地方。**

- 全应用只声明 `INTERNET` 一个权限，用途仅限 WebView 打开你自己录入的教务系统页面；
- 没有第三方 SDK、广告、统计埋点，App 自身不向任何服务器发请求；
- 课表、学期配置、UI 偏好加密后存放在应用私有目录，密钥由 Android Keystore 托管、不可导出；
- 导出的 JSON 默认脱敏，文件去向由你在系统文件选择器里决定。

完整说明见 [PRIVACY.md](PRIVACY.md)。

## 自己编译

环境：JDK 17、Android Studio Ladybug 及以上（或命令行 + Android SDK 35）、Gradle 8.9（wrapper 已随仓库提供）。

```bash
git clone https://github.com/zage-cn/timetable-app.git
cd timetable-app

./gradlew :app:assembleDebug        # 调试包
./gradlew :app:testDebugUnitTest    # 纯 JVM 单测：周次解析、校验、冲突、过滤、周次换算
```

`compileSdk 35 / targetSdk 35 / minSdk 26`，Kotlin 2.0、AGP 8.7、ViewBinding、kotlinx.serialization。

**打发布包**需要自己生成密钥库：

```bash
cp keystore.properties.example keystore.properties   # 填入口令，此文件已被 .gitignore 忽略
keytool -genkeypair -v -keystore release.jks -alias timetable -keyalg RSA -keysize 4096 -validity 10000
keytool -list -v -keystore release.jks -alias timetable   # 取 SHA256，去冒号后填进 gradle.properties 的 timetable.certSha256
./gradlew :app:assembleRelease
```

没有 `keystore.properties` 时 release 变体**不签名**，不会偷偷回落到 debug 密钥。签名与加固细节见 [安全加固说明.md](安全加固说明.md)。

## 项目结构

```
app/                         课表宿主：实体 / 存储 / UI
├── model/                   纯逻辑，无 Android 依赖，可单测
├── data/                    Keystore 加密存储、导入导出、仓库层
├── ui/                      Activity / Fragment / 自定义 LayoutManager
├── security/                安装包签名自校验
└── webimport/               教务页面导入编排
courseweb/                   受限 WebView 模块：域名白名单、证书固定、JS 桥、限流
docs/                        存储与加密方案说明
```

## 设计取舍

| 取舍 | 选择 | 理由 |
| --- | --- | --- |
| 存储形态 | 单文档加密 JSON | 数据量小、要"删得干净且可验证"、零第三方依赖 |
| 加密 | Keystore AES-256-GCM | 密钥不可导出；GCM 自带完整性校验；AAD 防密文互换 |
| 网格实现 | 自定义 LayoutManager | `GridLayoutManager` 只能横向跨列，课表要纵向跨节次 |
| 单双周 | 过滤 `weeks`，不改数据 | 展示是纯函数，便于测试 |
| 导入合并 | 保留 `userEdited`，其余覆盖 | 手改的数据最贵，不能被一次重导冲掉 |
| 权限 | 只要 `INTERNET` | 导出走 MediaStore / SAF，本地读写不需要权限 |

## 已知边界

1. 一门课有多个上课时段时，编辑弹窗只改第一个时段，其余原样保留（弹窗内有提示）。
2. 节次时间表内置 12 节 / 10 节模板，逐节自定义只差一个设置页。
3. 冲突只做提示与高亮，不做自动二选一。
4. 未实现 `FLAG_SECURE`、生物识别解锁、上课提醒。

## 参与贡献

欢迎 Issue 和 PR，提交前请读 [CONTRIBUTING.md](CONTRIBUTING.md)。安全问题请走 [SECURITY.md](SECURITY.md) 里的私下报告渠道，不要开公开 Issue。

## 许可证

[Apache License 2.0](LICENSE) © 2026 zage-cn

---

## English

TimetableApp is a small, offline-first Android timetable app written in Kotlin. There is no account, no backend, and no analytics: your schedule is encrypted with an Android Keystore-managed key and stored only on the device. The only declared permission is `INTERNET`, used solely by an embedded, domain-restricted WebView that lets you import your schedule from your own school portal. Schedules can be exported to (redacted) JSON via the system file picker.

Build with JDK 17 and Android SDK 35: `./gradlew :app:assembleDebug`. Licensed under Apache-2.0.
