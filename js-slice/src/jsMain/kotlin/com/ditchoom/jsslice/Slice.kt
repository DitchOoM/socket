@file:OptIn(
    ExperimentalJsExport::class,
    InternalIoApi::class,
    InternalSocketApi::class,
    ExperimentalIoApi::class,
    DelicateCoroutinesApi::class, EngineApi::class)

package com.ditchoom.jsslice

import com.ditchoom.address.Dial
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.promise
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise

/** Anything with the two members of Node's AbortSignal we use: no dependency on a DOM or Node typings package. */
external interface AbortSignal {
    val aborted: Boolean

    fun addEventListener(
        type: String,
        listener: () -> Unit,
    )

    fun removeEventListener(
        type: String,
        listener: () -> Unit,
    )
}

/** A failure as JS sees it: one flat shape. [kind] names the leaf, [retryable] is a hint, [message] is for logs. */
@JsExport
class SliceFailure internal constructor(
    val kind: String,
    val message: String,
)

/** One result of connect: exactly one of the two members is the answer. See the findings for why this is not a sealed type. */
@JsExport
sealed class ConnectResult {
    abstract val kind: String
}

@JsExport
class Connected internal constructor(
    val connection: Connection,
) : ConnectResult() {
    override val kind: String get() = "connected"
}

@JsExport
class ConnectFailed internal constructor(
    val failure: SliceFailure,
) : ConnectResult() {
    override val kind: String get() = "failed"
}

@JsExport
sealed class ReceiveStep {
    abstract val kind: String
}

/** A view of the bytes the link lent; valid until the next [Connection.next] call. */
@JsExport
class Chunk internal constructor(
    val bytes: Uint8Array,
) : ReceiveStep() {
    override val kind: String get() = "chunk"
}

@JsExport
class Finished internal constructor(
    val failure: SliceFailure,
) : ReceiveStep() {
    override val kind: String get() = "finished"
}

@JsExport
class ConnectOptions(
    val host: String,
    val port: Int,
    val tls: Boolean = false,
)

internal val processScope = ConnectionScope(CoroutineScope(SupervisorJob()))
private val jobs = CoroutineScope(SupervisorJob())

@JsExport
class Connection internal constructor(
    private val tcp: TcpConnection,
) {
    /** The next chunk, or why there are no more. Cancelled by [signal]. */
    fun next(signal: AbortSignal? = null): Promise<ReceiveStep> =
        cancellable(signal) {
            var out: ReceiveStep? = null
            tcp
                .read {
                    // one view over the link's own memory, no copy; valid only until the next read
                    val view = unguarded()
                    val array = view.asUint8Array(view.position(), view.remaining())
                    skip()
                    array
                }.fold({ out = Chunk(it) }, { out = Finished(it.slice()) })
            out!!
        }

    fun send(
        bytes: Uint8Array,
        signal: AbortSignal? = null,
    ): Promise<SliceFailure?> =
        cancellable(signal) {
            var out: SliceFailure? = null
            // Copies once into the link's own memory: a Uint8Array from JS is not ours to lend.
            tcp
                .write { writeBytes(Int8Array(bytes.buffer, bytes.byteOffset, bytes.length).unsafeCast<ByteArray>(), 0, bytes.length) }
                .fold({ }, { out = it.slice() })
            out
        }

    fun close(): Promise<Unit> = cancellable(null) { tcp.close(); Unit }
}

@JsExport
fun connect(
    options: ConnectOptions,
    signal: AbortSignal? = null,
): Promise<ConnectResult> =
    cancellable(signal) {
        val tls: ClientTls = if (options.tls) TlsConfig.Default else ClientTls.Plaintext
        var out: ConnectResult? = null
        processScope
            .connectTcp(Dial(options.host, options.port), tls = tls)
            .fold({ out = Connected(Connection(it)) }, { out = ConnectFailed(it.slice()) })
        out!!
    }

internal fun Failure.slice(): SliceFailure =
    SliceFailure(
        when (this) {
            is Unreachable -> "unreachable"
            is Untrusted -> "untrusted"
            is NoCommonProtocol -> "noCommonProtocol"
            is ScopeEnded -> "scopeEnded"
            is DeadlinePassed -> "deadline"
            End.PeerFinished -> "peerFinished"
            is End.PeerClosed -> "peerClosed"
            is End.PeerReset -> "peerReset"
            End.WeFinished -> "weFinished"
            is End.WeClosed -> "weClosed"
            is End.WeReset -> "weReset"
            is End.Lost -> "lost"
            is End -> "broke"
            else -> "other"
        },
        if (this is End.Threw) "Threw(${cause.asDynamic().name}: ${cause.asDynamic().message}; ${cause.asDynamic().code})" else toString(),
    )

/** A promise for [block] that [signal] cancels: the promise rejects with an Error named AbortError, as Node's own APIs do. */
internal fun <T> cancellable(
    signal: AbortSignal?,
    block: suspend () -> T,
): Promise<T> {
    lateinit var job: Job
    val listener = { job.cancel() }
    val promise =
        jobs.promise {
            job = coroutineContext[Job]!!
            try {
                if (signal != null) {
                    if (signal.aborted) throw CancellationException("aborted")
                    signal.addEventListener("abort", listener)
                }
                block()
            } catch (e: CancellationException) {
                throw abortError()
            } finally {
                signal?.removeEventListener("abort", listener)
            }
        }
    return promise
}

private fun abortError(): Throwable {
    val e: dynamic = js("new Error('The operation was aborted')")
    e.name = "AbortError"
    return e.unsafeCast<Throwable>()
}
