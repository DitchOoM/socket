@file:MustUseReturnValues
@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.LocalStall
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.dialEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/**
 * Connects to [to] with [tls] (a [TlsConfig] is completed first; clear text is [ClientTls.Plaintext], written out) and [config], and answers the socket, which is the
 * caller's to [close][TcpConnection.close]; or why there is none: [NotOpened] (refused, no route, no such name, no answer
 * within [TransportConfig.connectTimeout], a handshake that failed), [Untrusted] (the certificate), or [NoCommonProtocol]
 * (the server took none of the offered ALPN protocols). [options] are the socket's TCP options. Only a cancellation raises.
 *
 * ```kotlin skip="internal to the library"
 * val socket = TcpConnection.connect(Dial("example.com", 7000), TlsConfig.Default).orReturn { return Outcome.failed(it) }
 * ```
 */
@InternalSocketApi
suspend fun TcpConnection.Companion.connect(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions = TcpOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<TcpConnection, NotOpened> = connect(to, tls, options, config, Reach.Os)

/** [connect] with its socket from [reach]: the operating system's, or a test's network. */
@InternalSocketApi
suspend fun TcpConnection.Companion.connect(
    to: Dial,
    tls: ClientTls,
    options: TcpOptions,
    config: TransportConfig,
    reach: Reach,
): Outcome<TcpConnection, NotOpened> {
    val chain = config.interceptorChain
    val tcp = TcpConfig.client(disclosedThrough(reach, config), tls, options)
    // No interceptor: the dial itself, with no wrapper and no extra suspension.
    if (chain === Interceptors.None) return connectOnce(to, tcp, reach)
    return object : DialOpen<TcpConnection>(tcp.transport.releases) {
        override suspend fun open() = connectOnce(to, tcp, reach)

        override suspend fun release(value: TcpConnection) = value.abort()
    }.through(chain, OpenCall(OpenKind.Dial, OpenTarget.Dialing(to), ReplaySafety.Safe))
}

/** One dial of [to], as [config]'s observer, if it has one, is told of it. */
private suspend fun connectOnce(
    to: Dial,
    config: TcpConfig,
    reach: Reach,
): Outcome<TcpConnection, NotOpened> =
    when (val watch = config.watch) {
        Watch.Off -> dial(to, config, reach)
        is Watch.On -> observedDial(to, config, reach, watch)
    }

/** [dial] with its phases, its summary and its end told to [watch]'s observer. */
private suspend fun observedDial(
    to: Dial,
    config: TcpConfig,
    reach: Reach,
    watch: Watch.On,
): Outcome<TcpConnection, NotOpened> {
    val recorder = ConnectRecorder(watch, LinkNames.next("tcp"), to.primaryPort.number, config.tls != null, config.clocks)
    // The connection's own place at the config's memory, when somebody observes [Buffers]; else the config's factory, untouched.
    val memory = BufferSeat.of(config.bufferFactory, watch, recorder.at)
    val seated = if (memory === config.bufferFactory) config else config.withBufferFactory(memory)
    // A cancel as the dial returns drops its answer: the connected socket is closed then.
    val answer =
        heldUntilReturned<TcpConnection, Outcome<TcpConnection, NotOpened>>({ it.abort() }) { hold ->
            withContext(recorder) { dial(to, seated, reach).also { dialed -> dialed.fold({ hold(it) }) { } } }
        }
    val socket =
        answer.getOrElse { failure ->
            BufferSeat.finish(memory)
            return answer.also { recorder.failed(failure) }
        }
    recorder.connected(socket.tls)
    socket.scopedReads.let { if (it is TcpReads) it.observe(watch, recorder.at, Tcp, config.slowStep) }
    return answer
}

private suspend fun dial(
    to: Dial,
    config: TcpConfig,
    reach: Reach,
): Outcome<TcpConnection, NotOpened> =
    try {
        config.dialed(reach, to) { dialEnd(it, Dialed.Target(to)) }
    } catch (e: TransportException) {
        // A platform without sockets makes no connection that could be opened.
        Outcome.failed(dialEnd(e, Dialed.Target(to)))
    }

/**
 * This socket opened to [to], or [why] it is not, closed again. The one place where what a connect threw becomes its answer: only the
 * caller's own cancel leaves as a cancellation. One that nobody asked for would end the caller's coroutine without a word, so it is an
 * answer like any other failure.
 */
internal suspend inline fun TcpClientEngine.opened(
    to: Dial,
    why: (Throwable) -> NotOpened,
): Outcome<TcpConnection, NotOpened> {
    val connection =
        try {
            open(to)
            asConnection()
        } catch (e: Throwable) {
            // Every platform's close finishes under a cancel (CloseUnderCancellationTests), so it needs no NonCancellable.
            close()
            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            return Outcome.failed(why(e))
        }
    return Outcome.ok(connection)
}

/** What an engine throws when a connect outlasted its [limit]: a failure by its type, never a cancellation. */
internal fun connectTimedOut(
    limit: Duration,
    dialed: Dialed,
): TransportException = TransportException(TransportFailure.Timeout.Connect(limit, dialed, LocalStall.Unsupported))
