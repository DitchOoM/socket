@file:Suppress("unused", "UNUSED_PARAMETER", "UNUSED_VARIABLE", "ktlint:standard:backing-property-naming")
@file:OptIn(
    InternalIoApi::class,
    ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.quic.InternalQuicApi::class,
)

// The call shapes of the final design, compiled. What must NOT compile is listed at the end (checked by hand).

package com.ditchoom.scopesketch

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.Authority
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

private fun log(any: Any?) = Unit

private suspend fun relay(
    a: TcpConnection,
    b: TcpConnection,
) = Unit

// 1. Block form with no owner: makes its own.
suspend fun oneConnection(hello: ReadBuffer): Outcome<Unit> =
    connectTcp("example.com", 7000) {
        write(hello).orReturn { return@connectTcp }
    }

// 2. Inside a scope: the plain form is allowed, the block form picks the scope's overload.
suspend fun inAScope(
    hello: ReadBuffer,
    tls: TransportConfig,
): Unit =
    connectionScope {
        val a: TcpConnection = connectTcp("a.example", 7000).orReturn { return@connectionScope }
        val b: TcpConnection = connectTcp("b.example", 443, tls).orReturn { return@connectionScope }
        coroutineScope {
            launch { connectTcp("c.example", 7000).orReturn { return@launch } }
        }
        // A connection's block can open on the owner: no DslMarker on ConnectionScope.
        val _ =
            connectTcp("d.example", 7000) {
                val to = connectTcp("e.example", 7000).orReturn { return@connectTcp }
                relay(this, to)
            }
        val report = shutdown(Shutdown.Graceful(within = 5.seconds)) // safe from inside the block
        if (report !== ShutdownReport.Clean) log(report)
    }

// 3. A stored owner (Android service, pool, client object).
class ChatService(
    lifecycleScope: CoroutineScope,
) {
    private val net = ConnectionScope(lifecycleScope)

    suspend fun open(): Outcome<TcpConnection> = net.connectTcp("broker.example.com", 8883)

    suspend fun signOut() {
        when (val report = net.shutdown(Shutdown.Graceful(5.seconds))) {
            ShutdownReport.Clean -> Unit
            is ShutdownReport.Incomplete ->
                for (u in report.unfinished) {
                    when (u) {
                        is TcpUnfinished -> log("${u.notSent} never left")
                        is QuicUnfinished -> u.streams.forEach { log(it.acked) }
                        is HttpUnfinished -> u.requests.filterIsInstance<RequestUnfinished.NotSent>().forEach { log(it.id) }
                        else -> log(u.why)
                    }
                }
        }
        val again: Outcome<TcpConnection> = net.connectTcp("broker.example.com", 8883) // Outcome.failed(ScopeEnded)
    }
}

// 4. Helpers take the owner as receiver.
suspend fun ConnectionScope.openBoth(): Outcome<Pair<TcpConnection, TcpConnection>> {
    val a = connectTcp("a.example", 7000).orReturn { return Outcome.failed(it) }
    val b = connectTcp("b.example", 7000).orReturn { return Outcome.failed(it) }
    return Outcome.ok(a to b)
}

// 5. Nested scopes and named groups.
suspend fun nested(): Unit =
    connectionScope {
        val outer = this
        connectionScope {
            val _ = connectTcp("a.example", 7000) // the innermost owner
            val _ = outer.connectTcp("b.example", 7000) // the outer one, by name
        }
        val web = group(onThrow = OnThrow.Finish)
        val _ = web.connectTcp("c.example", 7000)
    }

// 6. A server handler opens upstream connections with the block form: they end with the handler.
suspend fun proxy(): Outcome<Unit> =
    bindTcp(7000) {
        serve { connectTcp("upstream.example", 7000) { relay(this@serve, this) } }
    }

// 7. Rolling deploy: groups chosen at accept, stop accepting, drain over time.
suspend fun rollingDeploy(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    pleaseMove: ReadBuffer,
    awaitSigterm: suspend () -> Unit,
): Unit =
    connectionScope {
        val web = group()
        val lines = List(10) { group() }
        val h3 = web.bindHttp3(engine, tls, port = 443) { }.orReturn { return@connectionScope log(it) }
        val tcp = bindTcp(7000).orReturn { return@connectionScope log(it) }
        coroutineScope {
            launch {
                tcp.serve(group = { lines[(it.number % 10).toInt()] }, onDrain = { write(pleaseMove) }) { }
            }
            awaitSigterm()
            h3.stopAccepting()
            tcp.stopAccepting()
            launch { web.shutdown(Shutdown.Graceful(30.seconds)) }
            for (g in lines) g.drain(over = 30.seconds, each = Shutdown.Graceful(30.seconds))
        }
    }

// 8. QUIC: stream throw policy, cancel resets after delivery, connection close shapes.
suspend fun quic(
    engine: QuicEngine,
    alpn: Alpn,
): Outcome<Unit> =
    connectQuic(engine, "example.com", 443, alpn) {
        val _ = openStream(onThrow = StreamOnThrow.CutConnection) { }
        handleStreams(onThrow = OnThrow.Cut) { }
        val _ = close(Shutdown.Immediate)
    }

// 9. HTTP/1.1+2 pool and HTTP/3 on one owner.
suspend fun clients(
    transport: Transport,
    engine: QuicEngine,
): Unit =
    connectionScope {
        val http = http(transport, Authority("example.com"))
        val h3 = connectHttp3(engine, "example.com").orReturn { return@connectionScope }
        val _ = http.shutdown()
    }

// 10. Datagram link with the owner's config.
suspend fun link(local: PeerKey): Unit =
    connectionScope(TransportConfig.Default) {
        val _ = openDatagramLink(local) { maxPayload(local) }
        val _ = connectWebTransport("https://example.com/wt") { }
    }

// Must not compile (checked by hand with a scratch file, see the design note §1):
//   suspend fun noOwner() = connectTcp("example.com", 7000)            // no value passed for parameter 'block'
//   suspend fun noOwner2() = bindTcp(7000)                             // the same
//   class Bad(val s: ConnectionScope) { fun x() = s.connectTcp(..) }   // suspend call outside a coroutine
