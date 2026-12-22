package com.ditchoom.tcp.natives

/** The multi-release tier of [TcpNatTier]: the FFM binding, where the runtime reads `META-INF/versions/21`. */
internal object TcpNatTier {
    @Suppress("UNUSED_PARAMETER")
    fun best(jni: JniTcpNat): TcpNat = FfmTcpNat
}
