@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalContracts::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// TCP (and TLS) opens on an owner (`ConnectionScope`): `connectTcp` and `bindTcp`, each in three forms. The plain form answers the
// connection or the server, which ends with the owner (or at once through its own `close(how)` / `stopAccepting()`); the block
// form on the owner runs a block on it and ends it with the block; the block form with no owner makes one for the block. There
// is no plain form without an owner: it would be open for ever. TLS, the TCP options and a test's network are typed parameters (`tls`, `options`, `reach`), not part of the config.

/**
 * Connects to [to] with [config] (TLS when [tls] is a [TlsConfig]) and answers the connection, which belongs to
 * this owner: it ends with the owner's shutdown, or earlier through [close] with a [Shutdown], and a connection that ended by
 * itself (the peer closed it, an error) leaves the owner too. Or answers why there is none: [com.ditchoom.transport.Unreachable]
 * (refused, no route, no such name, no answer within [TransportConfig.connectTimeout], a handshake that failed),
 * [com.ditchoom.transport.Untrusted] (the certificate), [com.ditchoom.transport.NoCommonProtocol] (the server took none of the
 * offered ALPN protocols), or [com.ditchoom.transport.ScopeEnded] (this owner began to end, so nothing was dialled). Only a
 * cancellation raises. [onThrow] is what a throw out of the connection's frame callback or handler does, unless the open says otherwise.
 *
 * ```
 * connectionScope {
 *     val connection = connectTcp(Dial("example.com", 7000)).orReturn { return it }
 * }
 * ```
 */
suspend fun ConnectionScope.connectTcp(
    to: Dial,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
): Outcome<TcpConnection> {
    // Before anything is dialled: no name is resolved, no socket opened, no interceptor asked.
    refusal()?.let { return Outcome.failed(it) }
    return TcpConnection
        .connect(
            to,
            config,
            tls,
            options,
            reach,
        ).fold({ connection -> holding(connection, onThrow) }, { Outcome.failed(it) })
}

/**
 * [connectTcp] on this owner, then [block] with the connection as its receiver. When [block] ends the connection ends: gracefully
 * after a return (this waits for it, within [Shutdown.Graceful]'s default limit), gracefully in the background after a
 * cancellation (the caller leaves at once), and as [onThrow] says after a throw (which goes on to the caller): a reset with no
 * close_notify for [OnThrow.Cut], a graceful close for [OnThrow.Finish]. The failure is only the connect's; [block] did not run
 * then. What [block] answers is its own value, never flattened into the result.
 *
 * ```
 * connectionScope {
 *     connectTcp(Dial("example.com", 7000)) { write("HELLO\n", LineCodec) }.orReturn { return log(it) }
 * }
 * ```
 */
suspend fun <R> ConnectionScope.connectTcp(
    to: Dial,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectTcp(to, config, onThrow, tls, options, reach).fold({ connection -> Outcome.ok(connection.ran(block)) }, {
        Outcome.failed(it)
    })
}

/**
 * [connectTcp] for [block] with no owner to name: the connection ends when [block] does, as the block form says. It is held by
 * the process-wide standalone owner, which nothing ends, so the connection leaves it when it ends and a connect costs no
 * owner of its own (a fresh owner's registry is 12 KB a connect). Use [connectionScope] where a group must end together.
 */
suspend fun <R> connectTcp(
    to: Dial,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    tls: ClientTls = ClientTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return standalone.connectTcp(to, config, onThrow, tls, options, reach, block)
}

/** How a connection's block ended. */
private enum class BlockEnding { Returned, Cancelled, Threw }

/** Runs [block] as this connection's block: when it ends, the connection ends as the doc of the block form says. */
private suspend fun <R> TcpConnection.ran(block: @IoDsl suspend TcpConnection.() -> R): R {
    var ending = BlockEnding.Cancelled
    var thrown: Throwable? = null
    try {
        return block().also { ending = BlockEnding.Returned }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        ending = BlockEnding.Threw
        thrown = t
        throw t
    } finally {
        when (ending) {
            // The caller leaves at once; the goodbye goes on in the background, bounded by the platform's own limit.
            BlockEnding.Returned, BlockEnding.Cancelled -> endedByBlock()
            BlockEnding.Threw -> throwEnded(thrown!!)
        }
    }
}

