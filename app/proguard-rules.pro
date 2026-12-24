# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.usy.usysnap.data.**$$serializer { *; }
-keepclassmembers class dev.usy.usysnap.data.** {
    *** Companion;
}
-keepclasseswithmembers class dev.usy.usysnap.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
