# ═══════════════════════════════════════════════════════════════════════════
# Mimi-AI R8 / ProGuard Rules
# ═══════════════════════════════════════════════════════════════════════════

# --- JSch (mwiede fork) + Hybrid PQC SSH ---
# JSch dynamically instantiates KEX, Cipher, MAC, Signature, KeyPair, Compression,
# and BC crypto providers via Class.forName() from string names.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
# FleetSsh.inspectCrypto reads Session.guess via reflection
-keepclassmembers class com.jcraft.jsch.Session {
    java.lang.String[] guess;
}

# --- BouncyCastle (ML-KEM-768/1024 / ML-DSA-65 / SLH-DSA / sntrup761 / Ed25519 / X25519) ---
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# --- SQLCipher for Android ---
-keep class net.zetetic.** { *; }
-dontwarn net.zetetic.**

# --- AndroidX Biometric ---
-keep class androidx.biometric.** { *; }
-dontwarn androidx.biometric.**

# --- ML Kit GenAI (Gemini Nano / AICore) ---
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# --- OkHttp / Okio ---
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.**

# --- Kotlin Coroutines ---
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# --- Room & WorkManager ---
-keep class * extends androidx.room.RoomDatabase
-keep class com.chirasu.mimiai.data.** { *; }
-keep class com.chirasu.mimiai.worker.** { *; }

# Keep helpful stack traces in release crash logs
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
