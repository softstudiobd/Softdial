# Keep both basic engine AARs whole: they use JNI and reflection by name.
-keep class com.softstudio.serverone.** { *; }
-keep class com.softstudio.servertwo.** { *; }
-keep class com.softstudio.servertwo.wz7k.** { *; }
-dontwarn com.softstudio.serverone.**
-dontwarn com.softstudio.servertwo.**
