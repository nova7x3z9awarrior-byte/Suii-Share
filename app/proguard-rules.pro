# ProGuard / R8 rules for SUii Share (Release Optimization & Shrinking)

# Preserve compact stack traces for release crash diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Enable aggressive yet safe R8 optimization passes
-optimizationpasses 5

# Room Database, Entities, and DAOs
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keepclassmembers class com.example.data.local.SuiiDatabase_Impl { *; }
-dontwarn androidx.room.paging.**

# Jetpack DataStore Preferences
-keep class androidx.datastore.preferences.protobuf.** { *; }
-dontwarn androidx.datastore.**

# Kotlin Coroutines (prevent stripping of fast service loader lookup)
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**

# Coil VideoFrameDecoder & ImageLoaderFactory
-keep class coil.decode.VideoFrameDecoder$Factory { <init>(...); }
-keep class * implements coil.ImageLoaderFactory { *; }

# FileProvider & Android Components
-keep class androidx.core.content.FileProvider { *; }
-keep class com.example.service.TransferForegroundService { *; }

# CameraX / ZXing
-keep class androidx.camera.core.** { *; }
-keep class androidx.camera.camera2.** { *; }
-keep class androidx.camera.lifecycle.** { *; }
-keep class androidx.camera.view.** { *; }
-dontwarn com.google.zxing.**

# Protocol models
-keep class com.example.protocol.QrPairingPayload { *; }
-keep class com.example.protocol.TransferManifest { *; }
-keep class com.example.protocol.ManifestFileItem { *; }
-keep class com.example.protocol.TransportType { *; }
-keep class com.example.protocol.TransferDirection { *; }
-keep class com.example.protocol.TransferStatus { *; }
