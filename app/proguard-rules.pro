# Capacitor plugin reflection & annotations for release builds (minifyEnabled true)
-keep @com.getcapacitor.annotation.CapacitorPlugin public class * {
    @com.getcapacitor.annotation.PermissionCallback <methods>;
    @com.getcapacitor.annotation.ActivityCallback <methods>;
    @com.getcapacitor.annotation.Permission <methods>;
    @com.getcapacitor.PluginMethod public <methods>;
}
-keep public class com.vexora.ott.MainActivity { *; }
-keep public class com.vexora.ott.VexoraNativePlayerPlugin { *; }
-keep public class * extends com.getcapacitor.Plugin { *; }
-keep @interface com.getcapacitor.annotation.** { *; }
-keep @interface com.getcapacitor.PluginMethod { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep Media3 / ExoPlayer classes referenced dynamically
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
