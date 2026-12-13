package com.ditchoom.quic.quiche

/**
 * The diagnostic library's file-name stems, under the name of the class `:quic-quiche`'s loaders read theirs from. A test
 * JVM that puts this class ahead of that module's runs its engine on `libquiche_diag`, the production source built with qlog.
 */
object QuicheNativeNames {
    fun engine(): String = "quiche_diag"

    fun shim(): String = "quiche_diag_jni"
}
