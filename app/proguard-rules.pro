# Proguard / R8 rules for CompareKit (only used when the "optimize" option is on)

# Jetpack Compose & Kotlin
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @androidx.compose.runtime.Composable *;
}

# Keep app code readable in crash reports and safe from reflection surprises.
# The big savings come from shrinking the libraries (material-icons-extended, compose, ...).
-keep class com.example.** { *; }
-keepclassmembers enum * { *; }

# Readable stack traces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
