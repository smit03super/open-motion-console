# Unused code is removed, but names stay readable: crash reports are shared as text from the device.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# TensorFlow Lite's native code finds these classes, fields and methods by name.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
