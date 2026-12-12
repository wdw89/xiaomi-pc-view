# gomobile bindings: the Go side calls these classes through JNI
-keep class go.** { *; }
-keep class pl.lawinski.xiaomicam.core.** { *; }

# Paho v5 loads its logging implementation by class name (`JSR47Logger`); without
# these rules R8 removes it and MQTT fails with "Error locating the logging class".
-keep class org.eclipse.paho.** { *; }
-keepclassmembers class org.eclipse.paho.mqttv5.client.logging.JSR47Logger { <init>(); }
-keepclassmembers class org.eclipse.paho.mqttv5.client.logging.LoggerFactory { *; }
-dontwarn org.eclipse.paho.**
