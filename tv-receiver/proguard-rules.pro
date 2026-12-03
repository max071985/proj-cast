# ProjCast R8 / ProGuard Rules
-keepattributes Signature,InnerClasses,EnclosingMethod

# Kotlinx Serialization
-keep @kotlinx.serialization.Serializable class com.projcast.tv.** { *; }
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

# Netty (ReflectiveChannelFactory, Atomic*FieldUpdater, and handler reflection)
-keep class io.netty.** { *; }
-keep interface io.netty.** { *; }

# Ktor (ServiceLoader and server engine reflection)
-keep class io.ktor.** { *; }
-keep interface io.ktor.** { *; }

-dontwarn io.ktor.**
-dontwarn io.netty.**
-dontwarn kotlinx.atomicfu.**
-dontwarn org.slf4j.**
-dontwarn org.jsoup.**
