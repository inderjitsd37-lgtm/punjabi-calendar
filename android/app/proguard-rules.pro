# Keep annotations so Android WebView can discover @JavascriptInterface methods at runtime
-keepattributes *Annotation*

# Keep JS bridge methods exposed to WebView
-keepclassmembers class com.punjabicalendar.app.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Android entry points declared in AndroidManifest.xml
-keep public class com.punjabicalendar.app.MainActivity
-keep public class com.punjabicalendar.app.ShareImageProvider
-keep public class com.punjabicalendar.app.UpdateApkProvider
-keep public class com.punjabicalendar.app.UpdateInstallReceiver
-keep public class com.punjabicalendar.app.ReminderReceiver
-keep public class com.punjabicalendar.app.TodayWidget
-keepattributes Signature
-keep class com.android.apksig.internal.asn1.Asn1* { *; }
-keep @com.android.apksig.internal.asn1.Asn1Class class * { *; }
