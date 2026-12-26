-keep class net.schmizz.** { *; }
-keep class com.hierynomus.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class com.termux.** { *; }
-dontwarn **
-keepattributes *Annotation*, InnerClasses, Signature
-keep,includedescriptorclasses class com.picad.netssh.**$$serializer { *; }
-keepclassmembers class com.picad.netssh.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }

# Readable crash reports without uploading mapping files: shrink but keep names and line numbers.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
