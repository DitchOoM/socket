package com.ditchoom.tcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Which connections a test's server accepted, from which remote port and when, next to what the test's
 * own client did — so a server-side failure can say whether the peer it failed on was this test's client.
 *
 * Why: `DataIntegrityTests.nullBytesInData` once failed on the iOS simulator because the server read
 * end-of-stream within 6 ms, with four suites running on the host. The host's network stack is shared
 * by everything on it, the simulator included, and some tests elsewhere connect to a port they believe
 * is closed and then close at once (see [REFUSED_PORT]). When that port is this server's, the server
 * accepts the stranger first and reads its end-of-stream — the same 6 ms signature. Nothing recorded
 * which peer the server had accepted, so the run could not tell the two apart.
 *
 * Cheap on the passing path: a port lookup and one short timestamped line per accepted connection and
 * per client step, a handful per test, none of it on the data path. The remote port is read at accept
 * time because it is gone once the connection ends (an Apple socket reports -1 after end-of-stream).
 * The verdict, which may wait for the client to register, is composed only when a handler throws. A connection is known by its
 * ports at both ends: the kernel may give a closed stranger's local port at once to this test's client on its way to another server.
 */
internal class AcceptLog {
    private val origin = TimeSource.Monotonic.markNow()
    private val lock = Mutex()
    private val lines = mutableListOf<String>()
    private val clientPorts = CompletableDeferred<Ports>()
    private var accepted = 0

    /** The two ports of one connection, as its client has them. A connection answers no address; every one here is on this host. */
    private data class Ports(
        val client: ConnectionPort,
        val server: ConnectionPort,
    )

    private fun at() = "+${origin.elapsedNow()}"

    /** Registers this test's own client, after its `open()`. */
    suspend fun client(socket: TcpEngine) {
        val ports = Ports(client = socket.localPort(), server = socket.remotePort())
        lock.withLock { lines += "${at()} this test's client connected from local port ${ports.client} to ${ports.server}; $socket" }
        clientPorts.complete(ports)
    }

    /** [client] for a connection an app holds. */
    suspend fun client(socket: TcpConnection) = client(socket.engine)

    /** A step of this test's client, e.g. "wrote 10 bytes", in the same timeline. */
    suspend fun note(what: String) {
        lock.withLock { lines += "${at()} $what" }
    }

    /** Runs [handle] on an accepted [socket]; if it throws, rethrows with this log as the message. */
    suspend fun <R> serve(
        socket: TcpEngine,
        handle: suspend () -> R,
    ): R {
        val ports = Ports(client = socket.remotePort(), server = socket.localPort())
        val number =
            lock.withLock {
                (++accepted).also {
                    lines +=
                        "${at()} server accepted #$it from remote port ${ports.client} on ${ports.server}; $socket"
                }
            }
        try {
            return handle()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            lock.withLock { lines += "${at()} server handler for #$number threw ${e::class.simpleName}: ${e.message}" }
            throw AssertionError(describe(number, ports), e)
        }
    }

    /** [serve] for a connection an app holds. */
    suspend fun <R> serve(
        socket: TcpConnection,
        handle: suspend () -> R,
    ): R = serve(socket.engine, handle)

    /** The log so far, for an assertion message on the client side. */
    suspend fun describe(): String = lock.withLock { lines.joinToString("\n  ", prefix = "accept log:\n  ") }

    private suspend fun describe(
        failed: Int,
        accepted: Ports,
    ): String {
        // Failure path only: the client may register a moment after the server already failed.
        val ours = withTimeoutOrNull(2.seconds) { clientPorts.await() }
        val verdict =
            when {
                ours == null -> "this test's client never registered, so whose connection #$failed was is unknown"
                ours == accepted -> "#$failed IS this test's client (remote port ${accepted.client})"
                else ->
                    "#$failed is NOT this test's client (remote port ${accepted.client} on ${accepted.server}, " +
                        "ours is ${ours.client} to ${ours.server}): another socket on this host " +
                        "connected to this server's port"
            }
        return "server handler failed on accepted connection #$failed — $verdict\n  ${describe()}"
    }
}

/** [serveEach], with every accepted socket and any handler failure recorded in [log]. */
@kotlin.jvm.JvmName("serveEachEngineLogged")
internal suspend fun Flow<TcpEngine>.serveEach(
    log: AcceptLog,
    handle: suspend (TcpEngine) -> Unit,
) = serveEach { client -> log.serve(client) { handle(client) } }

/** [serveEach] for the connections of an owner's listener. */
@kotlin.jvm.JvmName("serveEachConnection")
internal suspend fun Flow<TcpConnection>.serveEach(
    log: AcceptLog,
    handle: suspend (TcpConnection) -> Unit,
) = serveEach { client -> log.serve(client) { handle(client) } }
