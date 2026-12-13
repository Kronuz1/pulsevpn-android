# Native JNI bridge for hev-socks5-tunnel (MUST keep exact class & method signatures)
-keep class hev.htproxy.** { *; }

# Keep all serializable models and Kotlinx Serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-keep class dev.pulsevpn.android.model.** { *; }
-keepclassmembers class dev.pulsevpn.android.model.** {
    *** Companion;
}
-keepclasseswithmembers class * {
    public static kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.pulsevpn.android.model.**$$serializer { *; }

# SnakeYAML reflection & JDK beans warnings
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**
-dontwarn java.beans.**

# ZXing QR Scanner
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.journeyapps.barcodescanner.**

# OkHttp / Okio optional TLS providers
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
