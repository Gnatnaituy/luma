# Luma Android R8 规则（release 开启 minify）。

-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod

# kotlinx.serialization：保留序列化器与伴随对象查找路径。
-keepclassmembers class app.luma.android.** {
    *** Companion;
}
-keepclasseswithmembers class app.luma.android.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.luma.android.**$$serializer { *; }

# OkHttp / Okio 平台警告抑制。
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
