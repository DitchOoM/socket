# Consumer R8/ProGuard rules for com.ditchoom:udp-natives, applied to every Android app that minifies with this
# library (packaged into the AAR as proguard.txt).
#
# libditchoom_qnet.so binds JniQnet's natives in JNI_OnLoad with RegisterNatives, by the class's name and each method's name
# and descriptor. Renaming the class or a native method, or changing a native's signature, fails the load with a typed
# QnetLoadRefusal.MissingSymbol (or turns JNI_OnLoad off). AGP's proguard-android-optimize.txt keeps native method names
# today, but an app is free not to use that file; these rules make the library correct on its own.
-keep,includedescriptorclasses class com.ditchoom.udp.natives.JniQnet {
    native <methods>;
}
