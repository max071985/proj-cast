# ProjCast Phone Companion R8 / ProGuard Rules
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class com.projcast.phone.data.** { *; }

# Kotlinx Serialization
-keepclassmembers class com.projcast.phone.** {
    *** Companion;
}
-keepclassmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
