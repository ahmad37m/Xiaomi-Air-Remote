# Keep the ADB library's public API and anything it reaches reflectively.
# The library is small; keeping it whole is safer than guessing rules.
-keep class io.github.rhythmcache.adb.** { *; }
-dontwarn io.github.rhythmcache.adb.**

# Kotlin coroutines runtime metadata.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-dontwarn kotlinx.coroutines.**
