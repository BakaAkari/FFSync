# R8 optimization & keep rules for Fuji Link (Jetpack Compose + ViewBinding + Media3 + Security-Crypto).
# AndroidX Compose, Lifecycle, Coroutines, ExifInterface, Security-Crypto/Tink, and Media3
# ship their own consumer R8/ProGuard rules inside their AARs, and AAPT2 auto-keeps
# all Manifest-declared components and XML-referenced views.

# Preserve readable stack traces for field debugging on camera hardware.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve Kotlin annotations used by Compose compiler / runtime.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

# Belt-and-suspenders keeps for Android entrypoints, services, and receivers.
-keep class pl.mwgo.ffsync.ShutterActivity { *; }
-keep class pl.mwgo.ffsync.CameraActivity { *; }
-keep class pl.mwgo.ffsync.PhotoViewerActivity { *; }
-keep class pl.mwgo.ffsync.TrashActivity { *; }
-keep class pl.mwgo.ffsync.VideoPlayerActivity { *; }
-keep class pl.mwgo.ffsync.PhotoEditorActivity { *; }
-keep class pl.mwgo.ffsync.CameraLinkService { *; }
-keep class pl.mwgo.ffsync.CameraTransferService { *; }
-keep class pl.mwgo.ffsync.CameraPresenceService { *; }
-keep class pl.mwgo.ffsync.FujifilmCameraReceiver { *; }
-keep class pl.mwgo.ffsync.BootReceiver { *; }

# Keep custom views inflated from XML in PhotoViewerActivity & PhotoEditorActivity.
-keep class pl.mwgo.ffsync.ZoomImageView { *; }
-keep class pl.mwgo.ffsync.CropView { *; }
-keep class pl.mwgo.ffsync.AngleRuler { *; }
-keep class pl.mwgo.ffsync.HistogramView { *; }
-keep class pl.mwgo.ffsync.SquareImageView { *; }
-keep class pl.mwgo.ffsync.SyncLineView { *; }

# Keep Tink protobuf message subclasses used by EncryptedSharedPreferences.
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}
-dontwarn com.google.crypto.tink.**
-dontwarn androidx.media3.**
