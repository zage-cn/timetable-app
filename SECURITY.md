# 安全策略

## 支持范围

| 版本 | 是否接受安全修复 |
| --- | --- |
| 1.0.x（最新发布） | 是 |
| 更早版本 | 否，请先升级 |

## 报告漏洞

**请不要开公开 Issue。**

请使用 GitHub 的私密报告通道：[Security → Report a vulnerability](https://github.com/zage-cn/timetable-app/security/advisories/new)。这样只有维护者能看到内容，修复发布后再公开。

报告里请尽量包含：

- 受影响版本（应用内「关于」或 `versionName`）与 Android 版本、机型；
- 复现步骤，或最小化的 PoC；
- 影响判断（能读到什么、能改什么、是否需要物理接触或 root）。

我会在 72 小时内确认收到，并在修复发布后于 Release Notes 中致谢（如果你愿意署名）。

## 重点关注的问题类型

- 课表密文、Keystore 密钥使用或备份策略的缺陷；
- 导入导出环节的脱敏失效、路径穿越、任意文件写入；
- WebView 侧：域名白名单绕过、证书固定绕过、JS 桥注入、外部 Intent 把任意 URL 送进 WebView；
- 签名自校验（`timetable.certSha256`）被绕过；
- 发布包签名、`debuggable`、备份开关等构建期加固失效。

## 不在范围内

- 需要 root、解锁 Bootloader 或物理接触设备才能实施的攻击；
- 学校教务系统服务端自身的问题（请报告给学校）；
- 社会工程、钓鱼网站本身（应用已对教育域名与证书指纹做校验，但用户主动确认后仍可继续）；
- 依赖库的上游漏洞——欢迎告知，但请同时附上上游公告链接。

## 构建与发布约定

- 发布包一律用独立发布密钥库，v2/v3/v4 签名，关闭 v1；
- release 变体不签名时不会回落到 debug 密钥；
- `keystore.properties`、`*.jks`、`local.properties` 永不入库；
- 每个 Release 附带 APK 的 SHA-256 与签名证书 SHA-256，供下载者自行校验。
