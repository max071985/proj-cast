# ProjCast Phone Companion R8 / ProGuard Rules
-keepattributes Signature,InnerClasses,EnclosingMethod

# Kotlinx Serialization
-keep @kotlinx.serialization.Serializable class com.projcast.phone.** { *; }
-keepclassmembers class com.projcast.phone.** {
    *** Companion;
}
-keepclassmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
