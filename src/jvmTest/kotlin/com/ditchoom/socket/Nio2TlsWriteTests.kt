package com.ditchoom.socket

import com.ditchoom.socket.nio.seat.JvmTcpTransport
import com.ditchoom.socket.nio.seat.jvmTcpTransport
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/** [JvmTlsWriteTests] over NIO2, which the base no longer reaches where the owned loop is the default. */
class Nio2TlsWriteTests : JvmTlsWriteTests() {
    private var saved = SavedTransportChoice()

    @BeforeTest
    fun pinNio2() {
        saved = SavedTransportChoice()
        jvmTcpTransport = JvmTcpTransport.Nio2
    }

    @AfterTest
    fun restoreTransport() = saved.restore()
}
