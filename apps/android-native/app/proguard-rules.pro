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

-assumevalues class kotlinx.coroutines.DebugKt {
  static boolean getDEBUG() return false;
  static boolean getASSERTIONS_ENABLED() return false;
  static boolean getRECOVER_STACK_TRACES() return false;
}

-dontnote kotlinx.serialization.**
-dontwarn kotlinx.serialization.internal.ClassValueReferences
