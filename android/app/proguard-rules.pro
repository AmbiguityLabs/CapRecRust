# Keep the JNI bridge object and its exact native method names for Rust linkage.
-keep class com.ezviz.recorder.RecorderBridge {
    *;
}
-keepattributes *Annotation*
