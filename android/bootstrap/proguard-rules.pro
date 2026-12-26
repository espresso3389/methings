-dontobfuscate
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
# apksig reads these through annotations at run time.
-keep class com.android.apksig.internal.asn1.** { *; }
-keep class com.android.apksig.internal.pkcs7.** { *; }
-keep class com.android.apksig.internal.x509.** { *; }
# Called from native code.
-keep class io.github.muntashirakon.** { *; }
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-dontwarn io.github.muntashirakon.**
