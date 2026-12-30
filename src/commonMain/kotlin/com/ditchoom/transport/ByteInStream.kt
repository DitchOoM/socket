package com.ditchoom.transport

import com.ditchoom.buffer.stream.AutoFillingSuspendingStreamProcessor
import com.ditchoom.buffer.stream.EndOfStreamException
import com.ditchoom.buffer.stream.SuspendingStreamProcessor
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn

/**
 * Reads this link as a stream of bytes: [processor] with a refill from the link, so `readInt`, `peekInt`, `readBuffer(size)` and
 * the rest wait for the bytes they need, whichever chunks those arrive in.
 *
 * Each refill is one scoped read whose bytes are kept with `retain()` and handed to the processor, which owns them from there:
 * the link's own memory moves across when the link can let it go (a plain TCP link can), and is copied once when it cannot
 * (TLS plaintext), and never copied by this function. The processor frees what it has consumed; [SuspendingStreamProcessor.release]
 * frees the rest.
 *
 * A refill that finds the link ended throws [TransportFailure.Closed.EndOfStream] for a clean end, another [TransportFailure.Closed] for a reset or a close,
 * and [TransportFailure.Timeout] when [policy] passed. A processor has one reader: do not mix its reads with this link's own.
 *
 * ```kotlin given="socket: TcpConnection, pool: BufferPool"
 * import com.ditchoom.buffer.stream.StreamProcessor
 * import com.ditchoom.buffer.stream.builder
 *
 * val stream = socket.byteStream(StreamProcessor.builder(pool).buildSuspending())
 * val length = stream.readInt()
 * val body = stream.readBufferScoped(length) { readText(length) }
 * stream.release()
 * ```
 */
fun ByteIn.byteStream(
    processor: SuspendingStreamProcessor,
    policy: Deadline = readPolicy,
): SuspendingStreamProcessor =
    AutoFillingSuspendingStreamProcessor(processor) { filling ->
        val kept =
            read(policy) { retain() }.orReturn { why ->
                throw when (why) {
                    End.PeerFinished -> EndOfStreamException("The link reached the end of its input")
                    else -> why.asReadException(policy.toDuration())
                }
            }
        filling.append(kept)
    }
