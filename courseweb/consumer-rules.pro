# 本模块没有需要保留的对外 API（全部为 Kotlin 源码，宿主直接调用）。
# 保留文件是为了让 consumerProguardFiles 配置成立；如需混淆，请保留公开类名与方法名。
-keep class com.local.courseweb.** { *; }
-keep interface com.local.courseweb.** { *; }
