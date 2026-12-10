# Keep all public components referenced in AndroidManifest.xml
-keep public class com.campus.autologin.CampusApp
-keep public class com.campus.autologin.ui.MainActivity
-keep public class com.campus.autologin.ui.QuickLoginActivity
-keep public class com.campus.autologin.service.CampusGuardService
-keep public class com.campus.autologin.service.WifiAutoJobService
-keep public class com.campus.autologin.tile.CampusLoginTileService
-keep public class com.campus.autologin.widget.CampusWidgetProvider
-keep public class com.campus.autologin.receiver.BootCompletedReceiver

# Keep enum values/valueOf used by strategy serialization
-keepclassmembers enum com.campus.autologin.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve line numbers for readable stack traces in release builds
-keepattributes SourceFile,LineNumberTable
