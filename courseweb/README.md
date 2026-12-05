# courseweb —— 教务 WebView 安全容器模块

纯本地课表 App 的「内置浏览器 + 脚本注入 + 结果回传」模块。Android Library，Kotlin，只依赖 Android Framework，
**不引入任何网络库、统计 SDK、崩溃 SDK**，模块内部没有把数据发出去的代码路径。

---

## 1. 目录结构

```
courseweb/
├── build.gradle.kts
├── consumer-rules.pro
├── src/main/
│   ├── AndroidManifest.xml                    # 只申请 INTERNET
│   ├── assets/courseweb/
│   │   ├── course_extractor.js                # 只读 DOM 采集器（ES5）
│   │   └── render_probe.js                    # 渲染就绪探针（ES5）
│   ├── res/xml/network_security_config.xml    # 全局禁明文 HTTP
│   └── java/com/local/courseweb/
│       ├── CourseWebView.kt                   # ★ 容器（对外唯一入口）
│       ├── CourseWebViewConfig.kt             # ★ 配置（换学校改这里）
│       ├── DomainWhitelist.kt                 # 域名白名单（放行唯一入口）
│       ├── SecureWebViewFactory.kt            # WebSettings 安全基线
│       ├── CourseWebViewClient.kt             # 导航拦截 / 证书 / 加载异常
│       ├── CourseChromeClient.kt              # 进度 / 掐掉 console 日志
│       ├── JsBridge.kt                        # 注入闸门 + JS→原生回传
│       ├── RenderWaiter.kt                    # 等页面渲染稳定
│       ├── ImportRateLimiter.kt               # 导入限频 60s / 10 次每日
│       ├── SessionCleaner.kt                  # 一键清 Cookie/Storage/缓存/历史
│       ├── Models.kt                          # Failure / CaptureMeta / CleanReport
│       ├── SafeLog.kt                         # 脱敏日志
│       └── demo/CourseWebViewDemoActivity.kt  # 可运行示例页
└── README.md
```

---

## 2. 接入（3 步）

**① `settings.gradle.kts`**

```kotlin
include(":app", ":courseweb")
```

**② `app/build.gradle.kts`**

```kotlin
dependencies {
    implementation(project(":courseweb"))
}
```

**③ 宿主 `AndroidManifest.xml`**（`<application>` 标签上）

```xml
<application
    android:allowBackup="false"
    android:usesCleartextTraffic="false"
    android:networkSecurityConfig="@xml/network_security_config"
    ... >
```

**④ 跑起来看效果**

模块内自带 `demo/CourseWebViewDemoActivity`，并注册了 LAUNCHER 入口（仅为演示，正式接入时删掉）。
新建一个空 `app` 模块依赖 `:courseweb` 后直接 Run，改掉 Demo 里两个 `TODO` 常量即可验证完整链路。

---

## 3. ★ 在哪里替换教务域名

只有两个地方，都在 `CourseWebViewConfig`，示例页里对应两个 `TODO`：

| 位置 | 字段 | 说明 |
| --- | --- | --- |
| `CourseWebViewConfig.entryUrl` | 入口地址 | 必须 `https://` 开头，否则 `setup()` 直接抛异常 |
| `CourseWebViewConfig.allowedHosts` | 白名单域名集合 | 教务主域 + SSO/CAS 域，缺一个就会把登录跳转拦掉 |

```kotlin
CourseWebViewConfig(
    entryUrl = "https://jw.example.edu.cn/",                       // TODO ①
    allowedHosts = setOf("jw.example.edu.cn", "sso.example.edu.cn") // TODO ②
)
```

匹配规则（`DomainWhitelist`）：

- 只放行 `https`；`http` / `file` / `content` / `intent` / 自定义 scheme 一律拒绝
- 精确匹配，或 `.rule` 后缀匹配子域 → 挡掉 `jw.example.edu.cn.evil.com`、`evil-jw.example.edu.cn`
- 统一小写 + IDN 转 ASCII + 去掉根域尾点 → 挡掉全角域名与 `example.com.`
- 带 userinfo 的 `https://jw.example.edu.cn@evil.com` 解析出的 host 是 `evil.com`，同样被拒

