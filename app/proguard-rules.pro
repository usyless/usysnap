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
