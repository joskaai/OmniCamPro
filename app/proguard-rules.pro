# JNI: preservar las clases y métodos nativos (firmas exactas).
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.omnicam.pro.native.NativeEngine { *; }
-keep class com.omnicam.pro.native.NativeEngine$NativeBurstMetrics { *; }
# TFLite / LiteRT
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
