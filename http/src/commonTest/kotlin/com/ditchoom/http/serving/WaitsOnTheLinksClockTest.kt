@file:OptIn(EngineApi::class, InternalIoApi::class)

package com.ditchoom.http.serving

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.server.Http1ServedOptions
import com.ditchoom.http.h1.server.serveHttp1
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Every wait of a served connection is counted on its link's clock, and none on the timer of the threads it runs on. The two clocks are apart here: the link's
 * moves by hand, and the threads' is the test's, which jumps to every timer that is set on it. A wait on the wrong one would, on a link in virtual time, go
 * off a minute later in the middle of another test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitsOnTheLinksClockTest {
    private class Rig(
        private val test: TestScope,
        version: Version,
        hello: ByteArray = version.speaks.hello,
        onRequest: suspend ServerExchange.() -> Responded,
    ) {
        private val clock = VirtualClock()
        private val net = VirtualTransport(clock, LinkInfo.ByteStream, 1.MiB.inWholeBytes.toInt())
        private val threads: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
        private val config =
            TransportConfig.Default
                .withClocks(clock.asClocks())
                .withWorkers(threads)
                .withEndWork(threads)
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
        var served = false
            private set
        private val link: MachineHarness

        init {
            CoroutineScope(threads).launch {
                version.serve(owner, net, threads, onRequest)
                served = true
            }
            test.testScheduler.runCurrent()
            link = net.open()
            says(hello)
        }

        fun says(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            val buffer = BufferFactory.managed().allocate(bytes.size.bytes)
            for (byte in bytes) buffer.writeByte(byte)
            buffer.resetForRead()
            link.feed(buffer)
            link.flush()
            test.testScheduler.runCurrent()
        }

        fun takesNothing() = link.room(0)

        /** Lets every timer of the threads go off: there is none. */
        fun noTimerOfTheThreads() {
            test.testScheduler.advanceUntilIdle()
            assertEquals(0, test.currentTime, "a wait is on the timer of the threads")
        }

        fun pass(time: Duration) =
            repeat(time.inWholeSeconds.toInt()) {
                net.advance(1.seconds.inWholeNanoseconds)
                test.testScheduler.runCurrent()
            }
    }

    private enum class Version(
        val speaks: Speaks,
    ) {
        Http1(SpeaksHttp1) {
            override suspend fun serve(
                owner: ConnectionScope,
                net: VirtualTransport,
                on: CoroutineDispatcher,
                onRequest: suspend ServerExchange.() -> Responded,
            ) = owner.serveHttp1(net, Http1ServedOptions(H1ServerSettings.Default, HttpServerOptions.Default, on), onRequest).let { }
        },
        Http2(SpeaksHttp2()) {
            override suspend fun serve(
                owner: ConnectionScope,
                net: VirtualTransport,
                on: CoroutineDispatcher,
                onRequest: suspend ServerExchange.() -> Responded,
            ) = owner.serveHttp2(net, HttpServerOptions.Default.withDispatcher(on), onRequest).let { }
        }, ;

        abstract suspend fun serve(
            owner: ConnectionScope,
            net: VirtualTransport,
            on: CoroutineDispatcher,
            onRequest: suspend ServerExchange.() -> Responded,
        )
    }

    private val waits = HttpServerOptions.Default.waits

    private fun lengthOf(wait: Deadline): Duration = (wait as Deadline.Within).duration

    @Test
    fun aHandlerLeftInARead() =
        runTest {
            for (version in Version.entries) {
                var over = false
                val rig =
                    Rig(this, version) {
                        request.body.readEach { skip() }.let { over = true }
                        respond(Status.Ok)
                    }
                rig.says(version.speaks.head("POST"))
                rig.noTimerOfTheThreads()
                rig.pass(lengthOf(waits.content) - 1.seconds)
                assertFalse(over, "$version: the read ended before its wait")
                rig.pass(1.seconds)
                assertTrue(over, "$version: the read did not end with the link's time")
            }
        }

    @Test
    fun aHandlerLeftInAWrite() =
        runTest {
            for (version in Version.entries) {
                var over = false
                val rig =
                    Rig(this, version, hello = if (version == Version.Http2) SpeaksHttp2(window = 0).hello else ByteArray(0)) {
                        respond(Status.Ok) {
                            while (write { repeat(64 * 1024) { writeByte(1) } }.fold({ true }, { false })) Unit
                            over = true
                        }
                    }
                if (version == Version.Http1) rig.takesNothing()
                rig.says(version.speaks.head("GET"))
                rig.noTimerOfTheThreads()
                assertFalse(over, "$version: the client takes nothing, and the write ended")
                // HTTP/1.1's wait looks at what the system took, which this link does not say.
                if (version == Version.Http1) continue
                rig.pass(lengthOf(waits.write) * 2)
                assertTrue(over, "$version: the write did not end with the link's time")
            }
        }

    @Test
    fun aConnectionWithoutARequest() =
        runTest {
            for (version in Version.entries) {
                val rig = Rig(this, version) { respond(Status.Ok) }
                rig.says(version.speaks.head("GET"))
                rig.noTimerOfTheThreads()
                assertFalse(rig.served, "$version: ended before its wait")
                rig.pass(lengthOf(waits.idle) * 2)
                rig.noTimerOfTheThreads()
            }
        }

    @Test
    fun anOwnersEndThatWaitsForAHandler() =
        runTest {
            for (version in Version.entries) {
                val rig = Rig(this, version) { awaitCancellation() }
                rig.says(version.speaks.head("GET"))
                var ended = false
                launch { rig.owner.shutdown(Shutdown.Graceful(5.seconds)).let { ended = true } }
                rig.noTimerOfTheThreads()
                assertFalse(ended, "$version: the end did not wait for the handler")
                rig.pass(6.seconds)
                assertTrue(ended, "$version: the end did not come with the link's time")
            }
        }
}
