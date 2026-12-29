-repackageclasses 'o'
-allowaccessmodification
-renamesourcefileattribute S

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
  public static void checkNotNullParameter(java.lang.Object, java.lang.String);
  public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
  public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
  public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
  public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
  public static void checkFieldIsNotNull(java.lang.Object, java.lang.String);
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

-assumevalues class kotlinx.coroutines.DebugKt {
  static boolean getDEBUG() return false;
  static boolean getASSERTIONS_ENABLED() return false;
  static boolean getRECOVER_STACK_TRACES() return false;
}

-dontnote kotlinx.serialization.**
-dontwarn kotlinx.serialization.internal.ClassValueReferences
