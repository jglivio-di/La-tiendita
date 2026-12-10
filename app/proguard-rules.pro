# La Tiendita — ProGuard / R8 Rules
-keep class com.thehub.reader.model.** { *; }

# TensorFlow Lite
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# ML Kit Text Recognition
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Archive extractors (junrar, 7-Zip-JBinding, commons-compress, xz)
-keep class com.github.junrar.** { *; }
-keep class net.sf.sevenzipjbinding.** { *; }
-dontwarn com.github.junrar.**
-dontwarn net.sf.sevenzipjbinding.**
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn javax.naming.**
-dontwarn java.awt.**

# --- v6.3: release con R8 ---
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn org.slf4j.**
-dontwarn org.apache.commons.vfs2.**
-dontwarn org.apache.commons.logging.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.**
-dontwarn org.objectweb.asm.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**
