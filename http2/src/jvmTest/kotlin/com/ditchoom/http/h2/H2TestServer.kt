@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Status
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.testkit.view
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * An [H2Server] on a real loopback TCP listener, each accepted connection run by a sans-io [Session] through `transport` (the pump a
 * dialled connection uses). It answers every request, once the request has ended, with `METHOD path body`.
 */
internal class H2TestServer(
    private val settings: H2ServerSettings = H2ServerSettings.Default,
    /** Where each accepted connection's session keeps what its machine was offered and what it wrote ([Replaying.Off]: nowhere). */
    private val replaying: Replaying = Replaying.Off,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bound = CompletableDeferred<Int>()
    private val serving: Job =
        scope.launch {
            bindTcp(BindTo.Ephemeral, ServerTls.Plaintext) {
                bound.complete(port.number)
                serve {
                    val session = Session(Echo(settings), replaying)
                    session.runOn(transport(TransportConfig.Default))
                }
            }
        }
    val port: Int = runBlocking { withTimeout(10.seconds) { bound.await() } }

    override fun close() {
        scope.cancel()
    }

    private class Echo(
        private val settings: H2ServerSettings,
    ) : ProtocolSession {
        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = throw UnsupportedOperationException("a server has no calls to make again")

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            lateinit var server: H2Server
            server =
                H2Server(settings, HttpServerOptions.Default, BufferFactory.managed()) { request, stream ->
                    val line = request.method.toString() + " " + latin1(request.pathBytes())
                    val body = StringBuilder()
                    object : RequestEvents {
                        override fun piece(content: ByteSegments) {
                            val b = content.view()
                            while (b.hasRemaining()) body.append((b.readByte().toInt() and 0xFF).toChar())
                            content.close()
                        }

                        override fun contentEnded(
                            end: End,
                            trailers: Fields,
                        ) {
                            if (end !is End.PeerFinished) return
                            val text = "$line $body"
                            val head = responseHead(Status.Ok, "content-length" to text.length.toString(), "x-served-by" to "h2-server")
                            server.respond(stream, head, Once(text))
                        }

                        override fun ended(end: End) = server.handlerReturned(stream)
                    }
                }
            return server
        }

        override fun verdict(end: Failure): Failure = end
    }
}
