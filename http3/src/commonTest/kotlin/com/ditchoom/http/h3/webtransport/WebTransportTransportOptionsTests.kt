package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStreamLimit
import kotlin.test.Test
import kotlin.test.assertEquals

/** What WebTransport changes in the QUIC options HTTP/3 derives: datagrams on, and the client's bidirectional accept limit. */
class WebTransportTransportOptionsTests {
    private val base = QuicOptions.Default

    @Test
    fun withoutWebTransportTheOptionsAreWhatTheyWere() {
        assertEquals(DatagramSupport.Disabled, base.forHttp3Client().datagrams)
        assertEquals(IncomingStreams.Accept(bidirectional = QuicStreamLimit(0u)), base.forHttp3Client().incomingStreams)
        assertEquals(DatagramSupport.Disabled, base.forHttp3Server().datagrams)
        assertEquals(IncomingStreams.Accept(), base.forHttp3Server().incomingStreams)
    }

    @Test
    fun aWebTransportClientTurnsDatagramsOnAndAcceptsServerOpenedBidirectionalStreams() {
        val options = base.forHttp3Client(WebTransportTransport.On)
        assertEquals(DatagramSupport.Enabled(), options.datagrams)
        assertEquals(IncomingStreams.Accept(bidirectional = QuicStreamLimit.Default), options.incomingStreams)
    }

    @Test
    fun aWebTransportServerTurnsDatagramsOnAndKeepsItsStreamLimits() {
        val options = base.forHttp3Server(WebTransportTransport.On)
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
        assertEquals(bounds, own.forHttp3Server(WebTransportTransport.On).datagrams)
    }
}