> 正式产品里这两个值来自用户的「入口配置」页，不要写死在代码中（方案 D1：不预置任何学校）。

---

## 4. 用法

```kotlin
val container = CourseWebView(context)
container.setup(config, callbacks)   // ① 配置
container.loadEntry()                // ② 打开教务，用户在页面里手动登录

// ③ 用户点「导入课表」（或调用 importCurrentSchedule()）
container.importCurrentSchedule()

// ④ 结果从这里出来，交给上层解析 / 校验 / 加密入库
override fun onImported(json: String, meta: CaptureMeta) { ... }

// ⑤ 退出时清登录
container.clearSession { report -> ... }

// ⑥ 页面销毁
override fun onDestroy() { container.destroy(); super.onDestroy() }
```

回调一览（`CourseWebView.Callbacks`，全部有默认空实现）：

| 回调 | 时机 |
| --- | --- |
| `onProgress(Int)` | 加载进度 |
| `onPageStarted(host)` / `onPageFinished(host)` | 主文档开始 / 结束（此时课表可能还没渲染） |
| `onRenderReady(elapsedMs)` | DOM 连续两轮快照一致，真正可以抓了 |
| `onImported(json, meta)` | **唯一数据出口** |
| `onImportEmpty()` | 当前页没有表格/栅格结构，判定不是课表页 |
| `onFailure(Failure)` | 一切异常，文案用 `failure.userMessage()` |
| `onBlockedNavigation(host, mainFrame)` | 拦截了白名单外跳转 |
| `onSessionCleared(CleanReport)` | 清会话完成，含逐项校验结果 |

---

## 5. 注入链路与 JS ↔ 原生通信

### 5.1 为什么不用 `addJavascriptInterface`

`addJavascriptInterface` 会把一个原生对象挂到 `window` 上，页面内任何脚本（包括被劫持的 CDN 脚本）
都能反射调用它。加载外部网站时这等于把原生能力交给不可信页面，方案 S-06 与 R3 明令禁止。

本模块用的是**单向拉取 + 字符串回传**：

```
原生 ──evaluateJavascript(script)──▶ 页面
原生 ◀──ValueCallback<String>（脚本 return 值的 JSON）── 页面
```

页面无法主动调用原生、拿不到任何原生对象引用；最坏情况只能返回一段字符串，
而这段字符串还要再过 **白名单闸门 → 体积上限 → JSON 校验 → 角色校验** 四道关。

### 5.2 注入的具体形态

`JsBridge.runAsset()` 把 assets 里的脚本包成 IIFE 再执行：

```js
(function(){
  var __CW_OPTS = {"maxBytes":524288};
  /* …… course_extractor.js 全文 …… */
  return __cwExtract(__CW_OPTS);
})()
```

- 不向页面 `window` 挂任何全局变量，避免与页面自身变量冲突
- 脚本 `return` 的对象会被 WebView 自动序列化成 JSON 交给回调，不需要手写 `JSON.stringify` + 反转义
- 参数通过 `__CW_OPTS` 传入，脚本不用改就能换配置

### 5.3 白名单闸门在哪

`JsBridge.runGated()` 的第一行：

```kotlin
if (!whitelist.isAllowed(webView.url)) { callback(JsOutcome.OffWhitelist); return }
```

**所有**脚本执行都走这里，包括 `injectScript()` 的自定义脚本，绕不过去。
另外 `CourseWebViewClient.onPageStarted()` 在进入非白名单页面时会
`stopLoading()` 并把 `javaScriptEnabled` 置 false，实现「仅白名单域名才允许开 JS」。

### 5.4 注入自定义脚本

