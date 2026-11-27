# Keep Xposed module entry class and callbacks
-keep class com.yunx.nopopup.HookEntry { *; }

# Keep DexKit JNI entrypoints, FlatBuffers, and data models
-keep class org.luckypray.dexkit.** { *; }
-keep class com.google.flatbuffers.** { *; }
-dontwarn org.luckypray.dexkit.**
-dontwarn de.robv.android.xposed.**
