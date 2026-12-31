@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.h2.ExtendedConnectUse
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.tunnel.H2ServedTunnelStream
import com.ditchoom.http.tunnel.Http2Tunnels
import com.ditchoom.http.tunnel.TunnelOpen
import com.ditchoom.http.tunnel.TunnelOpener
import com.ditchoom.http.tunnel.TunnelRefusal
import com.ditchoom.http.tunnel.TunnelRequest
import com.ditchoom.http.tunnel.TunnelStream
import com.ditchoom.http.tunnel.acceptTunnel
import com.ditchoom.io.BidiStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/**
 * Rigs of [Http2Tunnels] against OUR HTTP/2 server (`:http`'s `bindHttp2`, extended CONNECT on) over a loopback TCP listener, one fresh
 * server and connection each: the same [TunnelContract] the scripted [Http2Peer] runs, now with a real server on the other end. The
 * server is [Http2ServerOptions.Default] with [settings] and [policy].
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class ServedTunnelRigs(
    private val settings: H2ServerSettings = H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On),
    private val policy: Deadline = Deadline.UntilClosed,
    /** The config of a rig's server and client, made for each rig: a test that counts memory gives each its own factory. */
    private val config: () -> TransportConfig = { TransportConfig.Default },
) : ContractFactory<TunnelRig> {
    private val scopes = ArrayList<Job>()
    private val peers = ArrayList<ServedTunnelPeer>()
    private val openers = ArrayList<Letting>()

    override suspend fun create(): TunnelRig {
        val peer = ServedTunnelPeer()
        peers += peer
        val made = config()
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), made)
        peer.ownedBy(owner)
        val server =
            owner
                .bindHttp2(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    ServerTls.Plaintext,
                    Http2ServerOptions.Default
                        .withSettings(settings)
                        .withReadPolicy(policy)
                        .withWritePolicy(policy),
                ).fold({ it }, { throw AssertionError("the server did not bind: $it") })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope.coroutineContext[Job]!!
        scope.launch { server.serve { peer.handle(this) } }
        val transport = TcpConnection.transport(Dial("127.0.0.1", server.port), ClientTls.Plaintext, config = made)
        val request =
            TunnelRequest.Upgrade(Authority("127.0.0.1:${server.port}"), RequestTarget("/chat"), ProtocolName.WebSocket, Scheme.Http)
        val opener = Letting(Http2Tunnels(transport, scope, policy = policy))
        openers += opener
        return TunnelRig(opener, peer, request)
    }

    override suspend fun dispose() {
        // What the rig's tests opened and were refused is let go of, as an app's are; a stream's head is the stream's until then.
        openers.forEach { it.letGo() }
        openers.clear()
        peers.forEach { it.end() }
        peers.clear()
        scopes.forEach { it.cancelAndJoin() }
        scopes.clear()
    }
}

/** An opener that remembers what it handed out, so the rig can let go of it when the test is over. */
@ExperimentalHttpApi
@ExperimentalIoApi
private class Letting(
    private val inner: TunnelOpener,
) : TunnelOpener {
    private val streams = ArrayList<TunnelStream>()
    private val refusals = ArrayList<ResponseHead>()

    override suspend fun open(request: TunnelRequest): TunnelOpen =
        inner.open(request).also {
            when (it) {
                is TunnelOpen.Opened -> streams += it.stream
                is TunnelOpen.Refused -> {
                    val why = it.why
                    if (why is TunnelRefusal.Declined) refusals += why.head
                }
            }
        }

    override suspend fun close() = inner.close()

    fun letGo() {
        streams.forEach { it.abort() }
        streams.clear()
        refusals.forEach {
            val fields = it.fields
            if (fields is FieldList) fields.release()
        }
        refusals.clear()
    }
}

/**
 * The [TunnelPeer] of a served rig: the server's handler hands the first exchange to the test, which decides what becomes of it. What
 * [request] reports is the method-less summary the handler saw (the request's kind, target and authority).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedTunnelPeer : TunnelPeer {
    private sealed interface Decision {
        object Accept : Decision

        class Refuse(
            val status: Int,
        ) : Decision
    }

    private class Arrival(
        val decision: CompletableDeferred<Decision>,
    )

    private val arrived = CompletableDeferred<Arrival>()
    private val stream = CompletableDeferred<H2ServedTunnelStream>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var owner: ConnectionScope

    override var request: String = ""
        private set

    fun ownedBy(owner: ConnectionScope) {
        this.owner = owner
    }

    /** The server's handler: waits for the test's decision, then answers as it says. */
    suspend fun handle(exchange: Http2ServerExchange): Responded {
        request = "${exchange.kind} ${exchange.request.head.target} ${exchange.request.head.fields.size} fields"
        val decision = CompletableDeferred<Decision>()
        arrived.complete(Arrival(decision))
        return when (val chosen = decision.await()) {
            Decision.Accept ->
                exchange.acceptTunnel().fold(
                    { tunnel ->
                        stream.complete(tunnel)
                        tunnel.ended()
                    },
                    { why -> throw AssertionError("the tunnel was not accepted: $why") },
                )
            is Decision.Refuse -> exchange.respond(ResponseHead(Status(chosen.status), HttpVersion.Http2, Fields.Empty))
        }
    }

    override suspend fun accept(): BidiStream {
        arrived.await().decision.complete(Decision.Accept)
        @Suppress("LOST_ON_CANCEL") // The deferred keeps it, and the handler that made it waits for its end.
        return stream.await()
    }

    override suspend fun refuse(status: Int) {
        arrived.await().decision.complete(Decision.Refuse(status))
    }

    override fun reset(): Unit = stream.getCompleted().reset(H2StreamCode(H2Code.InternalError))

    override fun lose() {
        scope.launch { owner.shutdown(Shutdown.Immediate).let { } }
    }

    suspend fun end() {
        owner.shutdown(Shutdown.Immediate).let { }
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }
}