```kotlin
container.injectScript("document.title") { outcome ->
    when (outcome) {
        is JsOutcome.Success -> { /* outcome.raw 是 JS 返回值的 JSON 编码 */ }
        JsOutcome.OffWhitelist -> { /* 当前页不在白名单，脚本没执行 */ }
        JsOutcome.Timeout -> { }
        else -> { }
    }
}
```

写脚本的三条硬约束：

1. **只读 DOM**：不发 XHR / fetch / WebSocket / Image 打点（S-14）
2. **不改页面**：不改 innerHTML、不填表单、不点按钮（S-15）
3. **只用 ES5**：`var` / `function` / `for`，不用箭头函数、`let/const`、`async`、可选链、模板字符串（S-16）

### 5.5 如果确实需要页面主动推送

例如课表大到要分片。推荐用 `androidx.webkit:webkit` 的
`WebViewCompat.addWebMessageListener`，它支持 `allowedOriginRules = 白名单域名`，
比 `addJavascriptInterface` 安全得多。本模块为避免多余依赖没有默认引入。

---

## 6. 「等页面渲染完成」怎么判定

`onPageFinished` 时教务课表往往还是空的（数据是 XHR 拉回来再渲染的），所以不能只等它。

`RenderWaiter` 每 300ms 执行一次 `render_probe.js`，同时满足才放行：

1. `document.readyState === 'complete'`
2. 出现课表关键节点（`table` 或 timetable / schedule 类容器）
3. 连续 2 轮 DOM 指纹（节点数 + 文本长度 + 表格数 + 栅格数）完全一致
4. 总耗时 < 15 秒；超时抛 `Failure.RenderTimeout`，提示「页面可能仍在加载」

---

## 7. 异常与拦截

| 场景 | 处理 | 用户看到 |
| --- | --- | --- |
| 跳转白名单外域名 | `shouldOverrideUrlLoading` 返回 true 拦截 | 「该链接指向 xxx，不在允许的教务域名内，已拦截」 |
| 302 跳到站外 | `onPageStarted` 里 `stopLoading()` + 关 JS | 同上 |
| TLS 证书错误 | `handler.cancel()`，**全工程无 `proceed()`** | 「该网站的安全证书有问题，已中止访问」 |
| 断网 / DNS 失败 | `onReceivedError`（仅主文档） | 「页面加载失败（错误码 X）」+ 顶部常驻可查课表提示 |
| HTTP 4xx/5xx | `onReceivedHttpError` | 「教务系统返回 HTTP X」 |
| 脚本超时 | watchdog 10s | 「页面脚本执行超时」 |
| 渲染 15s 未稳定 | `RenderWaiter` 超时 | 「页面可能仍在加载」 |
| 教师端 / 管理端 | `roleHint === 'teacher'` 直接拒绝 | 「请用学生账号打开自己的课表」 |
| 渲染进程崩溃 | `onRenderProcessGone` 返回 true，销毁重建 | 「已为你重新打开教务页面」 |

弹窗做了 3 秒去重，错误风暴不会叠一屏对话框；`showBuiltInDialogs = false` 可全部改由宿主弹。

---

## 8. 一键清会话

```kotlin
container.clearSession { report ->
    // report.cookiesVerifiedEmpty  ← 清完回读 Cookie 校验为空
    // report.webStorageCleared / cacheCleared / historyCleared / formDataCleared
    if (report.allOk) { /* 可以提示「已清除」 */ }
}
```

清的范围：Cookie（含 session cookie，清完 `flush()` 并回读校验）→ WebStorage（localStorage /
sessionStorage / IndexedDB）→ HTTP 缓存 → 历史记录 → 表单数据 → SSL 例外 → HTTP 认证缓存。

SSO 登录常把凭证放在 `app_webview` 目录的磁盘库里，API 清不到的部分用：

```kotlin
override fun onDestroy() {
    container.destroy()
    SessionCleaner.purgeWebViewDiskData(applicationContext) // ⚠️ 仅在 WebView 已 destroy 时调用
    super.onDestroy()
}
```

