package com.ditchoom.socket

/**
 * `-Dsocket.jvm.tcp` as a test found it, put back exactly, absent included: restoring through `jvmTcpTransport`'s
 * setter would leave the property set, and a later test's flags would no longer choose its transport.
 */
internal class SavedTransportChoice {
    private val raw: String? = System.getProperty(PROPERTY)

    fun restore() {
        if (raw == null) System.clearProperty(PROPERTY) else System.setProperty(PROPERTY, raw)
    }

    private companion object {
        const val PROPERTY = "socket.jvm.tcp"
    }
}
