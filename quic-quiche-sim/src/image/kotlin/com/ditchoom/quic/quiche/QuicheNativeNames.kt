package com.ditchoom.quic.quiche

/**
 * The simulation library's file-name stems, under the name of the class `:quic`'s loaders read theirs
 * from. A test JVM that puts this class ahead of that module's runs its engine on `libquiche_sim`.
 */
object QuicheNativeNames {
    fun engine(): String = "quiche_sim"

    fun shim(): String = "quiche_sim_jni"
}
