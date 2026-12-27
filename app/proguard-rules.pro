-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class org.jaudiotagger.** { *; }
-keep class ai.onnxruntime.** { *; }
-keep class btm.m.auraplayer.rear.RearScreenShellService { *; }
-keep class btm.m.auraplayer.audio.usb.UsbAudioStream { *; }

# Desktop AWT/ImageIO/Swing references inside jaudiotagger unused on Android
-dontwarn java.awt.Graphics2D
-dontwarn java.awt.Image
-dontwarn java.awt.geom.AffineTransform
-dontwarn java.awt.image.BufferedImage
-dontwarn java.awt.image.ImageObserver
-dontwarn java.awt.image.RenderedImage
-dontwarn javax.imageio.ImageIO
-dontwarn javax.imageio.ImageWriter
-dontwarn javax.imageio.stream.ImageInputStream
-dontwarn javax.imageio.stream.ImageOutputStream
-dontwarn javax.swing.filechooser.FileFilter
-dontwarn sun.security.action.GetPropertyAction

# --- Aura: 汇总 R8 加固（对齐 mangahost / local-dream 的 release 优化参数）---
-repackageclasses 'a'
-allowaccessmodification
-mergeinterfacesaggressively
-overloadaggressively
-optimizationpasses 5
-keepattributes SourceFile,LineNumberTable,Exceptions,InnerClasses,EnclosingMethod,AnnotationDefault,Signature
-renamesourcefileattribute S

# materialkolor 在部分版本里缺 Platform 枚举类（上游 release 就是死在这）
-dontwarn com.materialkolor.**
-dontwarn androidx.compose.**
-dontwarn kotlinx.coroutines.**

# 反射/运行时按名查找
-keepclassmembers enum * { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep class ai.onnxruntime.** { *; }
-keep class org.jaudiotagger.** { *; }
-keep class io.github.proify.lyricon.** { *; }
-keep class btm.m.auraplayer.rear.RearScreenShellService { *; }
-keep class btm.m.auraplayer.audio.usb.UsbAudioStream { *; }
-keep class * implements android.os.Parcelable { public static final ** CREATOR; }
-keepnames class * implements java.io.Serializable
-keep class kotlin.Metadata { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn coil.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.annotation.**
