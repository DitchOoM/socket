@file:OptIn(
    ExperimentalHttpApi::class,
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.tcp.orders

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.http.client.send
import com.ditchoom.io.testkit.calls
import com.ditchoom.io.testkit.turns
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.Ends
import com.ditchoom.sansio.testkit.orders.OrdersRun
import com.ditchoom.sansio.testkit.orders.Time
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import com.ditchoom.tcp.Reach
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.conscrypt.Conscrypt
import kotlin.test.Test

/**
 * Two GETs of an HTTP client over the library's TLS, with real engines in memory, whose server closes each connection some time after an
 * answer. In every order of the server's close, the calls and the turns of the client's own coroutines both calls are answered: a GET may be
 * sent again, and the server never refused one.
 */
class SafeCallsOverTlsOrdersTest {
    internal fun world(
        kind: TlsKind,
        connection: World.(TlsPeer) -> Unit = {},
    ): World.() -> Unit =
        {
            // The client's own limits are not what this asks about: a server that is late is cut for it, and rightly.
            time = Time.WhenAllIsQuiet
            val turns = turns()
            val net =
                TlsInAWorld(this, turns, kind) { peer ->
                    connection(peer)
                    val n = peer.number
                    var answered = 0
                    val asked = { peer.text.split("GET ").size - 1 }
                    for (i in 1..2) {
                        comes("the server answers request $i on connection $n", whenever = { asked() >= i && answered == i - 1 }) {
                            answered++
                            peer.says("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
                        }
                    }
                    may("the server closes connection $n", whenever = { answered > 0 && asked() == answered }, ends = Ends.OnThePeersSide) {
                        // What is asked after this is never answered here.
                        answered = Int.MAX_VALUE
                        peer.closes()
                    }
                }
            val config = TransportConfig.Default.withClocks(net.clocks).withEndWork(turns)
            val owner = ConnectionScope(CoroutineScope(SupervisorJob() + turns), config)
            val http = owner.httpClientOn(HttpSettings.Default.withDispatcher(turns), Reach.Through(net))
            val failures = ArrayList<String>()

            fun get(
                name: String,
                whenever: () -> Boolean,
            ) = calls(name, turns, whenever) {
                when (val result = http.send(HttpRequest.of(Method.Get, "https://localhost/"), Bodies.Text)) {
                    is HttpResult.Success -> Outcome.ok(result.value)
                    else -> Outcome.ok("$result".also { failures += it })
                }
            }
            val first = get("the first GET") { true }
            get("the second GET") { first.isAnswered }
            always("a GET is answered") { failures.isEmpty() || throw AssertionError("a GET failed: $failures") }
            lastly { CoroutineScope(turns + CoroutineName("the shutdown")).launch { http.shutdown(Shutdown.Immediate).let { } } }
        }

    private fun every(kind: TlsKind): OrdersRun = everyOrder(Effort.Default.withRuns(300).withSamples(50), world(kind))

    /** Who still says that the server's direction is open once our engine has read its close. */
    @Test
    fun whoHoldsTheServersClose() {
        for (kind in listOf(TlsKind("TLSv1.2"), TlsKind("TLSv1.3"))) {
            val run =
                everyOrder(
                    Effort.Default.withRuns(100).withSamples(0),
                    world(kind) { peer ->
                        oneFact("the server has closed connection ${peer.number}") {
                            holder("the TLS engine") { peer.oursEngine.isInboundDone }
                            holder("TlsRecords") { !peer.recordsSayOpen }
                            holder("the pump") { peer.pumpTold }
                        }
                    },
                )
            println("$kind: ${run.disagreements.joinToString("\n")}")
        }
    }

    @Test
    fun onTls12() = every(TlsKind("TLSv1.2")).let { }

    @Test
    fun onTls13() = every(TlsKind("TLSv1.3")).let { }

    @Test
    fun onConscrypt() = every(TlsKind("TLSv1.3", Conscrypt.newProvider())).let { }
}
