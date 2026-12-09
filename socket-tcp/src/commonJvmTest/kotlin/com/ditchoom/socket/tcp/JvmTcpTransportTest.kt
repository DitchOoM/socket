package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.internal.seat.SeatClientToServerSocket
import com.ditchoom.socket.nio.SelectorServerSocket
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
        assertIs<SeatClientToServerSocket>(ClientSocket.allocate())
        assertIs<SelectorServerSocket>(ServerSocket.allocate())
    }

    /** `-Dsocket.jvm.tcp=nio2` was a transport switch; it is gone, and a leftover one neither chooses nor breaks anything. */
    @Test
    fun aLeftoverNio2PropertyIsIgnored() {
        System.setProperty("socket.jvm.tcp", "nio2")
        assertIs<SeatClientToServerSocket>(ClientSocket.allocate())
        assertIs<SelectorServerSocket>(ServerSocket.allocate())
    }
}
