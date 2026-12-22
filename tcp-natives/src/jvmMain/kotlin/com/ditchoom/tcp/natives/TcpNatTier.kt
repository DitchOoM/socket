package com.ditchoom.tcp.natives

/**
 * The binding of the base classes: JNI. A jar's `META-INF/versions/21` holds a class of this same name that answers the FFM
 * binding, and a runtime that reads it (JDK 21 and later) never sees this one; so the choice is the JAR's, with no lookup by
 * name and nothing to fall back from.
 */
internal object TcpNatTier {
    fun best(jni: JniTcpNat): TcpNat = jni
}
