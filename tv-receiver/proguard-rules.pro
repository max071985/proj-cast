# ProjCast R8 / ProGuard Rules
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class com.projcast.tv.diag.** { *; }
-keep class com.projcast.tv.player.** { *; }
-keep class com.projcast.tv.media.** { *; }
-keep class com.projcast.tv.discovery.** { *; }
-keep class com.projcast.tv.youtube.** { *; }
-keep class com.projcast.tv.service.** { *; }

# Kotlinx Serialization
-keepclassmembers class com.projcast.tv.** {
    *** Companion;
}
-keepclassmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}

# NewPipeExtractor / Rhino
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**

-dontwarn io.ktor.**
-dontwarn kotlinx.atomicfu.**
-dontwarn org.slf4j.**
-dontwarn org.jsoup.**
