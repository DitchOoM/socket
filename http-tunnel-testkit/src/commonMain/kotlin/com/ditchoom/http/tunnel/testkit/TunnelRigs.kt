package com.ditchoom.http.tunnel.testkit

import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.Http1Tunnels
import com.ditchoom.http.tunnel.Http2Tunnels
import com.ditchoom.http.tunnel.TunnelOpener
import com.ditchoom.http.tunnel.TunnelRequest
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.outcome.Value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin

/** One tunnel under test: the [opener] a caller uses, the scripted [peer] it talks to, and the [request] that opens a tunnel. */
@ExperimentalHttpApi
@ExperimentalIoApi
public class TunnelRig(
    public val opener: TunnelOpener,
    public val peer: TunnelPeer,
    public val request: TunnelRequest,
)

/** What every rig asks for: a WebSocket upgrade (HTTP/1.1) or an extended CONNECT with `:protocol websocket` (HTTP/2) of `/chat`. */
@ExperimentalHttpApi
internal val ChatRequest: TunnelRequest =
    TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)

/** Rigs of [Http1Tunnels] against an [Http1Peer], one fresh scripted connection each. */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http1TunnelRigs : ContractFactory<TunnelRig> {
    private val scopes = ArrayList<Job>()

    override suspend fun create(): TunnelRig {
        val link = ScriptedLink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope.coroutineContext[Job]!!
        return TunnelRig(Http1Tunnels(ScriptedTransport(link), scope), Http1Peer(link, scope), ChatRequest)
    }

    override suspend fun dispose() {
        scopes.forEach { it.cancelAndJoin() }
        scopes.clear()
    }
}

/** Where a rig's sessions and scripted peers run. */
public sealed interface RigScope {
    /** A scope of its own on `Dispatchers.Default`, real time: what the contract suites use. */
    public data object Own : RigScope

    /** [scope]: a test that drives time itself passes its test scope, so the session, the peer and every timer of the tunnel run on virtual time. */
    @Value
    public class In(
        public val scope: CoroutineScope,
    ) : RigScope
}

/**
 * Rigs of [Http2Tunnels] against an [Http2Peer] that enables extended CONNECT, one fresh scripted connection each. [window] is the
 * initial stream window the peer's SETTINGS give, [policy] the tunnel's write policy and goodbye bound, [where] where it all runs.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http2TunnelRigs(
    private val connect: ConnectSetting = ConnectSetting.Advertised,
    private val window: PeerWindow = PeerWindow.Default,
    private val policy: Deadline = Deadline.UntilClosed,
    private val where: RigScope = RigScope.Own,
) : ContractFactory<TunnelRig> {
    private val scopes = ArrayList<Job>()

    override suspend fun create(): TunnelRig {
        val link = ScriptedLink()
        val scope =
            when (where) {
                RigScope.Own -> CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it.coroutineContext[Job]!! }
                is RigScope.In -> where.scope
            }
        return TunnelRig(
            Http2Tunnels(ScriptedTransport(link), scope, policy = policy),
            Http2Peer(link, scope, connect, window),
            ChatRequest,
        )
    }

    override suspend fun dispose() {
        scopes.forEach { it.cancelAndJoin() }
        scopes.clear()
    }
}
