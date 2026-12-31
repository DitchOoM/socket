package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.message.MessageEnd
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/**
 * A WebSocket client connection (RFC 6455): messages in as [readEach] and [read], messages out through [send]. One message
 * at a time is received ([readEach] / [read]); any number of senders may [send] at once.
 *
 * ```
 * WebSocket.connect(TcpConnection.transport(Dial("echo.example.com", 80), TransportConfig.Default), WsRequest("echo.example.com", "/")) { ws ->
 *     ws.send("hello")
 *     ws.read { it.text() }.fold({ println(it) }, { println("ended: $it") })
 * }
 * ```
 *
 * The carrier underneath is the same one any protocol stacks on ([over]): MQTT over WebSocket runs the MQTT machine on
 * `WebSocket.over(socket, request)`, with no client of its own.
 */
@MustUseReturnValues
public class WebSocket internal constructor(
    private val client: WsClient,
) {
    /**
     * Runs [each] for every message until the connection ends, and answers how it ended. A message is valid only inside [each]; a slow
     * [each] is the backpressure.
     */
    public suspend fun readEach(each: FlowCollector<WsMessage>): End = client.inbox.receiveEach(each)

    /** Runs [block] on the next message and answers its result, or the [End] the connection ended with. */
    public suspend fun <R> read(block: suspend (WsMessage) -> R): Outcome<R, Failure> = client.inbox.receive(block)

    /**
     * Waits for the next message and lends it to [block] to read piece by piece ([ReceivedMessage.readEach]): one piece is held at a
     * time, whatever the message's size, so a message far over [WebSocket.DefaultLimits] can be read in bounded memory. [limit] is
     * the most this read accepts of one message; past it the read ends [MessageEnd.Cut] with [com.ditchoom.outcome.End.Overrun] and the
     * connection closes with 1009. The whole-message reads ([read], [readEach]) are the same reads, assembled, under the connection's
     * [com.ditchoom.sansio.Limits.maxMessageBytes]. What [block] leaves unread of the message is skipped. The failure is the end the
     * connection came to. One reader at a time, of either kind.
     */
    public suspend fun <R> receive(
        limit: MessageLimit,
        block: suspend ReceivedMessage.() -> R,
    ): Outcome<R, Failure> = client.inbox.receivePieces(limit, block)

    /** [receive] again and again until the connection ends, and answers how it ended. */
    public suspend fun receiveEach(
        limit: MessageLimit,
        block: suspend ReceivedMessage.() -> Unit,
    ): End {
        while (true) receive(limit, block).fold({ }, { return it.asEnd() })
    }

    /** Open, then ended for good with the [End] the connection came to. */
    public val state: StateFlow<StreamState> get() = client.inbox.state

    /** Sends [text] as one text message. Ok once the carrier holds it (not once it is on the wire). */
    public suspend fun send(text: String): Outcome<Unit, Failure> = client.send(text)

    /**
     * Sends [bytes] (position to limit) as one message of [kind]; the bytes are copied before this returns. Text is checked as UTF-8
     * first (RFC 6455 §5.6; a peer fails the connection on bad text, §8.1): [WsTextRefused.Malformed] and nothing sent when it is not.
     */
    public suspend fun send(
        bytes: ReadBuffer,
        kind: WsKind,
    ): Outcome<Unit, Failure> = client.send(bytes, kind)

    /** Sends [utf8], bytes already checked by their type, as one text message: no second check. */
    public suspend fun send(utf8: Utf8Bytes): Outcome<Unit, Failure> = client.send(utf8)

    /**
     * Sends text an encoder writes straight into the outgoing buffer: [write] gets a buffer of [size] bytes of room, no String between.
     * What it wrote is checked once as UTF-8 (the encoder's output is not proven by type), then sent as one text message; malformed
     * output is [WsTextRefused.Malformed] and nothing is sent. The buffer is [write]'s only for the call.
     */
    public suspend fun sendText(
        size: ByteCount,
        write: (WriteBuffer) -> Unit,
    ): Outcome<Unit, Failure> = client.sendText(size, write)

    /**
     * Closes in order (RFC 6455 §5.5.1, §7.1.2): sends a close frame with [code] and [reason], waits for the peer's close
     * frame in answer, then the link ends. The wait is bounded by [WsRequest.closeWithin], counted from our frame: past it the
     * link is aborted and the end says so. [WsClose.Ended] carries the end: [End.WeClosed] once the peer answered,
     * otherwise how the link ended. [WsClose.NotSendableHere] when the platform under this connection cannot send [code]
     * (a page's WebSocket sends only 1000 and 3000–4999); nothing was sent. An abort (`End.WeReset`) is a separate
     * ending that says nothing to the peer; this verb is the orderly one.
     */
    public suspend fun close(
        code: SendableCloseCode,
        reason: CloseReason,
    ): WsClose = client.close(code, reason)

    override fun toString(): String = "WebSocket(${client.inbox.state.value})"

    public companion object {
        /**
         * [Limits.Default] with a message of at most 256 KiB, the bound a WebSocket applies when the application states none; a
         * larger message ends the link with a 1009 close (RFC 6455 §7.4.1; §10.4: an implementation SHOULD limit message size).
         * The bound is a positive size, never "none": [Limits.withMaxMessageBytes] refuses less than one byte.
         */
        public val DefaultLimits: Limits = Limits.Default.withMaxMessageBytes(256.KiB)

        /** The carrier for [request]: standard close codes, [DefaultLimits]. */
        context(memory: BufferFactory)
        public fun carrier(request: WsRequest): Carrier = carrier(request, WsCloseCode.Decoder, DefaultLimits)

        /** The carrier for [request]: a peer's close code decoded by [codes]; message and send bounds from [limits]. */
        context(memory: BufferFactory)
        public fun carrier(
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
        ): Carrier = carrierUpTo(request, codes, limits, limits.maxMessageBytes.inWholeBytes)

        /**
         * As the other [carrier], the link's own ceiling on a message being the larger of [Limits.maxMessageBytes] and [pieces]: what
         * the pieces of a message read through [receive] may add up to. The whole-message reads stay under `limits`.
         */
        context(memory: BufferFactory)
        public fun carrier(
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
            pieces: MessageLimit,
        ): Carrier = carrierUpTo(request, codes, limits, maxOf(limits.maxMessageBytes.inWholeBytes, pieces.size.inWholeBytes))

        context(memory: BufferFactory)
        private fun carrierUpTo(
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
            ceiling: Long,
        ): Carrier =
            Carrier { above, wake ->
                WsCarrier(
                    above,
                    request,
                    codes,
                    ceiling,
                    limits.maxQueuedSendBytes.inWholeBytes,
                    memory,
                    RandomSource.System,
                    wake,
                )
            }

        /** [below] with a WebSocket carrier stacked on it: a [Transport] with no I/O of its own. Standard codes. */
        public fun over(
            below: Transport,
            request: WsRequest,
        ): Transport = over(below, context(below.memory) { carrier(request) })

        /** [below] with [carrier] stacked on it. */
        public fun over(
            below: Transport,
            carrier: Carrier,
        ): Transport = Stacked(below, carrier)

        /**
         * Connects over [below], runs [block] with the connection, then closes it in order (1000) if it is still open and
         * waits for its end. Standard close codes, [DefaultLimits].
         */
        public suspend fun <R> connect(
            below: Transport,
            request: WsRequest,
            block: suspend CoroutineScope.(WebSocket) -> R,
        ): R = connect(below, request, WsCloseCode.Decoder, DefaultLimits, block)

        /** As the other [connect], with the application's close codes [codes] and its [limits]. */
        public suspend fun <R> connect(
            below: Transport,
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
            block: suspend CoroutineScope.(WebSocket) -> R,
        ): R = WsClient(over(below, context(below.memory) { carrier(request, codes, limits) }), request.closeWithin, limits).use(block)

        /**
         * As the other [connect], with the link's ceiling for a message read piece by piece at [pieces] (when larger than
         * `limits.maxMessageBytes`, which keeps bounding the whole-message reads).
         */
        public suspend fun <R> connect(
            below: Transport,
            request: WsRequest,
            codes: CodeDecoder,
            limits: Limits,
            pieces: MessageLimit,
            block: suspend CoroutineScope.(WebSocket) -> R,
        ): R =
            WsClient(over(below, context(below.memory) { carrier(request, codes, limits, pieces) }), request.closeWithin, limits).use(block)
    }
}

/** One inbound message, valid only inside the block it is handed to. */
public interface WsMessage {
    public val kind: WsKind

    /** The payload, position to limit. */
    public val bytes: ReadBuffer

    /** The payload decoded as UTF-8, by one decode; each call decodes again. A text message was checked once as it arrived. */
    public fun text(): String

    /**
     * A text message's payload as [Utf8Bytes], the proof that its bytes are well-formed UTF-8 (a parser or codec that takes the type
     * skips its own check): no copy, no String. [WsTextBytes.Unchecked] for a binary message, or for text whose check the application
     * tolerated.
     */
    public fun utf8(): WsTextBytes
}

/** A [Transport] that stacks [carrier] on [below]: no I/O, one pump, [below]'s clock. */
private class Stacked(
    private val below: Transport,
    private val carrier: Carrier,
) : Transport {
    override suspend fun run(session: Driven): Failure = below.run(session.under(carrier))

    override val clock: Clock get() = below.clock

    /** The rung below's: a WebSocket's frames are made where the link's bytes are. */
    override val memory: BufferFactory get() = below.memory

    // The rung below knows its network and its pace: a WebSocket stacked on it redials as it does.
    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) = below.idle(until, redial)

    override fun toString(): String = "WebSocket.over($below)"
}
