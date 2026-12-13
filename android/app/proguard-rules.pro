# Release builds are shrunk and optimized with R8 (smaller APK, faster start — mostly from
# dropping the unused parts of Compose's big icon set). Kept as they are, to stay on the safe side:

# The app itself (serialized models, reflection-free but cheap to keep whole).
-keep class com.omniplay.app.** { *; }

# SMB (jcifs-ng loads parts of itself by name) and the crypto it uses.
-keep class jcifs.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn jcifs.**
-dontwarn org.bouncycastle.**
-dontwarn javax.servlet.**
-dontwarn org.slf4j.**

# Torrents: the native library calls back into these classes by name.
-keep class org.libtorrent4j.** { *; }
# ffmpeg-kit calls back into its Java classes from native code.
-keep class com.antonkarpenko.ffmpegkit.** { *; }
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn org.libtorrent4j.**

# HTML parsing for search sites.
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

# kotlinx.serialization (its own rules ship with the library; these cover generated serializers).
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * { kotlinx.serialization.KSerializer serializer(...); }

# OkHttp's optional platform integrations.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# Games: the emulator front end's native code calls back into its classes.
-keep class com.swordfish.libretrodroid.** { *; }
