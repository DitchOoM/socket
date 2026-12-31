@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The system makes an identity when its trust service answers, which on a machine short of everything took a minute, and nothing interrupts
 * that call. Here it does not answer until the test lets it: whoever waits for it leaves at a limit or a cancel all the same.
 */
class AppleIdentityAskedTests {
    private val limit = 5.seconds
    private val dial = Dial(LOOPBACK_V4, 1)
    private val identity = testServerIdentity()

    /** Security.framework that is asked and answers nothing before [answers]. */
    private class Silent : AsksSecurity {
        val asked = CompletableDeferred<Unit>()
        val answers = CompletableDeferred<Unit>()

        override fun ask(make: () -> Any): Any {
            asked.complete(Unit)
            return runBlocking { answers.await() }
        }
    }

    /** What [call] threw once the system was asked and then [end] happened, all before the system answers. */
    private fun endsBeforeTheAnswer(
        call: suspend (HandClock, AsksSecurity) -> Unit,
        end: suspend (HandClock, Job) -> Unit,
    ): Throwable {
        var thrown: Throwable? = null
        runTest(timeout = 10.seconds) {
            val clock = HandClock()
            val security = Silent()
            val calling = CoroutineScope(Dispatchers.Default).async { runCatching { call(clock, security) } }
            try {
                security.asked.await()
                end(clock, calling)
                calling.join()
                thrown = calling.getCompletionExceptionOrNull() ?: calling.await().exceptionOrNull()
            } finally {
                security.answers.complete(Unit)
            }
        }
        return checkNotNull(thrown) { "it ended with no failure" }
    }

    private suspend fun passTheLimit(clock: HandClock) {
        while (clock.sleeps.receive().raw != limit.inWholeNanoseconds) Unit
        clock.advance(limit)
    }

    private suspend fun connect(
        clock: HandClock,
        security: AsksSecurity,
    ) {
        val tls = TlsConfig.Insecure.withClientIdentity(identity)
        val config = TcpConfig.client(clock.config().withConnectTimeout(limit), tls = tls)
        NWTcpConnection(config, NetworkBinding.DefaultRoute, TrustAnchors.System, security).open(dial)
    }

    private suspend fun bind(
        clock: HandClock,
        security: AsksSecurity,
    ) {
        AppleServerTls.of(TlsServerConfig.of(identity), clock, limit, security)
    }

    @Test
    fun aConnectWhoseIdentityIsNotMadeEndsAtItsTimeout() {
        val thrown = endsBeforeTheAnswer(::connect) { clock, _ -> passTheLimit(clock) }
        val timeout = assertIs<TransportFailure.Timeout.Connect>(assertIs<TransportException>(thrown).failure)
        assertEquals(limit, timeout.deadline)
        assertEquals(Dialed.Target(dial), timeout.dialed)
    }

    @Test
    fun aBindWhoseIdentityIsNotMadeEndsAtItsTimeoutAndSaysWhoWasSilent() {
        val thrown = endsBeforeTheAnswer(::bind) { clock, _ -> passTheLimit(clock) }
        val fault = assertIs<TlsFault.IdentityNotMade>(assertIs<TransportException>(thrown).failure)
        assertTrue("Security.framework" in fault.description, fault.description)
    }

    @Test
    fun aCancelledConnectLeavesBeforeTheAnswer() {
        assertIs<CancellationException>(endsBeforeTheAnswer(::connect) { _, calling -> calling.cancel() })
    }

    @Test
    fun aCancelledBindLeavesBeforeTheAnswer() {
        assertIs<CancellationException>(endsBeforeTheAnswer(::bind) { _, calling -> calling.cancel() })
    }
}
