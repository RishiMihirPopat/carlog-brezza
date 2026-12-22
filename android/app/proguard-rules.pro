# Keep kotlinx.serialization models & generated serializers
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keep class com.carlog.model.** { *; }
-keep class com.carlog.obd.RawJsonlEntry** { *; }

# Keep Room database, entities, and DAOs
-keep class com.carlog.app.data.CarLogDatabase* { *; }
-keep class com.carlog.app.data.*Entity { *; }

# Keep WorkManager worker constructor invoked via reflection
-keep class com.carlog.app.service.TripAnalyticsWorker { *; }
