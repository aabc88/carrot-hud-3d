# CarrotHUD 3D ProGuard / R8 rules
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class com.carrothud.app.data.model.** { *; }
