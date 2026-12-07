package com.ditchoom.socket.mainthread

import com.ditchoom.socket.useAsyncChannels
import com.ditchoom.socket.useNioBlocking

/**
 * The JVM TCP client implementations `ClientSocket.allocate` chooses between. Each scenario runs
 * once per implementation, as its own test class, so each gets the fresh JVM a first use needs.
 */
enum class JvmClientImplementation(
    private val async: Boolean,
    private val blocking: Boolean,
    /** `-Dsocket.jvm.tcp`: "loop" or "nio2" chooses the transport whatever the two flags say; empty lets the flags choose. */
    private val transport: String = "",
) {
    AsyncChannel(async = true, blocking = false, transport = "nio2"),
    NioSelector(async = false, blocking = false),
    NioBlocking(async = false, blocking = true),
    OwnedLoop(async = false, blocking = false, transport = "loop"),
    ;

    fun <T> selected(block: () -> T): T {
        useAsyncChannels = async
        useNioBlocking = blocking
        val saved = System.getProperty("socket.jvm.tcp")
        if (transport.isEmpty()) System.clearProperty("socket.jvm.tcp") else System.setProperty("socket.jvm.tcp", transport)
        return try {
            block()
        } finally {
            useAsyncChannels = true
            useNioBlocking = false
            if (saved == null) System.clearProperty("socket.jvm.tcp") else System.setProperty("socket.jvm.tcp", saved)
        }
    }
}
