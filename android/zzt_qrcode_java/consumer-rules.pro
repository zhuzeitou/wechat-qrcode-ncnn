# JNI_OnLoad looks up this exact class name. RegisterNatives binds native
# methods by their original names, and native code calls dispatchLog and
# onLogSinkDestroyed by name.
-keep class xyz.zhuzeitou.qrcode.NativeLib {
    native <methods>;
    static void dispatchLog(java.lang.Object, int, int, long, long, java.lang.String, java.lang.String);
    static void onLogSinkDestroyed(java.lang.Object, long);
}
