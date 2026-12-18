# 金币助手正式包混淆规则
# kotlinx.serialization：插件自带规则覆盖 @Serializable 类；这里保留伴生对象里的 serializer() 以防万一
-keepclassmembers @kotlinx.serialization.Serializable class com.autocoin.assistant.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepattributes *Annotation*, InnerClasses, Signature
# 崩溃日志里保留行号，方便定位
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
