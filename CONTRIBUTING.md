# 参与贡献

欢迎 Issue、PR 和"这就是我学校教务系统的页面结构"这类情报。提之前请先看一眼下面几条，能省掉不少来回。

## 开发环境

- JDK 17
- Android Studio Ladybug 及以上，或命令行 + Android SDK 35
- Gradle 8.9（仓库自带 wrapper，不要改成本机 Gradle）

```bash
./gradlew :app:testDebugUnitTest    # 先跑通单测
./gradlew :app:assembleDebug        # 再编译
```

## 提交 Issue

- **Bug**：用 Bug 模板，写清机型、Android 版本、应用版本、复现步骤；涉及导入的请说明教务系统大致形态（不必给真实地址和账号）。
- **功能建议**：用 Feature 模板，先说清使用场景，再谈实现。
- **安全漏洞**：不要开公开 Issue，见 [SECURITY.md](SECURITY.md)。

## 提交 PR

1. Fork 后从 `main` 切分支，命名 `feat/xxx`、`fix/xxx`、`docs/xxx`；
2. 提交信息用中文或英文都行，但要说清"改了什么、为什么"；
3. **必须**保持 `./gradlew :app:testDebugUnitTest` 通过；动了 `model/` 里的逻辑请补单测；
4. 代码风格跟随现有代码：Kotlin 官方风格、4 空格缩进、中文注释解释"为什么"而不是"是什么"。

## 硬性约束（会被打回的点）

- **不新增权限**。目前只有 `INTERNET`，任何新增权限都需要在 Issue 里先讨论并说明不可替代的理由。
- **不引入第三方 SDK**（统计、广告、崩溃上报、网络库一律不要）。项目卖点之一是零依赖，加之前请先开 Issue。
- **任何从外部进来的数据必须先过 `ScheduleValidator`** 才允许落库，不允许绕过校验直接写存储。
- **不提交以下文件**：`keystore.properties`、`*.jks` / `*.keystore`、`local.properties`、`build/`、`.gradle/`、APK / AAB / zip 等产物。`.gitignore` 已覆盖，仍请提交前 `git status` 自查。
- **不要在代码或文档里写真实学校域名、学号、姓名、密钥指纹**，示例请用 `jw.example.edu.cn` 这类占位。

## 关于教务系统适配

不同学校的教务页面结构差异很大。如果你想让自己学校的抓取逻辑进主线：

1. 先开 Issue 说明系统厂商（正方 / 强智 / 综合教务 / 其他）与页面形态；
2. 适配代码放在 `courseweb/src/main/assets/courseweb/` 下的 extractor，不要写死域名；
3. 附一段脱敏后的 HTML 片段作为测试依据，不要附账号密码。

## 许可证

提交 PR 即表示你同意以 [Apache-2.0](LICENSE) 授权你的贡献。
