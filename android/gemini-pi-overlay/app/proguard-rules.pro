# Keep Android entrypoints referenced from AndroidManifest.xml
-keep class com.geminiworkspace.pioverlay.ui.MainActivity { *; }
-keep class com.geminiworkspace.pioverlay.service.PiOverlayService { *; }
-keep class com.geminiworkspace.pioverlay.service.GeminiFocusAccessibilityService { *; }

# Keep Shizuku UserService and AIDL classes
-keep class com.geminiworkspace.pioverlay.shizuku.ShizukuShellService { *; }
-keep class com.geminiworkspace.pioverlay.shizuku.IShellUserService** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
