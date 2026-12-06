# CoverSpeech and WakeEars find their factories by name, and sherpa-onnx's native code reads its Kotlin classes by name.
-keep class com.rakazo.notifications.cover.npu.NpuSpeechFactory { <init>(); }
-keep class com.rakazo.notifications.wake.npu.SherpaWakeEarsFactory { <init>(); }
-keep class com.k2fsa.sherpa.onnx.** { *; }
