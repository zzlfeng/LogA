# Keep Gson serialized models intact when host app enables R8/ProGuard
-keep class com.loga.CrashReport { *; }
-keep class com.loga.CrashUploadState { *; }
-keep enum com.loga.CrashUploadStatus { *; }
