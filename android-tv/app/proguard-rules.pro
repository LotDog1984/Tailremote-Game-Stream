# The page calls these through window.TailRemoteAndroid.
-keepclassmembers class com.tailremote.tv.GamepadBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# The page calls the native player through window.TailRemoteRtc.
-keepclassmembers class com.tailremote.tv.NativeRtc {
    @android.webkit.JavascriptInterface <methods>;
}
# WebRTC is used from native code by name.
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.webrtc.**
-dontwarn org.jni_zero.**
