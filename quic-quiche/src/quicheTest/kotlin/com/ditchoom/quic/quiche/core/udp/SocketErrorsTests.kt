package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramRefusal.LinkRefusal
import com.ditchoom.io.datagram.DatagramRefusal.NotNow
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal
import com.ditchoom.outcome.End
import com.ditchoom.quic.quiche.core.testing.unnamedRefusal
import com.ditchoom.quic.quiche.link.LinkRefused
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The one classifier of what a link refuses (design section 8.3): values in, values out. */
class SocketErrorsTests {
    private var socket = SocketProbe.Open
    private val errors = SocketErrors { socket }
    private val thrown = IllegalStateException()
    private val unnamed = unnamedRefusal(thrown)

    private fun datagram(refusal: DatagramRefusal) = assertIs<SendFault.Datagram>(errors.classify(refusal), "$refusal")

    @Test
    fun aFullSocketIsToBeWaitedFor() {
        assertSame(SendFault.Full, errors.classify(NotNow.WouldBlock))
    }

    /** A datagram that was refused is that datagram's, named by the refusal's parent; no route to the host keeps its own name. */
    @Test
    fun everyNamedRefusalIsThatDatagramsAlone() {
        val expected =
            mapOf(
                PeerRefusal.TooLarge.LimitUnknown to DatagramFault.TooLarge,
                PeerRefusal.Unreachable.Network to DatagramFault.NetworkUnreachable,
                PeerRefusal.Unreachable.Interface to DatagramFault.NetworkUnreachable,
                LinkRefusal.NetworkGone to DatagramFault.NetworkUnreachable,
                PeerRefusal.Unreachable.Host to DatagramFault.HostUnreachable,
                PeerRefusal.Unreachable.Protocol to DatagramFault.HostUnreachable,
                PeerRefusal.Unreachable.HeaderRefused to DatagramFault.HostUnreachable,
                PeerRefusal.Unreachable.Port to DatagramFault.PortUnreachable,
                NotNow.NoBuffers to DatagramFault.NoBufferSpace,
                PeerRefusal.NotPermitted to DatagramFault.PermissionDenied,
                PeerRefusal.SendFailed(LinkRefusal.Broken.Io) to DatagramFault.Unnamed,
            )
        for ((refusal, why) in expected) assertEquals(why, datagram(refusal).why, "$refusal")
    }

    @Test
    fun aDatagramFaultIsOnePreallocatedInstance() {
        assertSame(errors.classify(PeerRefusal.Unreachable.Port), errors.classify(PeerRefusal.Unreachable.Port))
    }

    @Test
    fun aClosedSocketIsTheSocketsEnd() {
        assertSame(SocketFault.Closed, assertIs<SendFault.Socket>(errors.classify(LinkRefusal.Closed)).fault)
    }

    @Test
    fun aSocketTheSystemTookBackIsTheSocketsEndAsAClosedOneIs() {
        assertSame(errors.classify(LinkRefusal.Closed), errors.classify(LinkRefusal.Broken.Aborted))
    }

    /** The Android case: the platform throws something unnamed and the channel reports closed. */
    @Test
    fun anUnnamedErrorOnASocketThatReportsClosedEndsTheSocketWithThatError() {
        socket = SocketProbe.Closed
        val fault = assertIs<SendFault.Socket>(errors.classify(unnamed))
        assertSame(thrown, assertIs<SocketFault.Unnamed>(fault.fault).thrown.throwable)
    }

    @Test
    fun anUnnamedErrorOnAnOpenSocketIsThatDatagramsAlone() {
        val fault = datagram(unnamed)
        assertEquals(DatagramFault.Unnamed, fault.why)
        assertSame(thrown, assertIs<SendRefusal.Unnamed>(fault.refusal).thrown.throwable)
    }

    /** One QUIC has no name for says which it was: a log of the end names the refusal, a layer's of its own included. */
    @Test
    fun aRefusalWithNoNameCarriesTheRefusalItself() {
        for (refusal in listOf(LinkRefusal.Broken.Invalid, LinkRefusal.Layer(End.PeerFinished))) {
            val breach = assertIs<LinkRefused>(assertIs<SendRefusal.Unnamed>(datagram(refusal).refusal).thrown.throwable)
            assertEquals(refusal, breach.refusal)
            assertEquals(refusal.toString(), breach.message)
        }
        assertEquals("Invalid", LinkRefused(LinkRefusal.Broken.Invalid).message?.substringAfterLast('.'))
    }

    @Test
    fun aSocketEndsOnlyWhenItSaysThatItIsClosedHoweverOftenItFails() {
        repeat(100) { datagram(unnamed) }
        assertIs<SendFault.Socket>(errors.classify(LinkRefusal.Closed))
        socket = SocketProbe.Closed
        assertIs<SendFault.Socket>(errors.classify(unnamed))
    }
}
