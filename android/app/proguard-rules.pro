# SuperVPN Android release rules
# Rust JNI uses conventional exported symbol names. libbox callbacks are
# invoked by gomobile, including methods with no call sites in Kotlin.
-keep class app.supervpn.android.data.NativeState { *; }
-keep class go.** { *; }
-keep class io.nekohasekai.** { *; }
-keepclassmembers class * implements io.nekohasekai.libbox.** { public *; }
