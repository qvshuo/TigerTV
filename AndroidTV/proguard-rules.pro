-dontwarn org.slf4j.**
-dontwarn java.lang.invoke.MethodHandle
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep,includedescriptorclasses class art.anjing.tigertv.**$$serializer { *; }
-keepclassmembers class art.anjing.tigertv.** {
    *** Companion;
}
