@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)
package com.ditchoom.http.tunnel

import com.ditchoom.address.*
import com.ditchoom.http.*
import com.ditchoom.http.h2.*
import com.ditchoom.http.h2.client.*
import com.ditchoom.http.h2.server.*
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.*
import com.ditchoom.transport.*
import kotlinx.coroutines.*
import kotlin.test.*

class DebugTmpTest {
    @Test
    fun dbg() = inTest {
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default)
        val listener = owner.bindTcp(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), config = TransportConfig.Default, onThrow = owner.onThrow, tls = ServerTls.Plaintext).fold({ it }, { fail("$it") })
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        sc.launch { listener.serve(group = { owner }) {
            val tr = this.transport(TransportConfig.Default)
            val r = owner.serveHttp2(tr, Http2ServerOptions.Default.withSettings(H2ServerSettings.Default.withExtendedConnect(ExtendedConnectUse.On))) {
                println("DBG handler ${kind}"); respond(ResponseHead(Status(403), HttpVersion.Http2, Fields.Empty)) }
            println("DBG served " + r.fold({ it.toString() }, { "F $it" }))
        } }
        val server = object { val port = listener.port }
        val transport = TcpConnection.transport(Dial("127.0.0.1", server.port), TransportConfig.Default)
        val conn = owner.connectHttp2(transport, Origin.Http("127.0.0.1", server.port)).fold({ it }, { fail("conn $it") })
        val t = conn.tunnel(ExtendedConnect(ProtocolName.WebSocket, Scheme.Http, Authority("127.0.0.1:${server.port}"), RequestTarget("/chat"), Fields.Empty)).fold({ it }, { fail("tunnel $it") })
        println("DBG response " + t.response().fold({ it.head.status }, { "FAIL $it" }))
        owner.shutdown(Shutdown.Immediate)
    }
}
