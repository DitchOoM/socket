@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NoApplicationProtocolException
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.SocketReads
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.dialEnd
import com.ditchoom.transport.heldUntilReturned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Connects to [host]:[port] with [config] (TLS when [TransportConfig.withTls] set it) and answers the socket, which is the
 * caller's to [close][TcpConnection.close]; or why there is none: [Unreachable] (refused, no route, no such name, no answer
 * within [TransportConfig.connectTimeout], a handshake that failed), [Untrusted] (the certificate), or [NoCommonProtocol]
 * (the server took none of the offered ALPN protocols). Only a cancellation raises.
 *
 * ```
 * val socket = TcpConnection.connect("example.com", 7000).orReturn { return it }
 * ```
 */
@InternalSocketApi
suspend fun TcpConnection.Companion.connect(
    host: String,
    port: Int,
    config: TransportConfig = TransportConfig.Default,
): Outcome<TcpConnection> {
    val chain = config.interceptorChain
    // No interceptor: the dial itself, with no wrapper and no extra suspension.
    if (chain === Interceptors.None) return connectOnce(host, port, config)
    return DialOpen { connectOnce(host, port, config) }.through(chain, OpenCall(OpenKind.Dial, "tcp $host:$port", ReplaySafety.Safe))
}

/** One dial of [host]:[port], as [config]'s observer, if it has one, is told of it. */
private suspend fun connectOnce(
    host: String,
    port: Int,
    config: TransportConfig,
): Outcome<TcpConnection> =
    when (val watch = config.watch) {
        Watch.Off -> dial(host, port, config)
        is Watch.On -> observedDial(host, port, config, watch)
    }

/** [dial] with its phases, its summary and its end told to [watch]'s observer. */
private suspend fun observedDial(
    host: String,
    port: Int,
    config: TransportConfig,
    watch: Watch.On,
): Outcome<TcpConnection> {
    val recorder = ConnectRecorder(watch, LinkNames.next("tcp"), port, config.tls != null, config.clocks)
    // The connection's own place at the config's memory, when somebody observes [Buffers]; else the config's factory, untouched.
    val memory = BufferSeat.of(config.bufferFactory, watch, recorder.at)
    val seated = if (memory === config.bufferFactory) config else config.withBufferFactory(memory)
    // A cancel as the dial returns drops its answer: the connected socket is closed then.
    val answer =
        heldUntilReturned<TcpConnection, Outcome<TcpConnection>>({ it.close() }) { hold ->
            withContext(recorder) { dial(host, port, seated).also { dialed -> dialed.fold(hold) { } } }
        }
    val socket =
        answer.getOrElse { failure ->
            BufferSeat.finish(memory)
            return answer.also { recorder.failed(failure) }
        }
    recorder.connected(socket.tls)
    socket.scopedReads.let { if (it is SocketReads) it.observe(watch, recorder.at, config.slowStep) }
    return answer
}

private suspend fun dial(
    host: String,
    port: Int,
    config: TransportConfig,
): Outcome<TcpConnection> {
    val socket = config.allocateClient()
    try {
        socket.open(port, host)
    } catch (e: Throwable) {
        // Every platform's close finishes under a cancel (CloseUnderCancellationTests), so it needs no NonCancellable.
        socket.close()
        // A connect timeout inside open ends as a cancellation of its own; only the caller's cancellation leaves as one.
        if (e is CancellationException && !currentCoroutineContext().isActive) throw e
        return Outcome.failed(
            when (e) {
                is CancellationException -> Unreachable(ConnectionFailureReason.Timeout)
                is NoApplicationProtocolException -> NoCommonProtocol(e.offered)
                else -> dialEnd(e)
            },
        )
    }
    return Outcome.ok(socket)
}

/**
 * [connect], then [block] with the socket as its receiver; the socket closes when [block] returns, throws or is
 * cancelled. Answers [block]'s value, or why there was no connection: the failure is only ever the dial's, so a block
 * that returns an `End` answers `Outcome<End>`. What [block] throws reaches the caller as it is.
 *
 * ```
 * val end = TcpConnection.connect("example.com", 7000) {
 *     send("HELLO\n", LineCodec).orReturn { return@connect it }
 *     readEach { readInto(file) }
 * }.orReturn { why -> return log("no connection: $why") }
 * ```
 */
suspend fun <R> TcpConnection.Companion.connect(
    host: String,
    port: Int,
    config: TransportConfig = TransportConfig.Default,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R> {
    val socket = connect(host, port, config).orReturn { return Outcome.failed(it) }
    return try {
        Outcome.ok(socket.block())
    } finally {
        socket.close()
    }
}
