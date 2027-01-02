-repackageclasses ''
-allowaccessmodification
-renamesourcefileattribute S
-keepattributes SourceFile,LineNumberTable

-keepclasseswithmembernames,includedescriptorclasses class * {
  native <methods>;
}

-keepclassmembers class * implements android.os.Parcelable {
  public static final ** CREATOR;
}

-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
  @androidx.annotation.Keep *;
}

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
  public static void checkNotNullParameter(java.lang.Object, java.lang.String);
  public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
  public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
  public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
  public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
  public static void checkFieldIsNotNull(java.lang.Object, java.lang.String);
}

-assumenosideeffects class dev.deepu.fast.core.wire.KeyTable {
  protected void skip(java.lang.String[]);
}

-assumenosideeffects class android.util.Log {
  public static int v(...);
  public static int d(...);
  public static boolean isLoggable(java.lang.String, int);
}

-assumevalues class androidx.emoji2.text.EmojiCompat {
  public static boolean isConfigured() return false;
}

-assumevalues class okhttp3.internal.platform.Platform$Companion {
  public boolean isAndroid() return true;
}

-assumevalues class okhttp3.internal.platform.Android10Platform$Companion {
  public boolean isSupported() return true;
}

-assumevalues class okhttp3.internal.platform.AndroidPlatform$Companion {
  public boolean isSupported() return false;
}

-assumevalues class okhttp3.internal.platform.ConscryptPlatform$Companion {
  public boolean isSupported() return false;
}

-assumevalues class okhttp3.internal.platform.BouncyCastlePlatform$Companion {
  public boolean isSupported() return false;
}

-assumevalues class okhttp3.internal.platform.OpenJSSEPlatform$Companion {
  public boolean isSupported() return false;
}

-assumevalues class okhttp3.internal.platform.android.ConscryptSocketAdapter$Companion {
  public boolean isSupported() return false;
}

-assumevalues class okhttp3.internal.platform.android.BouncyCastleSocketAdapter$Companion {
  public boolean isSupported() return false;
}

-assumevalues class kotlinx.coroutines.DebugKt {
  static boolean getDEBUG() return false;
  static boolean getASSERTIONS_ENABLED() return false;
  static boolean getRECOVER_STACK_TRACES() return false;
}

-dontnote kotlinx.serialization.**
-dontwarn kotlinx.serialization.internal.ClassValueReferences
-dontwarn androidx.lifecycle.ProcessLifecycleInitializer
-dontwarn androidx.window.extensions.**
-dontnote androidx.**
-dontnote java.lang.invoke.**
