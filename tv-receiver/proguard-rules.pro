# ProjCast R8 / ProGuard Rules
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class com.projcast.tv.diag.** { *; }
-keep class com.projcast.tv.player.** { *; }
-keep class com.projcast.tv.media.** { *; }

# NewPipeExtractor / Rhino
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**

-dontwarn io.ktor.**
-dontwarn kotlinx.atomicfu.**
