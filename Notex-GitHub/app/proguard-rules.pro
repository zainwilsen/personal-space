# SQLCipher ProGuard rules
-keep class net.zetetic.database.** { *; }
-keep class net.zetetic.database.sqlcipher.** { *; }

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class app.notex.vault.**$$serializer { *; }
-keepclassmembers class app.notex.vault.** { *** Companion; }
-keepclasseswithmembers class app.notex.vault.** { kotlinx.serialization.KSerializer serializer(...); }

# BouncyCastle
-dontwarn org.bouncycastle.**
# Argon2 and HKDF are called directly. R8 follows those references.

# Room entities + domain models (reflective construction)
-keep class app.notex.vault.data.local.entity.** { *; }
-keep class app.notex.vault.domain.model.** { *; }
-keepclassmembers class * extends androidx.room.RoomDatabase { <init>(); }
-keepclassmembers @androidx.room.Entity class * { *; }

# Compose runtime keeps its own rules; keep enums used by serialization
-keepclassmembers enum app.notex.vault.** { *; }

# WorkManager workers instantiated by name
-keep class app.notex.vault.data.sync.**Worker { *; }
