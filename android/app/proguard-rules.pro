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
