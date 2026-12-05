# 更新记录

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [1.0.1] - 2026-12-05

首个公开的开源版本。

### 新增
- 口令加密导出：PBKDF2-HMAC-SHA256（12 万次）+ AES-256-GCM，导出文件为 `.json.enc` 密文。
- 安装包签名自校验：编译期把证书 SHA-256 写入 `BuildConfig.EXPECTED_CERT_SHA256`，运行时比对，不一致直接退出。

### 变更
- `minSdk` 由 24 提升到 26（Android 8.0）：WebView 内核可独立升级、Safe Browsing 分支真正生效、`java.time` 与 PBKDF2 为系统 API。
- 发布签名改为 v2 + v3 + v4，关闭 v1；release 变体不再回落到 debug 密钥。

### 修复
- 修复状态栏、导航栏手势区的边到边留白。

## [1.0.0] - 2026-12-04

- 星期 × 节次课表网格，跨节次合并显示。
- 周次换算与「全部 / 单周 / 双周」视图。
- 课程增删改、冲突提示、一键清空。
- 教务系统 WebView 导入（域名白名单、证书固定、JS 桥、导入限流）。
- 课表、学期配置、界面偏好经 Keystore AES-256-GCM 加密后本地存储。
- JSON 导入导出，导出默认脱敏。
