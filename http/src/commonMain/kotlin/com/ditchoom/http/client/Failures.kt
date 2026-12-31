@file:MustUseReturnValues

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferUnderflowException
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Undecodable
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.coroutines.cancellation.CancellationException

/** HTTP's own [BusyKind] ids, in the protocol half (`0x4854_xxxx`, "HT"). */
@ExperimentalHttpApi
public object HttpBusy {
    /** Every connection of the origin was lent for as long as [PoolLimits.wait] allows. */
    public val Connections: BusyKind = BusyKind(0x4854_0001)

    /**
     * The call never had a stream: every one its connection may run (the peer's and our concurrent-stream limits) was running for as long as
     * `Http2Options.slotWait` or [PoolLimits.wait] allows, or the server allowed none for as long as [Silence] does. Nothing of it was sent.
     */
    public val Streams: BusyKind = BusyKind(0x4854_0002)
}

/**
 * This error body decoded with [decoder], in buffers from [buffers] when it needs any: an API's own error type, read
 * only when the caller asks, inside the block that handles the failure. The bytes are not consumed. [Undecodable.WrongFormat] when
 * the codec refuses them, as it may for a body the evidence limits cut short ([Evidence.truncated]); `End.Threw` when it
 * fails otherwise (see [BodyDecoder.decode]).
 */
@ExperimentalHttpApi
public fun <E : Any> Evidence.body(
    decoder: BodyDecoder<E>,
    buffers: BufferFactory,
): Outcome<E, Failure> {
    val content = buffers.allocate(size.bytes)
    @Suppress("NoByteArrayInProd") // the evidence is held as an array: one bulk copy into the buffer
    writeTo { bytes, length -> content.writeBytes(bytes, 0, length) }
    content.resetForRead()
    return try {
        Outcome.ok(decoder.decode(content, buffers))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Outcome.failed(if (refusedContent(e)) Undecodable.WrongFormat(e, Evidence.None) else End.Threw(e))
    }
}

/**
 * Whether a [BodyDecoder] that threw [e] refused the bytes ([Undecodable.WrongFormat]): an [IllegalArgumentException], which
 * kotlinx-serialization's `SerializationException` and `require` are; a codec's [DecodeException]; [MalformedTextException];
 * or a read past the content's end, [BufferUnderflowException]. Anything else is a bug in the decoder: `End.Threw`.
 */
internal fun refusedContent(e: Throwable): Boolean =
    e is IllegalArgumentException || e is DecodeException || e is MalformedTextException || e is BufferUnderflowException
