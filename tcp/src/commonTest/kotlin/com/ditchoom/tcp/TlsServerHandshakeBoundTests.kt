@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server's TLS handshake is bounded as a whole, on the config's clock, whatever arrives meanwhile, and its slot is free again after
 * that. The clock is held, so no real time passes between the bytes and the budget is crossed only by the test moving the clock.
 * Run by the platforms whose server reads that clock (the JVM, Linux and Apple; Node's handshake timeout is its own timer).
 */
internal suspend fun CoroutineScope.aHandshakeUnderWayEndsAtTheBudgetAndTheNextClientIsServed(site: kotlin.reflect.KClass<*>) {
    val clock = HandClock()
    val budget = 5.seconds
    val events = ServerEvents()
    val config =
        clock
            .config()
            .leaked()
            .withConnectTimeout(budget)
            .observe(AllLayers.Info, events.observer)
    withTlsServer(site, config = config) { port ->
        clock.forgetSleeps()
        val slowClient = connectRawTcpPeer(port)
        // The handshake is under way when something sleeps until the budget; from then on the only clock in play is the test's.
        do {
            val armed = clock.sleeps.receive()
        } while (armed.raw != budget.inWholeNanoseconds)
        // The start of a hello, a second of the clock for each byte: the fifth is the budget.
        val header = byteArrayOf(0x16, 0x03, 0x01, 0x10, 0x00)
        for (byte in header) {
            slowClient.write(byteArrayOf(byte))
            clock.advance(1.seconds)
        }
        val refusal = events.next<HandshakeRefused>()
        val failure = assertIs<TransportException>(refusal.failure).failure
        assertEquals(budget, assertIs<TlsFault.HandshakeTimedOut>(failure).limit)
        slowClient.close()
        // The slot is free again and the listener goes on: the next client is served.
        connectTcp(
            Dial("127.0.0.1", port),
            TcpConfig.client(TransportConfig.Default.leaked().withConnectTimeout(10.seconds), tls = TlsConfig.Insecure),
        ) {
            write { writeText("ping") }.orThrow()
            assertEquals("ping", readString(deadline = 5.seconds))
        }.orReturn { error("no connection: $it") }
    }
}
