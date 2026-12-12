# Consumer R8/ProGuard rules for com.ditchoom:quic, applied to every Android app that
# minifies with this library (packaged into the AAR as proguard.txt).
#
# JniQuicheApi's and JniNetShim's natives are bound BY NAME: libquiche_jni.so exports
# Java_com_ditchoom_quic_quiche_JniQuicheApi_n<Method>, libditchoom_qnet.so exports
# Java_com_ditchoom_quic_quiche_JniNetShim_n<Method>, and no JNI_OnLoad/RegisterNatives exists to rebind them.
# Renaming either class or any native method, or
# removing a class's static initializer path, turns the first QUIC call into an UnsatisfiedLinkError. AGP's proguard-android-optimize.txt has a
# generic "keep native method names" rule that covers this today, but an app is free not to use that
# file; these rules make the library correct on its own.
-keepclasseswithmembernames,includedescriptorclasses class com.ditchoom.quic.quiche.JniQuicheApi {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class com.ditchoom.quic.quiche.JniNetShim {
    native <methods>;
}
