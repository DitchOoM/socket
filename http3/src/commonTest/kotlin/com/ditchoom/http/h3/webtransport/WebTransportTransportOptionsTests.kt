package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.server.withUnreadBody
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.FlowWindow
import kotlin.test.Test
import kotlin.test.assertEquals

/** What WebTransport changes in the QUIC options HTTP/3 derives: datagrams on, and the client's bidirectional accept limit. */
class WebTransportTransportOptionsTests {
    private val base = QuicClientOptions.Default
    private val serving = QuicServerOptions.Default

    @Test
    fun withoutWebTransportTheOptionsAreWhatTheyWere() {
        assertEquals(DatagramSupport.Disabled, base.forHttp3Client().datagrams)
        assertEquals(IncomingStreams.Accept(bidirectional = QuicStreamLimit(0u)), base.forHttp3Client().incomingStreams)
        assertEquals(DatagramSupport.Disabled, serving.forHttp3Server().datagrams)
        assertEquals(IncomingStreams.Accept(), serving.forHttp3Server().incomingStreams)
    }

    /** A client's calls are its own to bound, so its connection may bring all their windows; the streams a peer opens are not. */
    @Test
    fun aClientsConnectionWindowIsForAHundredCallsUnlessTheCallerChoseOneOrTheServerOpensStreams() {
        fun QuicOptions.window() = flowControl.initialMaxData
        assertEquals(100.MiB, base.forHttp3Client().window())
        assertEquals(10.MiB, serving.forHttp3Server().window(), "uploads nobody reads are the client's doing")
        assertEquals(10.MiB, base.forHttp3Client(WebTransportTransport.On).window())
        val lower = (FlowWindow.of(32.MiB) as FlowWindow.Made.Ok).window
        assertEquals(32.MiB, base.withFlowControl(FlowControl.Default.withMaxConnectionWindow(lower)).forHttp3Client().window())
        val own = FlowControl.Default.withInitialMaxData(3.MiB)
        assertEquals(own, base.withFlowControl(own).forHttp3Client().flowControl)
    }

    /** What a server lets wait of a body is the window its request's stream begins with; what the app chose of QUIC's is kept, and bounds it. */
    @Test
    fun aServersUnreadBodyIsTheWindowOfAStreamUnlessTheAppChoseOne() {
        fun window(size: ByteCount) = (FlowWindow.of(size) as FlowWindow.Made.Ok).window
        assertEquals(FlowControl.Default, FlowControl.Default.withUnreadBody(1.MiB), "the defaults are one and the same")
        assertEquals(FlowControl.Default.withInitialMaxStreamDataBidiRemote(64.KiB), FlowControl.Default.withUnreadBody(64.KiB))
        val large = FlowControl.Default.withUnreadBody(200.MiB)
        assertEquals(200.MiB, large.initialMaxStreamDataBidiRemote)
        assertEquals(200.MiB, large.initialMaxData, "and the connection has room for it")
        assertEquals(window(200.MiB), large.maxStreamWindow)
        assertEquals(window(200.MiB), large.maxConnectionWindow)
        val own = FlowControl.Default.withInitialMaxStreamDataBidiRemote(3.MiB)
        assertEquals(own, own.withUnreadBody(64.KiB))
        val capped = FlowControl.Default.withMaxStreamWindow(window(512.KiB))
        assertEquals(capped.withInitialMaxStreamDataBidiRemote(512.KiB), capped.withUnreadBody(1.MiB))
    }

    @Test
    fun aWebTransportClientTurnsDatagramsOnAndAcceptsServerOpenedBidirectionalStreams() {
        val options = base.forHttp3Client(WebTransportTransport.On)
        assertEquals(DatagramSupport.Enabled(), options.datagrams)
        assertEquals(IncomingStreams.Accept(bidirectional = QuicStreamLimit.Default), options.incomingStreams)
    }

    @Test
    fun aWebTransportServerTurnsDatagramsOnAndKeepsItsStreamLimits() {
        val options = serving.forHttp3Server(WebTransportTransport.On)
        assertEquals(DatagramSupport.Enabled(), options.datagrams)
        assertEquals(IncomingStreams.Accept(), options.incomingStreams)
    }

    @Test
    fun aCallersOwnDatagramBoundsAndStreamLimitsAreKept() {
        val bounds =
            DatagramSupport.Enabled(
                DatagramOptions.Default.withRecvQueueLen((DatagramQueueLength.of(7) as DatagramQueueLength.Made.Ok).length),
            )
        val limits = IncomingStreams.Accept(bidirectional = QuicStreamLimit(3u), unidirectional = QuicStreamLimit(5u))
        val own = base.withDatagrams(bounds).withIncomingStreams(limits)
        assertEquals(bounds, own.forHttp3Client(WebTransportTransport.On).datagrams)
        assertEquals(limits, own.forHttp3Client(WebTransportTransport.On).incomingStreams)
        assertEquals(
            bounds,
            serving
                .withDatagrams(bounds)
                .withIncomingStreams(limits)
                .forHttp3Server(WebTransportTransport.On)
                .datagrams,
        )
    }
}
