# Sherpa-ONNX JNI bindings & native callbacks
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# ZXing Embedded views inflated/constructed via reflection or camera callbacks
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.client.android.** { *; }
-dontwarn com.google.zxing.**

# Concentus pure-Java Opus encoder
-keep class io.github.jaredmdobson.concentus.** { *; }

# Android entry points declared in AndroidManifest.xml
-keep public class dev.suanniao.MainActivity
-keep public class dev.suanniao.ScanActivity
-keep public class dev.suanniao.ShareActivity
-keep public class dev.suanniao.LinkService
-keep public class dev.suanniao.ClipProvider
-keep public class dev.suanniao.ApkProvider

# Reflection used for Xiaomi marketname property
-keepclassmembers class dev.suanniao.LinkService { *; }

# OkHttp / Okio standard rules
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
