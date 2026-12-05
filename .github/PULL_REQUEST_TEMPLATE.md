## 改了什么

<!-- 一句话说清这个 PR 解决了什么问题 -->

## 为什么这么改

<!-- 可选：设计取舍、被否掉的替代方案 -->

## 自查清单

- [ ] `./gradlew :app:testDebugUnitTest` 通过
- [ ] 改了 `model/` 下的逻辑时补了对应单测
- [ ] 没有新增权限（目前只有 `INTERNET`）
- [ ] 没有引入第三方 SDK
- [ ] 外部数据仍然经过 `ScheduleValidator` 才落库
- [ ] 没有提交 `keystore.properties` / `*.jks` / `local.properties` / 构建产物
- [ ] 代码与文档里没有真实学校域名、学号、姓名

## 关联 Issue

<!-- Closes #123 -->
