package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.MiB
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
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
