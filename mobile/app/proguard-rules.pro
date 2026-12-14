# App models, network, storage, and UI classes
-keep class com.aniliberty.tracker.** { *; }

# Keep generic signatures, inner classes, and annotations for reflection/serialization
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# WebView JS bridge
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Yandex Mobile Ads SDK (and transitive Yandex components)
-keep class com.yandex.mobile.ads.** { *; }
-dontwarn com.yandex.mobile.ads.**
-keep class com.yandex.div.** { *; }
-dontwarn com.yandex.div.**
-keep class com.yandex.varioqub.** { *; }
-dontwarn com.yandex.varioqub.**
-keep class com.yandex.metrica.** { *; }
-dontwarn com.yandex.metrica.**
-keep class io.appmetrica.analytics.** { *; }
-dontwarn io.appmetrica.analytics.**

# Gson / Kotlinx Serialization models
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class * {
    @kotlinx.serialization.** <fields>;
    @kotlinx.serialization.** <methods>;
}
-dontwarn com.google.gson.**
-dontwarn kotlinx.serialization.**

# OkHttp / Okio / Kotlin / Coroutines / Google Play Services Ads Identifier
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keep class com.google.android.gms.ads.identifier.** { *; }
-dontwarn com.google.android.gms.**
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**
