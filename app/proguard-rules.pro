# MediaPipe / TensorFlow Lite はリフレクションでネイティブブリッジを叩くので保持
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-keep class org.tensorflow.lite.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn org.tensorflow.lite.**

# Kotlin coroutines
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-dontwarn kotlinx.coroutines.**

# 通常の Android 推奨保持ルール
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions
