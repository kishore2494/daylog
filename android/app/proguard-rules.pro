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
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# ---------------------------------------------------------------------------
# R8 / minification, enabled 2026-08-27 on a Play Console recommendation.
#
# Capacitor resolves plugins and their @PluginMethod entry points by REFLECTION at runtime,
# driven by annotations. R8 cannot see those call sites, so without these rules it happily
# strips or renames the plugin classes and every native feature silently disappears in
# release builds only — the worst possible failure mode.
# ---------------------------------------------------------------------------

# Capacitor core + the bridge's reflective machinery
-keep class com.getcapacitor.** { *; }
-keep @com.getcapacitor.annotation.CapacitorPlugin class * { *; }
-keepclassmembers class * extends com.getcapacitor.Plugin { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# Our own plugins, receivers and activities. Named explicitly rather than relying on the
# annotation rule alone, because the receivers are referenced only from the manifest.
-keep class io.github.kishore2494.dailypulse.** { *; }

# Community + official plugins in use
-keep class com.capacitorjs.plugins.** { *; }
-keep class com.getcapacitor.community.** { *; }

# Health Connect is reached through Kotlin reflection on record CLASSES
-keep class androidx.health.connect.client.records.** { *; }
-keep class androidx.health.connect.client.** { *; }
-dontwarn androidx.health.connect.**

# Anything exposed to JavaScript through the WebView bridge
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Kotlin metadata: HealthReader is Kotlin and its coroutine machinery is reflective
-keep class kotlin.Metadata { *; }
-keepclassmembers class **$WhenMappings { <fields>; }
-dontwarn kotlin.**