删除语义按方案要求分开：**清登录不动课表，删课表不动登录**。

---

## 9. 与安全规范的对应

| 条款 | 落地位置 |
| --- | --- |
| S-01 禁明文 HTTP | `network_security_config.xml` + `entryUrl` 强校验 https |
| S-02 证书错误必须 cancel | `CourseWebViewClient.onReceivedSslError()` 只有 `cancel()` |
| S-03 关闭高危能力 | `SecureWebViewFactory.apply()` 逐项显式关闭 |
| S-04 开 JS / DOM Storage | 同上，且只在白名单页面真正开启 |
| S-05 混合内容 NEVER | `mixedContentMode = MIXED_CONTENT_NEVER_ALLOW` |
| S-06 禁 addJavascriptInterface | 全工程零调用；回传只走 `evaluateJavascript` |
| S-07/S-08 导航白名单 | `shouldOverrideUrlLoading` + `onPageStarted` 双防线 |
| S-12 退出清登录 | `SessionCleaner` + `clearSession()` |
| S-14~S-17 脚本约束 | `course_extractor.js` 只读 DOM、ES5、`maxBytes` 截断 |
| S-18 脚本版本 | 输出带 `extractorVersion`，回传到 `CaptureMeta` |
| S-25/S-26/S-27 日志 | `SafeLog`（默认关 + 白名单字段 + 敏感词打码）、`onConsoleMessage` 返回 true、`setWebContentsDebuggingEnabled(debuggable && 开关)` |
| S-29 权限最小化 | Manifest 只有 INTERNET |
| S-39 导入限频 | `ImportRateLimiter`（60 秒 / 单日 10 次，SharedPreferences 持久化） |
| S-40 拒绝教师端 | `roleHint` + `refuseNonStudentRole` |

---

## 10. 已知边界（上线前要知道）

1. **跨域 iframe 抓不到**：`contentDocument` 为 null，脚本会记录 `cross_origin_frame`，
   UI 应提示「当前页面结构不支持，可手动录入」，不要静默失败。
2. **Service Worker 缓存**：WebView 没有公开 API 清除，`purgeWebViewDiskData()` 删目录是唯一彻底手段，
   必须在进程退出前调用。
3. **`blockThirdPartySubresources = true` 会让页面样式崩坏**：很多教务引用公共 CDN，
   默认 false，只在隐私要求极高时打开。
4. **UA 切换要记入来源元数据**：`userAgentOverride` 生效后，同一 URL 可能返回完全不同的 DOM，
   解析策略必须跟着变（方案 R2 / 细则 3）。
5. **`webview_flutter` 式「自动抓取」不要做**：本模块只在用户点击时执行一次，
   无后台轮询、无定时任务，这是合规底线（S-37 / S-39）。
6. **渲染进程崩溃会重建 WebView**：`onRenderProcessGone` 里会 `releaseWebView()` + `installWebView()` + `loadEntry()`，
   登录态靠 Cookie 恢复；若 Cookie 已被系统清掉，用户需要重新登录。

---

## 11. 自测清单（对应方案「上线前自检 12 项」）

- [ ] 断网 / 弱网 / 证书错误三种情况都不崩，提示文案正确
- [ ] 老内核设备（Chrome 60 级别）上注入脚本可执行（ES5）
- [ ] Release 包 `setWebContentsDebuggingEnabled` 为 false，Logcat 无 Cookie / URL / 学号
- [ ] 全工程搜 `proceed(` 无结果（SSL 只 cancel）
- [ ] 全工程搜 `addJavascriptInterface` 无结果
- [ ] 清除数据后 Cookie 回读为空、`app_webview` 目录为空
- [ ] 同一页面连续导入两次（间隔 60s），返回的表格数量一致
- [ ] 跳到站外链接被拦截并弹窗，当前页面不变
- [ ] 点「导入课表」时页面未加载完 / 未进课表页，各有正确提示
- [ ] 教师在页面里打开教师端页面，导入被拒绝
