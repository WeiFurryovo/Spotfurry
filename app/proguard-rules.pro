# Project-specific ProGuard rules.

# Apple MusicKit for Android is loaded through a reflection bridge so the public
# CI build can still compile without the locally downloaded SDK AARs.
-keep class com.apple.android.** { *; }
-keep interface com.apple.android.** { *; }
-dontwarn com.apple.android.**

# Preserve JNI methods and callbacks invoked by libspotfurry_librespot.so
-keep class com.weifurry.spotfurry.spotifynative.LibrespotBridge { *; }
-keep interface com.weifurry.spotfurry.spotifynative.LibrespotCallbacks { *; }
-keep class * implements com.weifurry.spotfurry.spotifynative.LibrespotCallbacks { *; }
