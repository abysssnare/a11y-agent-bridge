# 服务类由系统按 Manifest 反射实例化，必须保留。
-keep class dev.a11y.bridge.BridgeService { *; }

# 数据模型若被宿主通过反射 / JSON 桥接读取，保留字段名。
-keep class dev.a11y.bridge.model.** { *; }
-keep class dev.a11y.bridge.agent.** { *; }

# ROM 探测走 getprop 字符串，避免被误优化。
-keepnames class dev.a11y.bridge.compat.Rom

# Kotlin 协程与 kotlinx 的常规保留由各库自带规则提供，此处不重复。
-dontwarn kotlinx.coroutines.**
