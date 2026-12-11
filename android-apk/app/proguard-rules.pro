# Keep Android entry points and WebView JavaScriptInterface bridge
-keep public class id.sch.spensa.cbtexam.MainActivity { *; }
-keep public class id.sch.spensa.cbtexam.KioskDeviceAdminReceiver { *; }
-keepattributes JavascriptInterface
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep public class id.sch.spensa.cbtexam.MainActivity$SpensaJsBridge {
    *;
}
