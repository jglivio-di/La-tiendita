# La Tiendita — ProGuard / R8 Rules
-keep class com.thehub.reader.model.** { *; }

# TensorFlow Lite
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# ML Kit Text Recognition
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Archive extractors (junrar, unrar5j, commons-compress, xz)
-keep class com.github.junrar.** { *; }
-keep class be.stef.rar.** { *; }
-dontwarn com.github.junrar.**
-dontwarn be.stef.rar.**
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn javax.naming.**
-dontwarn java.awt.**
