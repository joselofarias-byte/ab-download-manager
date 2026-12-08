# Optimized ARM64 Release configuration for AB Download Manager Android.
# Preserves reflection, JNI, WebView JavascriptInterface, Ktor, Decompose, and serialization metadata
# while enabling R8 dead-code removal and bytecode optimization.
-dontobfuscate

# WebView JavascriptInterface bridge (ShortXLinks / DevUploads / Browser automation)
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.abdownloadmanager.android.pages.browser.** { *; }

# Browser Bridge Ktor CIO endpoints and DTOs
-keep class com.abdownloadmanager.android.integration.** { *; }
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**
-dontwarn io.netty.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**

# kotlinx.serialization generated serializers and Companion accessors
-keepattributes RuntimeVisibleAnnotations,InnerClasses,Signature
-keepclassmembers class **$$serializer {
    static <fields>;
}
-keep class **$$serializer { *; }
-keepclassmembers class * {
    public static ** Companion;
}

# Schemakt & datastores
-keep class io.github.amir1376.schemakt.** { *; }
-keep class com.abdownloadmanager.shared.storage.** { *; }
-keep class ir.amirab.downloader.downloaditem.** { *; }

# Decompose
-dontwarn com.arkivanov.decompose.**
-keep class * implements com.arkivanov.decompose.mainthread.MainThreadChecker

# OkHttp / Okio
-dontwarn okhttp3.internal.platform.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# youtubedl-android + FFmpeg JNI / Jackson binding
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keep class com.yausername.common.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.yausername.**
-dontwarn com.fasterxml.jackson.**

# CameraX / ZXing QR scanner
-keep class com.google.zxing.** { *; }
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# Koin / Coroutines / m3u8-parser
-keepclassmembers class * {
    @org.koin.core.annotation.* <fields>;
    @org.koin.core.annotation.* <methods>;
}
-dontwarn io.lindstrom.m3u8.**
-dontwarn sun.misc.Unsafe
