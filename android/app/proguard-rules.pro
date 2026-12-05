# TFLite / LiteRT (JNI looks up these classes by name)
-keep class org.tensorflow.lite.** { *; }
# JNI entry points of our micro frontend
-keep class dev.frizz.tablet.wake.MicroFrontend { *; }
