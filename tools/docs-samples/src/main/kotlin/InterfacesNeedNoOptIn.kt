@file:OptIn(ExperimentalHttpApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class, ExperimentalDatagramApi::class)

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ClientLane
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.client.BodyEncoder
import com.ditchoom.http.client.HttpResponse
import com.ditchoom.http.client.RequestBody
import com.ditchoom.http.h1.H1Calls
import com.ditchoom.http.h2.H2Calls
import com.ditchoom.http.h2.H2ReceivedRequest
import com.ditchoom.http.h2.client.Http2Call
import com.ditchoom.http.h2.client.Http2Exchange
import com.ditchoom.http.h2.client.Http2RequestBody
import com.ditchoom.http.h2.client.Http2ResponseBody
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h3.server.Http3Listener
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.http.server.ServerResponseBody
import com.ditchoom.io.BidiStream
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.Resettable
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.io.UniStreams
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.message.LossyChannel
import com.ditchoom.io.message.MessageChannel
import com.ditchoom.io.message.ResettableBidiStream
import com.ditchoom.sansio.CreditedRun
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.UploadSource
import com.ditchoom.tcp.TcpClientConnection
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpReply
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.MulticastDatagramChannel
import com.ditchoom.udp.OnePeerDatagramChannel

// A consumer: it names every interface of :tcp, :udp, :io, :sans-io, :http-core, :http, :http1 and :http2 that only this library
// implements, and compiles with no opt-in. This module is given no `Internal...Api` opt-in (see build.gradle.kts), so implementing one of
// them here would not compile; naming and holding one must. If this file stops compiling, a closing was done with the wrong marker or on an
// interface an app is meant to implement. Compiling it (`:docs-samples:compileKotlin`) is the proof; nothing runs.

private fun tcp(
    connection: TcpConnection,
    client: TcpClientConnection,
    listener: TcpListener,
    reply: TcpReply,
): Int = listOf<Any>(connection, client, listener, reply).size

private fun udp(
    one: OnePeerDatagramChannel,
    any: AnyPeerDatagramChannel,
    multicast: MulticastDatagramChannel,
): Int = listOf<Any>(one, any, multicast).size

private fun io(
    send: SendStream,
    resettable: ResettableSendStream<*>,
    receive: ReceiveStream,
    stoppable: StoppableReceiveStream<*>,
    bidi: BidiStream,
    bidiStreams: BidiStreams<*>,
    uniStreams: UniStreams<*, *>,
    reset: Resettable,
    one: Datagrams.OnePeer,
    any: Datagrams.AnyPeer,
    messages: MessageChannel<*, *>,
    lossy: LossyChannel,
    resettableBidi: ResettableBidiStream<*>,
): Int =
    listOf<Any>(send, resettable, receive, stoppable, bidi, bidiStreams, uniStreams, reset, one, any, messages, lossy, resettableBidi).size

private fun sansIo(
    run: CreditedRun,
    turn: LinkTurn,
    reply: Reply<*>,
    upload: UploadSource,
    random: RandomSource,
): Int = listOf<Any>(run, turn, reply, upload, random).size

private fun http(
    response: HttpResponse,
    body: RequestBody,
    h2Call: Http2Call,
    h2Exchange: Http2Exchange,
    h2Request: Http2RequestBody,
    h2Response: Http2ResponseBody,
    h2ServerExchange: Http2ServerExchange,
    h2Server: Http3Listener,
    lane: ClientLane,
    head: ReceivedHead,
    outlet: ContentOutlet,
    events: RequestEvents,
    request: ServerRequest,
    responseBody: ServerResponseBody,
    exchange: ServerExchange,
    server: HttpListener<ServerExchange>,
    h1: H1Calls,
    h2: H2Calls,
    received: H2ReceivedRequest,
): Int =
    listOf<Any>(
        response,
        body,
        h2Call,
        h2Exchange,
        h2Request,
        h2Response,
        h2ServerExchange,
        h2Server,
        lane,
        head,
        outlet,
        events,
        request,
        responseBody,
        exchange,
        server,
        h1,
        h2,
        received,
    ).size

/** The interfaces an app does implement: implemented here with no opt-in, and closing one would break that. */
private object Utf8Encoder : BodyEncoder<String> {
    override val contentType: String = "text/plain; charset=utf-8"

    override fun encode(
        value: String,
        buffers: BufferFactory,
    ): ReadBuffer = throw UnsupportedOperationException("compile-only: $value $buffers")
}

private object Costly : DeclaresDecodeCost {
    override val decodeCost: DecodeCost = DecodeCost.Transform
}
