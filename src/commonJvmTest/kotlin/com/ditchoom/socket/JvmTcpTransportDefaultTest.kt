package com.ditchoom.socket

import com.ditchoom.socket.nio.NioClientSocket
import com.ditchoom.socket.nio.seat.JvmTcpTransport
import com.ditchoom.socket.nio.seat.SeatClientToServerSocket
import com.ditchoom.socket.nio.seat.jvmTcpTransport
import com.ditchoom.socket.nio2.AsyncClientSocket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The JVM TCP transport per platform (owner, 12-07): the owned loop on Linux and macOS, NIO2 on Android, Windows and
 * any other JVM; `-Dsocket.jvm.tcp=loop|nio2` overrides it, and flags moved off their defaults ask for the NIO they name.
 */
class JvmTcpTransportDefaultTest {
    private var saved = SavedTransportChoice()
    private var savedAsync = true
    private var savedBlocking = false

    @BeforeTest
    fun save() {
        saved = SavedTransportChoice()
        savedAsync = useAsyncChannels
        savedBlocking = useNioBlocking
        System.clearProperty("socket.jvm.tcp")
        useAsyncChannels = true
        useNioBlocking = false
    }

    @AfterTest
    fun restore() {
        saved.restore()
        useAsyncChannels = savedAsync
        useNioBlocking = savedBlocking
    }

    @Test
    fun linuxAndMacOsDefaultToTheOwnedLoop() {
        assertEquals(JvmTcpTransport.OwnedLoop, JvmTcpTransport.defaultFor("Linux", "OpenJDK 64-Bit Server VM"))
        assertEquals(JvmTcpTransport.OwnedLoop, JvmTcpTransport.defaultFor("Mac OS X", "OpenJDK 64-Bit Server VM"))
    }

    @Test
    fun androidWindowsAndOthersDefaultToNio2() {
        // Android reports os.name Linux: its VM tells it apart.
        assertEquals(JvmTcpTransport.Nio2, JvmTcpTransport.defaultFor("Linux", "Dalvik"))
        assertEquals(JvmTcpTransport.Nio2, JvmTcpTransport.defaultFor("Windows 11", "OpenJDK 64-Bit Server VM"))
        assertEquals(JvmTcpTransport.Nio2, JvmTcpTransport.defaultFor("FreeBSD", "OpenJDK 64-Bit Server VM"))
    }

    @Test
    fun thePropertyNamesATransportAndRejectsAnythingElse() {
        assertEquals(JvmTcpTransport.OwnedLoop, JvmTcpTransport.named("loop"))
        assertEquals(JvmTcpTransport.Nio2, JvmTcpTransport.named("nio2"))
        assertFailsWith<IllegalArgumentException> { JvmTcpTransport.named("nio") }
    }

    @Test
    fun allocateBuildsThePlatformsTransportWithNoPropertySet() {
        assertEquals(JvmTcpTransport.platformDefault, jvmTcpTransport)
        when (JvmTcpTransport.platformDefault) {
            JvmTcpTransport.OwnedLoop -> assertIs<SeatClientToServerSocket>(ClientSocket.allocate())
            JvmTcpTransport.Nio2 -> assertIs<AsyncClientSocket>(ClientSocket.allocate())
        }
    }

    @Test
    fun nio2AndThePropertyOverrideTheDefault() {
        jvmTcpTransport = JvmTcpTransport.Nio2
        assertIs<AsyncClientSocket>(ClientSocket.allocate())
        jvmTcpTransport = JvmTcpTransport.OwnedLoop
        assertIs<SeatClientToServerSocket>(ClientSocket.allocate())
    }

    @Test
    fun blockingFlagAsksForBlockingNio() {
        useAsyncChannels = false
        useNioBlocking = true
        assertEquals(JvmTcpTransport.Nio2, jvmTcpTransport)
        assertIs<NioClientSocket>(ClientSocket.allocate())
    }
}
