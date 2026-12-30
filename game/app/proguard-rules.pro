# Keep R8 focused on removing unreachable code. Avoid bytecode transformations
# and name obfuscation while this build is being compatibility-tested.
-dontoptimize
-dontobfuscate

# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Preserve source file and line numbers for readable release crash stack traces
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep all Tesselate app and core classes
-keep class com.nitrous.tessellate.** { *; }

# Keep Karmi/Serialization/LuaJ
-keep class com.nitrous.tessellate.karmi.** { *; }
-keep class org.luaj.** { *; }
-dontwarn javax.script.**
-dontwarn org.apache.bcel.**
-keep class kotlinx.serialization.** { *; }

# Keep Karmi @JsonClass models, KSP-generated JsonAdapters, and serialized enums
-keep @com.nitrous.tessellate.karmi.JsonClass class * { *; }
-keep class **JsonAdapter { *; }
-keepclasseswithmembers class * {
    @com.nitrous.tessellate.karmi.* <fields>;
}
-keepclassmembers enum com.nitrous.tessellate.world.** {
    **[] $VALUES;
    public *;
}

# Keep lz4-java runtime implementations loaded via Class.forName in LZ4Factory.fastestInstance()
-keep class net.jpountz.lz4.** { *; }
-keep class net.jpountz.util.** { *; }
-dontwarn net.jpountz.**
-dontwarn sun.misc.Unsafe
