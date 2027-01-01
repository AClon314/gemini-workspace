# Keep Android entrypoints referenced from AndroidManifest.xml
-keep class com.geminispace.geminitrace.ui.MainActivity { *; }
-keep class com.geminispace.geminitrace.ui.TraceDrawerActivity { *; }
-keep class com.geminispace.geminitrace.service.GeminiFocusAccessibilityService { *; }

# Keep Shizuku UserService and AIDL classes
-keep class com.geminispace.geminitrace.shizuku.ShizukuShellService { *; }
-keep class com.geminispace.geminitrace.shizuku.IShellUserService** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
