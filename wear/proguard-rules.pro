# Keep class names readable in diagnostic reports (exception class names are logged).
-dontobfuscate

# kotlinx.serialization: keep generated serializers of our @Serializable classes.
-keepclassmembers @kotlinx.serialization.Serializable class io.github.kimlca.intercomunlock.** {
    *** Companion;
    *** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class io.github.kimlca.intercomunlock.**$$serializer { *; }
