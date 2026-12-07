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
 * The JVM TCP transport per platform (owner, 12-07): the owned loop on Linux, macOS, Android and Windows, NIO2 on any
 * other OS; `-Dsocket.jvm.tcp=loop|nio2` overrides it, and flags moved off their defaults ask for the NIO they name.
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
    fun linuxMacOsAndroidAndWindowsDefaultToTheOwnedLoop() {
        // Android reports os.name Linux.
        assertEquals(JvmTcpTransport.OwnedLoop, JvmTcpTransport.defaultFor("Linux"))
        assertEquals(JvmTcpTransport.OwnedLoop, JvmTcpTransport.defaultFor("Mac OS X"))
        assertEquals(JvmTcpTransport.OwnedLoop, JvmTcpTransport.defaultFor("Windows 11"))
    }

    @Test
    fun unknownOsDefaultsToNio2() {
        assertEquals(JvmTcpTransport.Nio2, JvmTcpTransport.defaultFor("FreeBSD"))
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
