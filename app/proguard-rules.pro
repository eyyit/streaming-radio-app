# Streaming Radio R8 / ProGuard keep rules.
# Media3, AndroidX, Material, and Play Services Cast consumer rules are merged
# automatically from their AARs.

# Preserve stack trace line numbers for Play Console / local deobfuscation.
-keepattributes SourceFile,LineNumberTable

# Google Cast SDK instantiates OptionsProvider by class name from AndroidManifest.xml.
-keep class com.impostorlabs.streamingradio.phone.PhoneCastOptionsProvider { *; }
-keep class * implements com.google.android.gms.cast.framework.OptionsProvider {
    public <init>();
}

# Optional AAOS system library (useLibrary("android.car", false)).
-dontwarn android.car.**
