# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# keep kotlinx serializable classes
-keep @kotlinx.serialization.Serializable class * {*;}

# keep jlatexmath
-keep class org.scilab.forge.jlatexmath.** {*;}

-dontwarn com.google.re2j.**
-dontobfuscate

# Ktor 在 Android 上引用了仅 JVM 可用的 java.lang.management 类（IntellijIdeaDebugDetector）
# Android 不包含这些类，需要告知 R8 忽略
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean

# java.beans is not available on Android; Jackson references it only on JVM
-dontwarn java.beans.ConstructorProperties
-dontwarn java.beans.Transient

# auth0/jackson: TypeReference subclasses rely on runtime generic signatures.
# R8 strips Signature/InnerClasses/EnclosingMethod by default, and its class
# merging/inlining optimizations can destroy the anonymous class hierarchy that
# TypeReference.<init> depends on via getClass().getGenericSuperclass().
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep class com.fasterxml.jackson.** { *; }
-keep class com.auth0.jwt.** { *; }

# Keep WebView @JavascriptInterface callbacks from R8 shrinking.
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Rust JNI bridges and native entrypoints across all app/module crates.
-keepclasseswithmembers,includedescriptorclasses class app.amber.** {
    native <methods>;
}

# QuickJS invokes Java callbacks over JNI by class/method name.
-keep class com.whl.quickjs.** { *; }

# WebRTC invokes org.webrtc Java classes and callbacks over JNI.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# WebRTC's libjingle_peerconnection_so.so JNI_OnLoad resolves org.jni_zero.JniZero
# by name. Without this the class is stripped, FindClass returns null and the
# call aborts inside GetStaticMethodID (SIGABRT at library load).
-keep class org.jni_zero.** { *; }
-keep @interface org.jni_zero.**
-keepclasseswithmembers class * {
    @org.jni_zero.CalledByNative <methods>;
}
-keepclasseswithmembers class * {
    @org.jni_zero.CalledByNativeForTesting <methods>;
}
-dontwarn org.jni_zero.**
