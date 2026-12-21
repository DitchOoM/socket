@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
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
import com.ditchoom.http.h2.server.Http2Security
import com.ditchoom.http.h2.server.Http2ServerExchange
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.tunnel.H2ServedTunnelStream
import com.ditchoom.http.tunnel.Http2Tunnels
import com.ditchoom.http.tunnel.TunnelRequest
import com.ditchoom.http.tunnel.acceptTunnel
import com.ditchoom.io.BidiStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.sansio.Fields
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
) : ContractFactory<TunnelRig> {
    private val scopes = ArrayList<Job>()
    private val peers = ArrayList<ServedTunnelPeer>()

    override suspend fun create(): TunnelRig {
        val peer = ServedTunnelPeer()
        peers += peer
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        peer.ownedBy(owner)
        val server =
            owner
                .bindHttp2(
                    Http2Security.Cleartext,
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    Http2ServerOptions.Default
                        .withSettings(settings)
                        .withReadPolicy(policy)
                        .withWritePolicy(policy),
                ) { peer.handle(this) }
                .fold({ it }, { throw AssertionError("the server did not bind: $it") })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope.coroutineContext[Job]!!
        val transport = TcpConnection.transport(Dial("127.0.0.1", server.port), TransportConfig.Default)
        val request =
            TunnelRequest.Upgrade(Authority("127.0.0.1:${server.port}"), RequestTarget("/chat"), ProtocolName.WebSocket, Scheme.Http)
        return TunnelRig(Http2Tunnels(transport, scope, policy = policy), peer, request)
    }

    override suspend fun dispose() {
        peers.forEach { it.end() }
        peers.clear()
        scopes.forEach { it.cancelAndJoin() }
        scopes.clear()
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
