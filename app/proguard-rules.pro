# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class uk.usyless.usysnap.data.**$$serializer { *; }
-keepclassmembers class uk.usyless.usysnap.data.** {
    *** Companion;
}
-keepclasseswithmembers class uk.usyless.usysnap.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class uk.usyless.usysnap.ai.**$$serializer { *; }
-keepclassmembers class uk.usyless.usysnap.ai.** {
    *** Companion;
}
-keepclasseswithmembers class uk.usyless.usysnap.ai.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep LiteRT-LM JNI bindings and callbacks
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
-dontwarn com.google.ai.edge.litert.**