/** The block returned or was cancelled: a graceful end. */
private suspend fun TcpConnection.endedByBlock() {
    val owned = (scopedReads as? com.ditchoom.tcp.TcpReads)?.ownership as? OwnedTcp
    if (owned != null) owned.askClose(CloseAsker.App) else close()
}

/** The block threw [t]: the connection ends as its [OnThrow] says. Never suspends: a cut is a reset, a finish is a background close. */
private fun TcpConnection.throwEnded(thrown: Throwable) {
    // Reached from the `finally` of the block, which holds the throwable: the owner's end is its own, as the throw leaves.
    val owned = (scopedReads as? com.ditchoom.tcp.TcpReads)?.ownership as? OwnedTcp
    if (owned != null) owned.handlerThrew(thrown) else abort()
}

/**
 * Binds a TCP server at [at] ([BindTo.Ephemeral] takes any free port, read [TcpListener.port]; [backlog] is how many
 * unaccepted connections the system queues) and answers it, or why nothing is bound: [com.ditchoom.transport.NotBound], or
 * [com.ditchoom.transport.ScopeEnded] when this owner began to end. [config], [options] and [tls] apply to every accepted connection; with
 * a [TlsServerConfig] as `tls` each completes a TLS handshake first, and a platform that cannot answers `NotBound` with
 * [com.ditchoom.transport.ConnectionFailureReason.TlsIdentityUnusable]. The server and, unless `serve` picks a group for them, the
 * connections it accepts belong to this owner: its shutdown stops accepting and ends them.
 *
 * ```
 * connectionScope {
 *     val server = bindTcp(BindTo.Ephemeral).orReturn { return it }
 *     server.serve { receiveEach(LineCodec) { line -> send(line.uppercase(), LineCodec) } }
 * }
 * ```
 */
suspend fun ConnectionScope.bindTcp(
    at: BindTo,
    config: TransportConfig = this.config,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = this.onThrow,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
): Outcome<TcpListener> =
    bindOn(
        com.ditchoom.transport.DescriptorBudget.Process,
        at,
        TcpConfig.server(disclosedThrough(reach, config), tls, options),
        reach,
        backlog,
        onThrow,
    )

/**
 * [bindTcp] on this owner, then [block] with the server as its receiver; the server stops accepting when [block] ends. Answers
 * [block]'s value, or why nothing was bound.
 *
 * ```
 * connectionScope {
 *     bindTcp(BindTo.anyAddress(Port(7000))) { serve { receiveEach(LineCodec) { line -> send(line.uppercase(), LineCodec) } } }
 * }
 * ```
 */
suspend fun <R> ConnectionScope.bindTcp(
    at: BindTo,
    config: TransportConfig = this.config,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = this.onThrow,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return bindTcp(at, config, backlog, onThrow, tls, options, reach).fold(
        { server ->
            try {
                Outcome.ok(server.block())
            } finally {
                withContext(NonCancellable) { server.stopAccepting() }
            }
        },
        { Outcome.failed(it) },
    )
}

/** [bindTcp] with an owner of its own for [block]: the server and its connections end when [block] does. */
suspend fun <R> bindTcp(
    at: BindTo,
    config: TransportConfig = TransportConfig.Default,
    backlog: Backlog = Backlog.OsDefault,
    onThrow: OnThrow = OnThrow.Cut,
    tls: ServerTls = ServerTls.Plaintext,
    options: TcpOptions = TcpOptions.Default,
    reach: Reach = Reach.Os,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    return connectionScope(config, onThrow) { bindTcp(at, config, backlog, onThrow, tls, options, reach, block) }
}
