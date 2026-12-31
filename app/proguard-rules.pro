# SQLCipher native JNI bridge rules are shipped directly by sqlcipher-android-4.10.0 consumer proguard.txt.

# Room generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.getajob.tracker.**$$serializer { *; }
-keepclassmembers class com.getajob.tracker.** {
    *** Companion;
}
-keepclasseswithmembers class com.getajob.tracker.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Tink shaded protobuf consumer rules (GeneratedMessageLite fields) are shipped directly by tink-android.
# Avoid broad `-keep class com.google.crypto.tink.proto.** { *; }` so R8 can strip unused Tink key types.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# WorkManager Workers & BroadcastReceivers
-keep class com.getajob.tracker.worker.** extends androidx.work.ListenableWorker { *; }
-keep class com.getajob.tracker.worker.** extends android.content.BroadcastReceiver { *; }

# Play Services Auth / Identity consumer rules are shipped by play-services-auth-22.0.0.

# Play Services ML Kit Text Recognition & Dynamic Module Install (critical for release OCR!)
-keep class com.google.mlkit.common.** { *; }
-keep class com.google.mlkit.vision.common.** { *; }
-keep class com.google.mlkit.vision.text.** { *; }
-keep class com.google.mlkit.vision.text.latin.** { *; }
-keep class com.google.mlkit.vision.text.internal.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_common.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text_common.** { *; }
-keep class com.google.android.gms.internal.mlkit_common.** { *; }
-keep class com.google.android.gms.common.moduleinstall.** { *; }
-keep class com.google.android.gms.vision.** { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar { *; }
-keep class * extends com.google.mlkit.common.sdkinternal.MlKitContext { *; }
# Tesseract4Android native JNI bridge (optional on-demand Bengali OCR)
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }

# WebView @JavascriptInterface bridge for capturing Teletalk html2pdf Blob output
-keepclassmembers class com.getajob.tracker.ui.util.HtmlToPdfRenderer$PdfBridge {
    @android.webkit.JavascriptInterface <methods>;
}

-dontwarn com.google.mlkit.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
