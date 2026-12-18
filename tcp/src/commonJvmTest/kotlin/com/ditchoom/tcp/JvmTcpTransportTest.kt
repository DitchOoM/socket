package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatTcpClientConnection
import com.ditchoom.tcp.nio.SelectorTcpListener
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs

/** The JVM and Android transport is the owned loops on every OS; no setting chooses another. */
class JvmTcpTransportTest {
    private val saved: String? = System.getProperty("socket.jvm.tcp")

    @AfterTest
    fun restore() {
        if (saved == null) System.clearProperty("socket.jvm.tcp") else System.setProperty("socket.jvm.tcp", saved)
    }

    @Test
    fun allocateBuildsTheLoopSeatedClientAndListener() {
        assertIs<SeatTcpClientConnection>(TcpConnection.allocate())
        assertIs<SelectorTcpListener>(PlatformTcpListener.allocate())
    }

    /** `-Dsocket.jvm.tcp=nio2` was a transport switch; it is gone, and a leftover one neither chooses nor breaks anything. */
    @Test
    fun aLeftoverNio2PropertyIsIgnored() {
        System.setProperty("socket.jvm.tcp", "nio2")
        assertIs<SeatTcpClientConnection>(TcpConnection.allocate())
        assertIs<SelectorTcpListener>(PlatformTcpListener.allocate())
    }
}
