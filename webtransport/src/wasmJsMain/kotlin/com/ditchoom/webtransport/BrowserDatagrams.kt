@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class, ExperimentalAtomicApi::class, ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.js.ExperimentalWasmJsInterop

/** The browser session's datagrams: the WHATWG datagram streams as the one datagram endpoint every transport shares. */
internal class BrowserDatagrams(
    private val wt: WebTransportJs,
    port: Port,
) : Datagrams.OnePeer {
    /** The browser does not say where the server is: this is the unspecified address on the URL's port. */
    override val peer: SocketAddress = SocketAddress(IpAddress.V4(0), port)

    override val delivery: DatagramDelivery get() = DatagramDelivery.Deduplicated

    override val maxPayload: ByteCount get() = wt.datagrams.maxDatagramSize.bytes

    private val flow = AtomicReference<Flow>(Flow.Open)
    private val receiving = AtomicInt(FREE)
    private val lender = DatagramLender()

    // getWriter / getReader lock their stream, so each is taken once.
    private val writer by lazy { datagramWritable(wt.datagrams).getWriter() }
    private val reader by lazy { wt.datagrams.readable.getReader() }

    override val isOpen: Boolean get() =
        when (flow.load()) {
            Flow.Open -> true
            Flow.Closed -> false
        }

    override fun send(payload: ReadBuffer): DatagramSend {
        when (flow.load()) {
            Flow.Closed -> return DatagramSend.Dropped.Closed
            Flow.Open -> Unit
        }
        val length = payload.remaining()
        if (length.bytes > maxPayload) return DatagramSend.Dropped.TooBig
        val room = jsDesiredSize(writer)
        // A stream that errored or closed has no desired size.
        if (room.isNaN()) return DatagramSend.Dropped.Closed
        if (room <= 0.0) return DatagramSend.Dropped.Full
        // The stream reads the chunk later, after this call: it gets a copy (the wasm boundary's one copy), never the caller's memory.
        jsWriteIgnoringFailure(writer, payload.toJsUint8Array(length))
        return DatagramSend.Sent
    }

    override val inARow = InlineRun()

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (!receiving.compareAndSet(FREE, TAKEN)) return ReceiveStep.Overlapped
        try {
            when (flow.load()) {
                Flow.Closed -> return DatagramReceipt.Closed()
                Flow.Open -> Unit
            }
            val chunk =
                try {
                    reader.read().await()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    return DatagramReceipt.Closed(LinkFailures.lost)
                }
            if (chunk.done) return DatagramReceipt.Closed(if (flow.load() == Flow.Closed) LinkFailures.weClosed else End.PeerFinished)
            val value = chunk.value ?: return DatagramReceipt.Closed(LinkFailures.lost)
            val bytes: ReadBuffer = value.uint8ArrayToReadBuffer()
            try {
                return lender.lend(bytes, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
            } finally {
                bytes.freeIfNeeded()
            }
        } finally {
            receiving.store(FREE)
        }
    }

    override fun close() {
        flow.store(Flow.Closed)
        // A read under way ends with `done`; later ones answer Closed above.
        jsCancelIgnoringFailure(reader)
    }

    private companion object {
        const val FREE = 0
        const val TAKEN = 1
    }
}

/** Where the page takes datagrams: the W3C's `createWritable()` replaced the `writable` attribute, and a browser may have either or both. */
private fun datagramWritable(datagrams: WebTransportDatagramDuplexStream): WritableStreamJs =
    js("(datagrams.writable ? datagrams.writable : datagrams.createWritable())")

private sealed interface Flow {
    data object Open : Flow

    data object Closed : Flow
}

@JsFun("(writer) => writer.desiredSize == null ? NaN : writer.desiredSize")
private external fun jsDesiredSize(writer: WritableStreamDefaultWriterJs): Double

@JsFun("(writer, chunk) => { writer.write(chunk).catch(() => {}); }")
private external fun jsWriteIgnoringFailure(
    writer: WritableStreamDefaultWriterJs,
    chunk: JsAny,
)

@JsFun("(reader) => { reader.cancel().catch(() => {}); }")
private external fun jsCancelIgnoringFailure(reader: ReadableStreamDefaultReaderJs)
