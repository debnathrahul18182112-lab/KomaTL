# KomaTL R8 / ProGuard Release Rules
# Preserve stack trace line numbers for clean crash diagnostics
-keepattributes SourceFile,LineNumberTable
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,*Annotation*

# Preserve BuildConfig fields (VERSION_NAME, VERSION_CODE, etc.)
-keep class com.example.BuildConfig { *; }

# Keep KomaTL data models, translation models, and update checker models
-keep class com.example.data.** { *; }
-keep class com.example.translation.** { *; }
-keep class com.example.update.** { *; }

# Keep Android org.json classes
-keep class org.json.** { *; }

# Kotlin metadata & Coroutines (avoid R8 stripping dispatcher/exception handler service loaders)
-keep class kotlin.Metadata { *; }
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.debug.**
-dontwarn kotlinx.coroutines.flow.**

# Jetpack Compose runtime & UI
-keep class androidx.compose.** { *; }
-dontwarn androidx.compose.**

# junrar (.cbr / .rar extraction) — keep reflective unpack/header classes and silence optional SLF4J warnings
-keep class com.github.junrar.** { *; }
-dontwarn com.github.junrar.**
-dontwarn org.slf4j.**
-dontwarn java.nio.file.**

# ML Kit On-Device Japanese Text Recognition
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Android Credential Manager & Google Identity Services
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
-dontwarn androidx.credentials.**
-dontwarn com.google.android.libraries.identity.googleid.**
