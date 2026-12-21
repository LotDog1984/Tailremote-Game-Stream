# The page calls these through window.TailRemoteAndroid.
-keepclassmembers class com.tailremote.tv.GamepadBridge {
    @android.webkit.JavascriptInterface <methods>;
}
