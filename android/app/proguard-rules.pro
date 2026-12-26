# Keep NativeLicenseGuard JNI bridge & all native methods intact under R8
-keep class com.phuc.kinox.license.NativeLicenseGuard {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep PackageManager / Signature classes accessed from JNI
-keep class android.content.pm.PackageManager { *; }
-keep class android.content.pm.PackageInfo { *; }
-keep class android.content.pm.SigningInfo { *; }
-keep class android.content.pm.Signature { *; }

# Keep WebView @JavascriptInterface bridge methods for Sniffer/Theater
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface

# Keep Gson serialized models
-keep class com.phuc.kinox.SavedTab { *; }
-keep class com.phuc.kinox.SessionStore$Payload { *; }
-keep class com.phuc.kinox.WatchHistoryItem { *; }
-keep class com.phuc.kinox.SpeedDialItem { *; }
-keep class com.phuc.kinox.DownloadItem { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod

# BlurView / Media3 optional references
-dontwarn eightbitlab.com.blurview.**
-dontwarn androidx.media3.**

# Release-only privacy hardening (this file is referenced only under release).
# Do not keep or invoke Android logging APIs in the optimized APK.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
    public static int println(...);
}
-assumevalues class android.util.Log {
    public static boolean isLoggable(...) return false;
}
-assumenosideeffects class java.lang.Throwable {
    public void printStackTrace();
    public void printStackTrace(java.io.PrintStream);
    public void printStackTrace(java.io.PrintWriter);
}
