# Keep Android entrypoints referenced from AndroidManifest.xml
-keep class com.geminispace.pioverlay.ui.MainActivity { *; }
-keep class com.geminispace.pioverlay.service.PiOverlayService { *; }
-keep class com.geminispace.pioverlay.service.GeminiFocusAccessibilityService { *; }

# Keep Shizuku UserService and AIDL classes
-keep class com.geminispace.pioverlay.shizuku.ShizukuShellService { *; }
-keep class com.geminispace.pioverlay.shizuku.IShellUserService** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
