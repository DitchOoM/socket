package com.ditchoom.socket.quic

/**
 * The file-name stems of the quiche natives this build binds: `lib<engine>` is the engine's shared library and
 * `lib<shim>` its JNI shim. Windows ships the shim alone, as `<shim>.dll`.
 */
internal object QuicheNativeNames {
    fun engine(): String = "quiche"

    fun shim(): String = "quiche_jni"
}
