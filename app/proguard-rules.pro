# BubbleReader ProGuard / R8 rules

# TensorFlow Lite
-keep class org.tensorflow.lite.** { *; }
-keep class org.tensorflow.lite.gpu.** { *; }
-keep class org.tensorflow.lite.support.** { *; }

# libarchive JNI
-keep class me.zhanghai.android.libarchive.** { *; }

# Junrar
-keep class com.github.junrar.** { *; }

# Room entities
-keep class com.bubblereader.data.db.** { *; }
