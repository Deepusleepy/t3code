# Hermes registers JNI natives (Intl) by class name from JNI_OnLoad.
-keep class com.facebook.hermes.** { *; }
-keep class com.facebook.jni.** { *; }
-keep class t3.perf.compose.HermesSpike { native <methods>; *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
