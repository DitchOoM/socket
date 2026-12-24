# Consumer R8/ProGuard rules for com.ditchoom:socket, applied to every Android app that minifies with
# this library (packaged into the AAR as proguard.txt).
#
# com.ditchoom:buffer-android (an api dependency) ships libditchoom_buffer_jni.so, whose
# Java_com_ditchoom_buffer_JniDirectByteBufferAllocator_* symbols are bound by name. Its AAR carries this same rule in its own proguard.txt
# since 7.0.0-alpha13 (checked in that AAR); an app that does not use AGP's proguard-android-optimize.txt would otherwise have R8 rename the
# class and fail the first direct-buffer allocation with UnsatisfiedLinkError (measured by :benchmark-android with
# -PbenchDefaultProguardFile=false). The copy here is redundant with the buffer pin at alpha13 or newer and may go with the next pin
# change; scripts/AarJniRulesCheck.java (review.yaml, android-minsdk-consumer) fails the build of any AAR with a native library and no rule.
-keepclasseswithmembernames,includedescriptorclasses class com.ditchoom.buffer.** {
    native <methods>;
}
