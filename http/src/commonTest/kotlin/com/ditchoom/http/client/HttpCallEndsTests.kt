@file:OptIn(com.ditchoom.io.InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.RequestTarget
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.OpenCase
import com.ditchoom.io.testkit.cancelledAtEveryStep
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * However a call ends, what it held goes back: its request's fields and content, its answer, and its place in the pool. Every row is a kind of
 * call; its caller is cancelled at every step the call takes, or the application's own code throws in it.
 */
class HttpCallEndsTests {
    private class Thrown : RuntimeException()

    /** Runs the attempt, waits, and runs it once more. */
    private object RunsAgain : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            delay(GAP)
            return attempt.run().also { delay(GAP) }
        }
    }

    private object ThrowsAfter : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            throw Thrown()
        }
    }

    /** Leaves its attempt when no answer has come after a while, and answers with nothing. */
    private object GivesUp : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            withTimeoutOrNull(GAP / 2) { attempt.run() }.let { }
            delay(GAP)
            throw Thrown()
        }
    }

    /** What the server says to each request after the one before was answered. */
    private enum class Server(
        vararg val says: String,
    ) {
        Answers("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok"),
        SendsOn(
            "HTTP/1.1 307 Temporary Redirect\r\nlocation: /y\r\ncontent-length: 2\r\n\r\nno",
            "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok",
        ),
        SendsOnLater(
            "HTTP/1.1 307 Temporary Redirect\r\nlocation: /y\r\nretry-after: 1\r\ncontent-length: 2\r\n\r\nno",
            "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok",
        ),
    }

    private enum class Row(
        val server: Server,
        val settings: (HttpSettings) -> HttpSettings = { it },
        val layer: (HttpClient) -> HttpOrigin = { it.at(PLAIN) },
        val call: suspend (HttpOrigin) -> Unit = { post(it) },
    ) {
        ACall(Server.Answers),
        ACallRunAgain(Server.Answers, layer = { it.at(PLAIN).intercept(RunsAgain) }),
        ACallWhoseInterceptorThrows(Server.Answers, layer = { it.at(PLAIN).intercept(ThrowsAfter) }),
        ACallWhoseInterceptorGivesUp(Server.Answers, layer = { it.at(PLAIN).intercept(GivesUp) }),
        ARedirect(Server.SendsOn),
        ARedirectThatWaits(Server.SendsOnLater),
        ARedirectRunAgain(Server.SendsOn, layer = { it.at(PLAIN).intercept(RunsAgain) }),
        ARedirectWhoseInterceptorThrows(Server.SendsOn, layer = { it.at(PLAIN).intercept(ThrowsAfter) }),
        AStageThatWaits(
            Server.Answers,
            settings = {
                it.withStage { request, next ->
                    delay(GAP)
                    next.send(request).also { delay(GAP) }
                }
            },
        ),
        AStageThatThrows(
            Server.SendsOn,
            settings = {
                it.withStage { request, next ->
                    if (request.url.target.text == "/y") throw Thrown()
                    next.send(request)
                }
            },
        ),
        AResponseLent(Server.Answers, call = { it.get(RequestTarget("/x")) { delay(GAP) }.let { } }),
        AResponseLentWhoseInterceptorThrows(
            Server.Answers,
            layer = { it.at(PLAIN).intercept(ThrowsAfter) },
            call = { it.get(RequestTarget("/x")) { delay(GAP) }.let { } },
        ),
        ;

        companion object {
            suspend fun post(on: HttpOrigin) = on.post(RequestTarget("/x"), HttpContent.of(Bodies.PlainText, "one"), Bodies.Text).let { }
        }
    }

    /** One client of one connection, and its server on [on]. The client ends after a minute, so what is held then was left by the call. */
    private class World(
        private val test: TestScope,
        private val on: CoroutineDispatcher,
        private val row: Row,
    ) {
        private val memory = CountedMemory()
        private val pool = PoolLimits.Default.withMaxConnections(1).withWait(Deadline.Within(10.seconds))
        val rig = ClientRig(memory = memory, settings = { row.settings(it.withPool(pool).withDispatcher(on)) })
        val target = row.layer(rig.http)
        private var permits = 0

        fun runs() {
            val scope = test.backgroundScope
            scope
                .launch(on) {
                    val links = ArrayList<Served>()
                    repeat(TURNS) {
                        delay(GAP)
                        while (rig.net(PLAIN).waiting > 0) links += Served(rig.link(PLAIN))
                        for (link in links) link.serve()
                    }
                }.let { }
            scope
                .launch(on) {
                    // The client's own clock is the test's: a wait of its own passes as the test's time does.
                    repeat(SECONDS) {
                        delay(1.seconds)
                        rig.clock.advance(1.seconds.inWholeNanoseconds)
                    }
                    permits = rig.placesFree()
                    rig.cut().let { }
                }.let { }
        }

        /** One connection as its server has it: it answers each request that came whole, in two halves. */
        private inner class Served(
            private val link: MachineHarness,
        ) {
            private var asked = 0
            private var answered = 0
            private var half = ""

            fun serve() {
                if (link.isEnded) return
                asked += link.written().split(HEAD_END).size - 1
                if (half.isNotEmpty()) {
                    link.feed(half)
                    half = ""
                } else if (answered < asked) {
                    val answer = row.server.says[answered++ % row.server.says.size]
                    half = answer.drop(HALF)
                    link.feed(answer.take(HALF))
                }
            }
        }

        fun leftOpen(): List<String> = List(memory.held) { "a buffer" } + List(1 - permits) { "a place in the pool" }
    }

    /** How many calls came to their own end, a value or the application's throw. */
    private var whole = 0

    private suspend fun TestScope.steps(row: Row): Int =
        cancelledAtEveryStep { on ->
            val world = World(this, on, row)
            world.runs()
            object : OpenCase<Unit> {
                override suspend fun open() {
                    try {
                        row.call(world.target)
                    } catch (_: Thrown) {
                    }
                    whole++
                }

                override suspend fun close(opened: Unit) = Unit

                override fun leftOpen(): List<String> = world.leftOpen()

                override fun endedTwice(): List<String> = emptyList()
            }
        }

    private fun rows(vararg rows: Row) =
        runTest {
            for (row in rows) {
                whole = 0
                val steps =
                    try {
                        steps(row)
                    } catch (e: AssertionError) {
                        throw AssertionError("$row: ${e.message}")
                    }
                assertTrue(steps > 1, "$row: $steps steps")
                // The runs whose cancel came too late: a row that never ends by itself shows only its first wait.
                assertTrue(whole > 1, "$row: ended by itself $whole times")
                assertTrue(steps < TURNS, "$row: waited for a server that says nothing ($steps steps)")
            }
        }

    @Test
    fun aCall() = rows(Row.ACall)

    @Test
    fun aCallUnderAnInterceptor() = rows(Row.ACallRunAgain, Row.ACallWhoseInterceptorThrows, Row.ACallWhoseInterceptorGivesUp)

    @Test
    fun aRedirect() = rows(Row.ARedirect, Row.ARedirectThatWaits, Row.ARedirectRunAgain, Row.ARedirectWhoseInterceptorThrows)

    @Test
    fun aStage() = rows(Row.AStageThatWaits, Row.AStageThatThrows)

    @Test
    fun aResponseLent() = rows(Row.AResponseLent, Row.AResponseLentWhoseInterceptorThrows)

    /** The interceptor answers for itself while its attempt still runs in a scope of the interceptor's own. */
    @Test
    fun aRunThatOutlivesItsCall() =
        runTest {
            val memory = CountedMemory()
            val rig = ClientRig(memory = memory)
            val outer = this
            val goesOn =
                object : Interceptor {
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> {
                        outer.launch { attempt.run().let { } }.let { }
                        delay(GAP)
                        throw Thrown()
                    }
                }
            val call = async { runCatching { Row.post(rig.http.at(PLAIN).intercept(goesOn)) } }
            runCurrent()
            val link = rig.link(PLAIN)
            assertTrue(call.await().exceptionOrNull() is Thrown)
            link.feed(Server.Answers.says[0])
            runCurrent()
            rig.cut().let { }
            runCurrent()
            assertEquals(0, memory.held)
        }

    private companion object {
        val GAP = 4.milliseconds
        const val HALF = 30
        const val SECONDS = 60

        /** How long the server plays: longer than any row's call. */
        const val TURNS = 600
        const val HEAD_END = "\r\n\r\n"
    }
}

/** The places no call holds, of the origin as the client knows it now: one with no connection and no call is forgotten. */
private fun ClientRig.placesFree(): Int =
    http.core.sites
        .at(PLAIN)
        .own
        .freePermits()
