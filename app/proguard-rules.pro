# kotlinx.serialization 对 @Serializable 数据类的序列化器由编译器插件生成，无需额外规则
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

# 保留本应用的数据模型（反射兜底时仍可用）
-keep class io.github.zagecn.timetable.model.** { *; }

# 整合新增：Gson 靠反射往 DTO 里填字段，R8 看不到"谁读了这些字段"会整段裁掉，
# 结果就是解析出来全是 null。DTO 一律整体保留（字段名 + 注解）。
-keep class io.github.zagecn.timetable.webimport.*Dto { *; }
-keepattributes Signature, *Annotation*

# 不打印任何敏感日志
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
    public static *** i(...);
}

# 安全加固新增（R-05 / R-06）：签名自校验与口令加密会被反射/序列化间接调用，
# 且混淆后不利于审计核对，整体保留。
-keep class io.github.zagecn.timetable.security.** { *; }
-keep class io.github.zagecn.timetable.data.PortableCrypto { *; }
