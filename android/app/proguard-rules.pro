# Keep kotlinx.serialization annotations and generated serializers without broad wildcard keeps
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keep class <1>$$serializer { *; }

# Keep Room database, entities, and DAOs
-keep class com.carlog.app.data.CarLogDatabase* { *; }
-keep class com.carlog.app.data.*Entity { *; }

# Keep WorkManager worker constructor invoked via reflection
-keep class com.carlog.app.service.TripAnalyticsWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep osmdroid tile providers and SQLite cache helpers
-keep class org.osmdroid.tileprovider.** { *; }
-keep class org.osmdroid.views.** { *; }
-dontwarn org.osmdroid.**

