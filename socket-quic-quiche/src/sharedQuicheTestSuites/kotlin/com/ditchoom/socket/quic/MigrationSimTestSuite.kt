package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.sim.SimNetworkMonitor
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * #449 layer 3: **migration, deterministically.**
 *
 * Before this, `SemanticSim` — the only Tier-B harness — passed
 * [MigrationCapability.BackendCannotMigrate], so no simulated connection had ever moved paths and the
 * whole CID/path lifecycle had zero deterministic coverage. That is why every defect in the family was
 * found on a phone. See [withMigrationSim] for how the harness is built, and
 * `PathValidationVirtualClockTests` for the measurement that makes it tractable.
 */
abstract class MigrationSimTestSuite {
    /**
     * The platform's `libquiche` binding, certificate fixtures and `sockaddr` layout — see
     * [MigrationSimEnv]. Each member names its own; defaulting it would mean naming one platform's
     * binding in code that compiles for all of them.
     */
    internal abstract fun simEnv(): MigrationSimEnv

    /**
     * Same hook as every other suite here: a JVM/Android member turns a missing native into a typed
     * skip, while the Kotlin/Native members fix their binding at compile time through cinterop and
     * leave this the default pass-through — on those platforms these tests always run.
     */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /**
     * A network change that arrives after the client's handshake completes but before it is confirmed
     * moves the connection once it is confirmed, and not before. RFC 9000 §9: an endpoint MUST NOT
     * initiate migration before the handshake is confirmed, and a client confirms when HANDSHAKE_DONE
     * arrives or the server acknowledges one of its 1-RTT packets (RFC 9001 §4.1.2), a round trip after
     * it completes.
     *
     * The link holds the server's HANDSHAKE_DONE for seconds; the change arrives before anything else
     * from the server, and the server's next packets bring its NEW_CONNECTION_IDs with an acknowledgement
     * that confirms the client. Until then the migration the change asked for opens no socket and is not
     * answered; once confirmed, that same migration completes.
     */
    @Test
    fun aNetworkChangeBeforeTheHandshakeIsConfirmedMigratesOnceItIs() =
        runTest {
            val monitor = SimNetworkMonitor.on(WIFI)
            wrapTestBody {
                // The server's first 1-RTT datagram, which carries HANDSHAKE_DONE, leaves as its handshake
                // completes — before the scenario body runs — so it is held from the start.
                val first = PathReach.HeldBetween(from = DEFAULT_PATH_LATENCY * 2 + 30.milliseconds, until = CONFIRMATION_HELD_UNTIL)
                withMigrationSim(
                    simEnv(),
                    seed = 781_001L,
                    primaryImpairment = PathImpairment(latency = DEFAULT_PATH_LATENCY, reach = LinkReach(PathReach.Open, first)),
                    probeImpairment = { PathImpairment(latency = DEFAULT_PATH_LATENCY) },
                    quicOptions =
                        migrationSimOptions(
                            migration = MigrationPolicy.Automatic,
                            networkMonitor = NetworkMonitorSource.Supplied(monitor),
                        ),
                ) {
                    val link = pipe.paths().first().local
                    assertTrue(
                        currentTime.milliseconds < first.from + DEFAULT_PATH_LATENCY * 2,
                        "the scenario must start while HANDSHAKE_DONE is still held; it started at ${currentTime}ms",
                    )
                    assertFalse(clientConfirmed(), "the network change must arrive before the client is confirmed")
                    monitor.setNetworkId(CELLULAR)
                    // HANDSHAKE_DONE stays held; what the server sends next is carried.
                    pipe.impair(link, PathImpairment(latency = DEFAULT_PATH_LATENCY))

                    // Confirmation is permanent, so a path seen open with the client still unconfirmed was opened before it.
                    val moved =
                        withTimeoutOrNull(MIGRATION_AFTER_CONFIRMATION_WITHIN) {
                            while (client.timeline.isEmpty()) {
                                val paths = clientPaths()
                                if (!clientConfirmed()) {
                                    assertEquals(
                                        emptyList(),
                                        paths,
                                        "no path may be opened for a migration before the handshake is confirmed; traffic ${pipeTraffic()}",
                                    )
                                }
                                delay(1.milliseconds)
                            }
                        }
                    assertEquals(Unit, moved, "the migration must be answered once confirmed; traffic ${pipeTraffic()}")
                    val attempt = client.timeline.single()
                    assertIs<MigrationResult.Succeeded>(attempt.result, "the waiting migration must move the connection: $attempt")
                    assertTrue(clientConfirmed(), "the migration completed with the client confirmed")
                    assertTrue(
                        attempt.ended < CONFIRMATION_HELD_UNTIL,
                        "an acknowledged 1-RTT packet confirmed it before HANDSHAKE_DONE: $attempt",
                    )
                }
            }
        }

    /** How a client's read of the reply in [readAReplyAfterTheServerClosed] ended. */
    private sealed interface ReplyEnding {
        /** The stream's FIN: the reply ended. */
        data object Fin : ReplyEnding

        /** The server reset the stream. */
        data object Reset : ReplyEnding

        /** The read, or the block it ran in, ended with [cause] — the connection's close, without the stream's end. */
        data class Failed(
            val cause: Throwable,
        ) : ReplyEnding
    }

    private class ReplyRead(
        val expected: Int,
        val received: Int,
        val ending: ReplyEnding,
        val traffic: String,
        /** Every datagram the link was offered, in order — see [MultiPathPipe.wireLog]. */
        val wire: List<String>,
    )

    /**
     * A server handler on a slow, lossy path reads a request, writes a reply several congestion windows
     * long, closes the stream and returns; its connection then closes as [SharedQuicheServer] closes it.
     * The client reads the reply only after the connection has closed.
     */
    private suspend fun readAReplyAfterTheServerClosed(
        seed: Long,
        impairment: PathImpairment = PathImpairment(latency = SLOW_PATH_ONE_WAY, loss = SLOW_PATH_LOSS),
        /** What the link does from the moment the server has read the request: loss that starts after the client's last packet of its own. */
        impairmentAfterRequest: PathImpairment = impairment,
    ): ReplyRead =
        withMigrationSim(
            simEnv(),
            seed = seed,
            primaryImpairment = impairment,
        ) {
            val reply = "reply;".repeat(SLOW_REPLY_BYTES / 6)
            client.launch {
                val stream = server.acceptStream()
                while (stream
                        .read(
                            IDLE_TIMEOUT_IN_THE_FIELD,
                        ).also { (it as? ReadResult.Data)?.buffer?.freeIfNeeded() } is ReadResult.Data
                ) {
                    Unit
                }
                pipe.impair(pipe.paths().first().local, impairmentAfterRequest)
                val out = BufferFactory.network().allocate(reply.length)
                out.writeString(reply, Charset.UTF8)
                out.resetForRead()
                stream.writeFully(out, IDLE_TIMEOUT_IN_THE_FIELD)
                out.freeNativeMemory()
                stream.close()
                // The handler has returned: the server's close, exactly as SharedQuicheServer runs it.
                serverDriver.lingerBeforeClose(QuicCloseLinger.Default, migrationSimOptions().idleTimeout)
                server.close()
            }
            var received = 0
            val ending =
                try {
                    client.runUntilClosed(linger = IDLE_TIMEOUT_IN_THE_FIELD) {
                        val stream = openStream()
                        stream.writeText("request")
                        stream.shutdownSend()
                        state.first { it is QuicConnectionState.Closed }
                        stream.readToItsEnding { received += it }
                    }
                } catch (e: QuicCloseException) {
                    ReplyEnding.Failed(e)
                }
            ReplyRead(expected = reply.length, received = received, ending = ending, traffic = pipeTraffic(), wire = pipe.wireLog())
        }

    /** Read this stream until it ends, passing each chunk's size to [onData]; how it ended. */
    private suspend fun QuicByteStream.readToItsEnding(onData: (Int) -> Unit): ReplyEnding {
        while (true) {
            when (val r = read(IDLE_TIMEOUT_IN_THE_FIELD)) {
                is ReadResult.Data -> {
                    onData(r.buffer.remaining())
                    r.buffer.freeIfNeeded()
                }
                ReadResult.End -> return ReplyEnding.Fin
                ReadResult.Reset -> return ReplyEnding.Reset
            }
        }
    }

    private fun List<Pair<PathKey, ProbeOutcome>>.describe(): String =
        joinToString(prefix = "[", postfix = "]") { (key, outcome) ->
            val answer =
                when (outcome) {
                    is ProbeOutcome.Probed -> "dcid=${outcome.dcidSeq}"
                    is ProbeOutcome.Rejected -> "rejected=${outcome.code}"
                }
            ":${key.port} $answer"
        }

    private suspend fun QuicByteStream.writeText(payload: String) {
        val out = BufferFactory.network().allocate(payload.length)
        out.writeString(payload, Charset.UTF8)
        out.resetForRead()
        write(out, IDLE_TIMEOUT_IN_THE_FIELD * DEADLINE_SLACK)
        out.freeNativeMemory()
    }

    /** The walk's echo server: every chunk the client sends comes straight back, until the stream ends. */
    private fun MigrationSimScope.launchEchoServer() =
        client.launch {
            val st = server.acceptStream()
            while (true) {
                val d = st.read(60.seconds)
                if (d !is ReadResult.Data) break
                st.write(d.buffer, 30.seconds)
                d.buffer.freeIfNeeded()
            }
        }

    /** Write [payload] without waiting for anything back. */
    private suspend fun QuicByteStream.send(payload: String) {
        val out = BufferFactory.network().allocate(payload.length)
        out.writeString(payload, Charset.UTF8)
        out.resetForRead()
        write(out, IDLE_TIMEOUT_IN_THE_FIELD)
        out.freeNativeMemory()
    }

    /**
     * One round trip, bounded past the connection's own deadline, so what ends a failed handoff is the
     * typed close and never this bound.
     */
    private suspend fun QuicByteStream.echo(payload: String): String {
        val out = BufferFactory.network().allocate(payload.length)
        out.writeString(payload, Charset.UTF8)
        out.resetForRead()
        write(out, IDLE_TIMEOUT_IN_THE_FIELD * DEADLINE_SLACK)
        out.freeNativeMemory()
        val r = read(IDLE_TIMEOUT_IN_THE_FIELD * DEADLINE_SLACK)
        if (r !is ReadResult.Data) return "NO_DATA ($r)"
        return r.buffer.readString(r.buffer.remaining(), Charset.UTF8).also { r.buffer.freeIfNeeded() }
    }

    /**
     * The field case [StandbyLink.KeepCellularReady] exists for: Wi-Fi goes dark, the platform keeps
     * naming it, and every socket the default route opens lands on the dead link. A standby link is
     * already attached, so the data-plane trigger moves onto it at once instead of probing the dead
     * link until the platform catches up.
     *
     * Then the platform does catch up and names the standby link as its default. The connection is
     * already there, so that is no handoff: one migration, not two.
     */
    @Test
    fun aDeadPathMovesOntoAnAttachedStandbyLinkAndStaysWhenThePlatformNamesIt() =
        runTest {
            val scheduler = testScheduler
            val monitor = SimNetworkMonitor.on(WIFI)
            wrapTestBody {
                withMigrationSim(
                    simEnv(),
                    seed = 612_301L,
                    quicOptions =
                        migrationSimOptions(
                            idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                            migration = MigrationPolicy.Automatic,
                            networkMonitor = NetworkMonitorSource.Supplied(monitor),
                        ),
                    // The Wi-Fi link is dead to every socket the default route opens on it.
                    probeImpairment = { PathImpairment(reach = LinkReach(PathReach.Dark)) },
                    standby = SimStandby.Link(CELLULAR, MutableStateFlow(SimAttach.Attached)),
                ) {
                    val echo = echoOver(this)
                    try {
                        assertEquals("before", echo.round("before"))
                        awaitSpareDcids()

                        val wentDark = scheduler.currentTime
                        pipe.impair(pipe.paths().first().local, PathImpairment(reach = LinkReach(PathReach.Dark)))
                        val after = runCatching { echo.round("after") }.getOrElse { "CONNECTION DIED: $it" }
                        val recoveredIn = (scheduler.currentTime - wentDark).milliseconds

                        assertEquals(
                            "after",
                            after,
                            "the connection never re-homed onto the attached standby link. Attempts: " +
                                "${client.attempts}, pipe: ${pipeTraffic()}",
                        )
                        assertEquals(WIFI, monitor.state.value.networkId, "the platform must still be naming the dead link")
                        val moved = assertIs<MigrationResult.Succeeded>(client.attempts.single(), "attempts: ${client.attempts}")
                        assertEquals(
                            SIM_OTHER_LINK_HOST,
                            moved.localEndpoint.host,
                            "the move must land on the standby link, not on another socket on the dead one",
                        )
                        assertTrue(
                            recoveredIn < ANDROID_MONITOR_LAG,
                            "re-homing took $recoveredIn, no faster than the platform noticing ($ANDROID_MONITOR_LAG)",
                        )

                        // The platform catches up and names the standby link as its default.
                        val namedAt = scheduler.currentTime.milliseconds
                        monitor.setNetworkId(CELLULAR)
                        assertEquals("settled", echo.round("settled"))
                        delay(BLIP_SETTLE)
                        assertEquals(
                            1,
                            client.attempts.count { it is MigrationResult.Succeeded },
                            "the platform naming the link the connection already moved to must not move it " +
                                "again: ${client.timeline}",
                        )
                        assertTrue(
                            client.timeline.none { it.began >= namedAt },
                            "once the platform names the standby link it is the default, and nothing is left to " +
                                "return to: ${client.timeline}",
                        )
                    } finally {
                        echo.stop()
                    }
                }
            }
        }

    /**
     * A standby link that attaches while a data-plane retry is backing off is taken at once. The
     * backoff is waiting for something to change, and somewhere to go is that change.
     */
    @Test
    fun aStandbyLinkThatAttachesDuringABackoffIsTakenWithoutWaitingItOut() =
        runTest {
            val scheduler = testScheduler
            val monitor = SimNetworkMonitor.on(WIFI)
            val attach = MutableStateFlow<SimAttach>(SimAttach.Detached)
            wrapTestBody {
                withMigrationSim(
                    simEnv(),
                    seed = 612_302L,
                    quicOptions =
                        migrationSimOptions(
                            idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                            migration = MigrationPolicy.Automatic,
                            networkMonitor = NetworkMonitorSource.Supplied(monitor),
                        ),
                    probeImpairment = { PathImpairment(reach = LinkReach(PathReach.Dark)) },
                    standby = SimStandby.Link(CELLULAR, attach),
                ) {
                    val echo = echoOver(this)
                    try {
                        assertEquals("before", echo.round("before"))
                        awaitSpareDcids()
                        pipe.impair(pipe.paths().first().local, PathImpairment(reach = LinkReach(PathReach.Dark)))
                        // Data in flight on the dead path: what makes it go silent at all.
                        val after = client.async { runCatching { echo.round("after") }.getOrElse { "CONNECTION DIED: $it" } }

                        // Attach just after a failed attempt, while the reactor is in its backoff.
                        withTimeout(IDLE_TIMEOUT_IN_THE_FIELD) {
                            while (client.attempts.size < FAILED_BEFORE_ATTACH) delay(10.milliseconds)
                        }
                        val failed = client.attempts.toList()
                        assertTrue(
                            failed.all { it is MigrationResult.Unmoved.Failed },
                            "every attempt on the dead link must fail: $failed",
                        )
                        val attachedAt = scheduler.currentTime
                        attach.value = SimAttach.Attached
                        withTimeout(IDLE_TIMEOUT_IN_THE_FIELD) {
                            while (client.attempts.size <= FAILED_BEFORE_ATTACH) delay(10.milliseconds)
                        }
                        val tookOver = (scheduler.currentTime - attachedAt).milliseconds

                        val moved =
                            assertIs<MigrationResult.Succeeded>(client.attempts[FAILED_BEFORE_ATTACH], "attempts: ${client.attempts}")
                        assertEquals(SIM_OTHER_LINK_HOST, moved.localEndpoint.host)
                        assertTrue(
                            tookOver < BACKOFF_AFTER_THIRD_ATTEMPT,
                            "the move onto the standby link finished $tookOver after it attached — not before " +
                                "the $BACKOFF_AFTER_THIRD_ATTEMPT backoff it should have cut short",
                        )
                        assertEquals("after", after.await(), "attempts: ${client.attempts}")
                    } finally {
                        echo.stop()
                    }
                }
            }
        }

    /**
     * **The 2026-09-26 Samsung walk.** A 4.6s Wi-Fi blip moved the connection onto the standby cellular
     * link; Wi-Fi answered again 0.4s later and the platform kept naming it, unchanged, so nothing
     * ever woke the reactor and the connection stayed on roaming LTE for 62.7h.
     *
     * Here the Wi-Fi link goes dark, the connection moves onto the standby link, and Wi-Fi comes back
     * with **no** monitor event. The connection must be back on Wi-Fi within [STANDBY_RETURN_BOUND].
     */
    @Test
    fun aMoveOntoTheStandbyLinkIsUndoneOnceTheDefaultLinkAnswersAgainWithNoPlatformEvent() =
        runTest {
            val scheduler = testScheduler
            val monitor = SimNetworkMonitor.on(WIFI)
            val wifi = SimWifi()
            wrapTestBody {
                withMigrationSim(
                    simEnv(),
                    seed = 740_101L,
                    quicOptions =
                        migrationSimOptions(
                            idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                            migration = MigrationPolicy.Automatic,
                            networkMonitor = NetworkMonitorSource.Supplied(monitor),
                        ),
                    probeImpairment = { wifi.impairment() },
                    standby = SimStandby.Link(CELLULAR, MutableStateFlow(SimAttach.Attached)),
                ) {
                    val echo = echoOver(this)
                    try {
                        assertEquals("before", echo.round("before"))
                        awaitSpareDcids()

                        wifi.set(this, PathReach.Dark) // the blip
                        // Data in flight on the dark path: what makes it go silent at all.
                        val during = client.async { runCatching { echo.round("during") }.getOrElse { "CONNECTION DIED: $it" } }
                        withTimeout(IDLE_TIMEOUT_IN_THE_FIELD) {
                            while (client.attempts.isEmpty()) delay(10.milliseconds)
                        }
                        val moved = assertIs<MigrationResult.Succeeded>(client.attempts.single(), "attempts: ${client.timeline}")
                        assertEquals(
                            SIM_OTHER_LINK_HOST,
                            moved.localEndpoint.host,
                            "precondition: the blip moved the connection onto the standby link",
                        )

                        delay(WIFI_BACK_AFTER_THE_MOVE)
                        wifi.set(this, PathReach.Open) // Wi-Fi answers again; the platform says nothing
                        val answeredAt = scheduler.currentTime.milliseconds
                        assertEquals("during", during.await())
                        val home =
                            withTimeoutOrNull(STANDBY_RETURN_BOUND) {
                                while (!client.isBackOn(SIM_LINK_HOST)) delay(10.milliseconds)
                            }
                        assertTrue(
                            home != null,
                            "Wi-Fi answered again at ${answeredAt.inWholeMilliseconds}ms and the platform named it " +
                                "throughout, but the connection was still on the standby link $STANDBY_RETURN_BOUND " +
                                "later. Attempts: ${client.timeline}, pipe: ${pipeTraffic()}",
                        )
                        assertEquals("home", echo.round("home"))
                        assertEquals(WIFI, monitor.state.value.networkId, "the platform must never have named another link")
                    } finally {
                        echo.stop()
                    }
                }
            }
        }

    /**
     * A Wi-Fi link that stays dark keeps the connection on the working standby link: it is asked again
     * on a decaying schedule, never moved onto, and the connection carries traffic throughout.
     */
    @Test
    fun aDefaultLinkThatStaysDarkIsAskedOnADecayingScheduleWhileTheStandbyLinkCarriesTheConnection() =
        runTest {
            val monitor = SimNetworkMonitor.on(WIFI)
            val wifi = SimWifi()
            wrapTestBody {
                withMigrationSim(
                    simEnv(),
                    seed = 740_102L,
                    quicOptions =
                        migrationSimOptions(
                            idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                            migration = MigrationPolicy.Automatic,
                            networkMonitor = NetworkMonitorSource.Supplied(monitor),
                        ),
                    probeImpairment = { wifi.impairment() },
                    standby = SimStandby.Link(CELLULAR, MutableStateFlow(SimAttach.Attached)),
                ) {
                    val echo = echoOver(this)
                    try {
                        assertEquals("before", echo.round("before"))
                        awaitSpareDcids()
                        wifi.set(this, PathReach.Dark)
                        assertEquals("during", runCatching { echo.round("during") }.getOrElse { "CONNECTION DIED: $it" })
                        val parked = client.timeline.single()
                        assertEquals(SIM_OTHER_LINK_HOST, assertIs<MigrationResult.Succeeded>(parked.result).localEndpoint.host)

                        repeat((DARK_DEFAULT_WATCH / STANDBY_KEEPALIVE).toInt()) {
                            delay(STANDBY_KEEPALIVE)
                            assertEquals("on standby", runCatching { echo.round("on standby") }.getOrElse { "CONNECTION DIED: $it" })
                        }

                        val returns = client.timeline.drop(1)
                        assertTrue(returns.isNotEmpty(), "the dark default link was never asked again. Attempts: ${client.timeline}")
                        assertTrue(
                            returns.none { it.result is MigrationResult.Succeeded },
                            "the connection left the standby link for a dark one. Attempts: ${client.timeline}",
                        )
                        assertTrue(
                            returns.first().began - parked.ended <= STANDBY_RETURN_BOUND,
                            "the first return probe came ${returns.first().began - parked.ended} after the move. " +
                                "Attempts: ${client.timeline}",
                        )
                        val waits = returns.zipWithNext { a, b -> b.began - a.ended }
                        assertTrue(
                            waits.zipWithNext().all { (a, b) -> b >= a } && waits.last() >= 30.seconds && waits.last() <= 1.minutes,
                            "the waits between return probes must grow to about a minute and stay there: $waits. " +
                                "Attempts: ${client.timeline}",
                        )
                    } finally {
                        echo.stop()
                    }
                }
            }
        }

    /**
     * The Wi-Fi link every default-route socket lands on, the primary included: [set] heals or darkens
     * every path already open on it, and [impairment] is what the next one opens with.
     */
    private class SimWifi {
        private var reach: PathReach = PathReach.Open

        fun impairment(): PathImpairment = PathImpairment(latency = DEFAULT_PATH_LATENCY, reach = LinkReach(reach))

        fun set(
            sim: MigrationSimScope,
            reach: PathReach,
        ) {
            this.reach = reach
            sim.pipe
                .paths()
                .filter { it.local.host == SIM_LINK_HOST }
                .forEach { sim.pipe.impair(it.local, impairment()) }
        }
    }

    /** Whether the latest successful move landed on [host]. */
    private fun SimClientQuicConnection.isBackOn(host: String): Boolean =
        attempts
            .filterIsInstance<MigrationResult.Succeeded>()
            .lastOrNull()
            ?.localEndpoint
            ?.host == host

    /** An echo stream over a sim connection: [round] writes a payload and reads the server's echo of it. */
    private class SimEcho(
        private val stop: () -> Unit,
        private val stream: QuicByteStream,
    ) {
        suspend fun round(payload: String): String {
            val out = BufferFactory.network().allocate(payload.length)
            out.writeString(payload, Charset.UTF8)
            out.resetForRead()
            stream.write(out, IDLE_TIMEOUT_IN_THE_FIELD)
            out.freeNativeMemory()
            val r = stream.read(IDLE_TIMEOUT_IN_THE_FIELD)
            if (r !is ReadResult.Data) return "NO_DATA"
            return r.buffer.readString(r.buffer.remaining(), Charset.UTF8).also { r.buffer.freeIfNeeded() }
        }

        suspend fun stop() {
            stream.close()
            stop.invoke()
        }
    }

    private suspend fun echoOver(sim: MigrationSimScope): SimEcho {
        val serverJob =
            sim.client.launch {
                val st = sim.server.acceptStream()
                while (true) {
                    val d = st.read(60.seconds)
                    if (d !is ReadResult.Data) break
                    st.write(d.buffer, 30.seconds)
                    d.buffer.freeIfNeeded()
                }
            }
        return SimEcho({ serverJob.cancel() }, sim.client.openStream())
    }

    /**
     * **A path that goes dark under an application that keeps writing is still declared silent within
     * [SILENT_PATH_PATIENCE]** — the 2026-09-24 Samsung walk, v4 connections 1 and 2.
     *
     * RFC 9002 §6.2.1 times the PTO from the *most recent* ack-eliciting send, so a sender that writes
     * more often than its backed-off PTO pushes the next expiry out on every write and quiche's expiry
     * count stops moving. The walk probe writes an echo every 250ms. On connection 1 (PTO 193ms) one
     * expiry fired, the backed-off 386ms never did, and silence was declared 11.6s later, only because
     * the 2700-byte congestion window filled and the writes stopped. On connection 2 (PTO 329ms) no
     * expiry fired at all in 10.9s. The platform reported Offline first.
     *
     * Two arms: [WALK_ECHO_INTERVAL], where the first expiry fires and the second never does, and
     * [FAST_WRITE_INTERVAL], under the path's own PTO, where none fires. The downlink alone is dark and
     * the monitor never moves, so the only trigger that can re-home the connection is the data-plane
     * one. The bound is one write interval (the first write the path fails to answer) plus
     * [SILENT_PATH_PATIENCE], plus [UNANSWERED_WRITE_SLACK] for the probe to be put on the wire.
     */
    @Test
    fun aPathThatGoesDarkUnderAWritingApplicationIsDeclaredSilentWithinThePatience() =
        runTest {
            val scheduler = testScheduler

            class Arm(
                val writeInterval: Duration,
                val detection: Detection,
                val expiriesSpent: Long,
                val attempts: List<MigrationResult>,
            )

            suspend fun runArm(writeInterval: Duration): Arm {
                val monitor = SimNetworkMonitor.on(WIFI)
                val downlinkDark =
                    PathImpairment(
                        latency = DEFAULT_PATH_LATENCY,
                        reach = LinkReach(uplink = PathReach.Open, downlink = PathReach.Dark),
                    )
                lateinit var arm: Arm
                withMigrationSim(
                    simEnv(),
                    seed = 924_001L,
                    quicOptions =
                        migrationSimOptions(
                            idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                            migration = MigrationPolicy.Automatic,
                            networkMonitor = NetworkMonitorSource.Supplied(monitor),
                        ),
                    serverQuicOptions = migrationSimOptions(idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD),
                ) {
                    val serverJob = launchEchoServer()
                    try {
                        val stream = client.openStream()
                        assertEquals("before", stream.echo("before"), "the connection must be healthy before the path goes dark")
                        awaitSpareDcids()

                        val probedAt = CompletableDeferred<Long>()
                        val probeWatcher =
                            client.launch {
                                clientDriver.pathState.first { it is QuicPathState.Probing }
                                probedAt.complete(scheduler.currentTime)
                            }
                        val writer =
                            client.launch {
                                while (true) {
                                    stream.send("w")
                                    delay(writeInterval)
                                }
                            }
                        val expiriesAtDark = clientDriver.stats().pathStats?.totalPtoCount ?: 0L
                        val primary = pipe.paths().first()
                        val wentDark = scheduler.currentTime
                        pipe.impair(primary.local, downlinkDark)
                        // Read while the connection is open: a closed one has no path to report.
                        var expiriesSeen = expiriesAtDark
                        withTimeout(IDLE_TIMEOUT_IN_THE_FIELD * DEADLINE_SLACK) {
                            while (!probedAt.isCompleted && clientDriver.state.value !is QuicConnectionState.Closed) {
                                clientDriver.stats().pathStats?.let { expiriesSeen = it.totalPtoCount }
                                delay(50.milliseconds)
                            }
                        }
                        val detection =
                            if (probedAt.isCompleted) {
                                Detection.Probed((probedAt.await() - wentDark).milliseconds)
                            } else {
                                Detection.ClosedFirst
                            }
                        val expiriesSpent = expiriesSeen - expiriesAtDark
                        writer.cancel()
                        probeWatcher.cancel()
                        assertEquals(
                            WIFI,
                            monitor.state.value.networkId,
                            "the platform must stay silent for this to measure the data plane",
                        )
                        arm = Arm(writeInterval, detection, expiriesSpent, client.attempts.toList())
                    } finally {
                        serverJob.cancel()
                    }
                }
                return arm
            }

            wrapTestBody {
                for (writeInterval in listOf(WALK_ECHO_INTERVAL, FAST_WRITE_INTERVAL)) {
                    val arm = runArm(writeInterval)
                    val bound = arm.writeInterval + SILENT_PATH_PATIENCE + UNANSWERED_WRITE_SLACK
                    val detection = arm.detection
                    assertTrue(
                        detection is Detection.Probed && detection.after <= bound,
                        "writing every ${arm.writeInterval}, the dark path was $detection" +
                            ", past the $bound bound, having spent ${arm.expiriesSpent} loss-detection expiries. " +
                            "Each write re-arms the PTO from the latest send (RFC 9002 §6.2.1), so the expiry count " +
                            "stalls and a ceiling judged only on an expiry never gets asked. Attempts: ${arm.attempts}",
                    )
                }
            }
        }

    /**
     * **The #385 guard: a path that stops answering and then comes back costs nothing —
     * ⚠️ at every RTT, because at one RTT it proved the opposite of what it claimed.**
     *
     * #385 (closed) was the opposite failure to #574 — a 1.02s cellular excursion buying a full path
     * migration — and its closing analysis is the reason this file has no settle window anywhere:
     * *"there is no principled window"*, and a constant chosen to be larger than one recorded blip is
     * not a policy. A data-plane trigger re-opens that question, so it answers it with a conjunction:
     * a run of unanswered loss-detection expiries **and** a floor on how long the run has been going
     * ([SilenceThreshold.isMetBy]).
     *
     * ## Why this test is a sweep, and what the single-latency version hid
     * The first version of the trigger was the expiry count alone, and this test ran only at the sim's
     * default 120ms round trip, where it passed. Sweeping the same scenario over `primaryImpairment`
     * and changing nothing else:
     *
     * | one-way latency | 2ms | 10ms | 20ms | 40ms | 60ms | 120ms |
     * |---|---|---|---|---|---|---|
     * | migrations bought, count-only | 1 | 1 | 0 | 0 | 0 | 0 |
     *
     * (An independent run of the same sweep also lost the 20ms arm — the boundary moves with the
     * seeded arrival order, which is itself the argument: a threshold whose safety depends on where
     * that boundary happens to land is not a threshold.)
     *
     * RFC 9002 §6.2.1's PTO carries `max_ack_delay` — quiche's 25ms default, which this library never
     * overrides — so it cannot fall below ~26ms however fast the path is, and fifteen of them bottom
     * out under half a second. The "scales with the path" claim was true only on the right-hand side of
     * that table, and #385's trace was an **iPhone on Wi-Fi**: 10–30ms to a CDN edge, squarely on the
     * left. One latency is why it was invisible, so this now runs [BLIP_LATENCIES].
     *
     * ## Why it is not vacuous
     * A blip that never stalled anything would pass for free, so two independent facts are asserted per
     * arm: the pipe really swallowed datagrams, and the echo really did not complete until after the
     * heal. Neither is read from the predicate under test — they are the substrate's own counter and
     * the test scheduler's own clock — which is the difference between a guard and a decoration.
     */
    @Test
    fun aBlipTheLengthOfThe385ExcursionCostsNoMigration() =
        runTest {
            val scheduler = testScheduler
            wrapTestBody {
                for (latency in BLIP_LATENCIES) {
                    val monitor = SimNetworkMonitor.on(WIFI)
                    withMigrationSim(
                        simEnv(),
                        seed = 574_102L,
                        quicOptions =
                            migrationSimOptions(
                                idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                                migration = MigrationPolicy.Automatic,
                                networkMonitor = NetworkMonitorSource.Supplied(monitor),
                            ),
                        primaryImpairment = PathImpairment(latency = latency),
                        probeImpairment = { PathImpairment(latency = 35.milliseconds) },
                    ) {
                        val serverJob =
                            client.launch {
                                val st = server.acceptStream()
                                while (true) {
                                    val d = st.read(60.seconds)
                                    if (d !is ReadResult.Data) break
                                    st.write(d.buffer, 30.seconds)
                                    d.buffer.freeIfNeeded()
                                }
                            }
                        try {
                            val stream = client.openStream()

                            suspend fun write(payload: String) {
                                val out = BufferFactory.network().allocate(payload.length)
                                out.writeString(payload, Charset.UTF8)
                                out.resetForRead()
                                stream.write(out, IDLE_TIMEOUT_IN_THE_FIELD)
                                out.freeNativeMemory()
                            }

                            suspend fun read(): String {
                                val r = stream.read(IDLE_TIMEOUT_IN_THE_FIELD)
                                if (r !is ReadResult.Data) return "NO_DATA"
                                return r.buffer.readString(r.buffer.remaining(), Charset.UTF8).also { r.buffer.freeIfNeeded() }
                            }

                            write("before")
                            assertEquals("before", read(), "at $latency: the connection must be healthy before the blip")
                            awaitSpareDcids()

                            // In flight across the blip on purpose: a path with nothing outstanding arms
                            // no loss timer, so a blip over an idle connection would exercise nothing.
                            write("blip")
                            val primary = pipe.paths().first()
                            val wentDark = scheduler.currentTime
                            pipe.impair(primary.local, PathImpairment(reach = LinkReach(PathReach.Dark)))
                            delay(BLIP_385)
                            pipe.impair(primary.local, PathImpairment(latency = latency))
                            val echoed = read()
                            val stalledFor = (scheduler.currentTime - wentDark).milliseconds

                            assertTrue(
                                primary.stats.blackholed >= BLIP_MIN_SWALLOWED,
                                "at $latency: only ${primary.stats.blackholed} datagram(s) were swallowed " +
                                    "during the $BLIP_385 blip, so the data plane was never meaningfully " +
                                    "dark and this guard would pass against any threshold at all",
                            )
                            assertTrue(
                                stalledFor >= BLIP_385,
                                "at $latency: the echo came back after $stalledFor, inside the $BLIP_385 " +
                                    "blip — the impairment is not reaching the path, so nothing is damped",
                            )
                            assertEquals("blip", echoed, "at $latency: the connection must survive a blip on its own path")

                            // Long enough that a trigger armed during the blip would have fired by now.
                            delay(BLIP_SETTLE)
                            assertEquals(
                                0,
                                client.attempts.size,
                                "at a one-way latency of $latency a $BLIP_385 blip that healed bought " +
                                    "${client.attempts.size} migration attempt(s): ${client.attempts}. " +
                                    "That is #385 re-opened — the trigger is reacting to a path that went " +
                                    "quiet rather than to one that stopped answering. Note the latency: a " +
                                    "count of loss-detection expiries alone passes this at 40ms and above " +
                                    "and fails it at 20ms and below, because quiche's 25ms max_ack_delay " +
                                    "floors the PTO. Probe paths opened: ${clientPaths().size}",
                            )
                            assertTrue(
                                clientPaths().isEmpty(),
                                "at $latency: no migration was recorded but ${clientPaths().size} probe " +
                                    "path(s) were opened, so something migrated behind the reactor's back",
                            )
                            write("still-here")
                            assertEquals("still-here", read(), "at $latency: the healed path must still carry traffic")
                            stream.close()
                        } finally {
                            serverJob.cancel()
                        }
                    }
                }
            }
        }

    /**
     * **An ordinarily lossy path is not a silent one** — the other way the expiry count can run ahead
     * of the truth.
     *
     * quiche increments `total_pto_count` on *every* loss-detection timer expiry, the time-threshold
     * loss branch included, and that branch does not back off (its own header comment — "PTO count
     * measures the number of loss events and provides a normalized loss metric" — is wrong about this).
     * So on a path that is losing packets but working, the count can reach the threshold far sooner
     * than the PTO-backoff arithmetic suggests, and a count-only trigger would migrate a connection
     * whose only problem is ordinary loss.
     *
     * Nothing is blackholed here at all: the path drops [LOSSY_RATES] of its datagrams and carries the
     * rest, throughout. The echoes completing are the proof that it is working. The assertion is that
     * every migration attempt, if any, began only after the client had heard **nothing** on the path
     * for at least [SILENT_PATH_MINIMUM_SILENCE] — a count that ran ahead of the clock would migrate
     * sooner. This is the second reason the time floor in [SilenceThreshold.isMetBy] is not optional,
     * and it stacks with the first — see `aBlipTheLengthOfThe385ExcursionCostsNoMigration`.
     *
     * Not "zero migrations": random loss does silence a path outright now and then. At 30 % loss, where
     * losses on both legs of an exchange compound the PTO backoff, 7 of the 40 seeds 574100..574139
     * went 2.6 to 7.9 s without the client hearing a single datagram, and the threshold then migrated,
     * as it is meant to. Which seeds do so moves with any change to how many datagrams a handshake takes,
     * because the pipe draws its losses in arrival order: before `patchQuicheLostFlightIsResentWhole` it
     * was also 7 of 40, but not the same 7, and this test's seed was one of the quiet ones.
     */
    @Test
    fun aLossyPathIsNotASilentOne() =
        runTest {
            wrapTestBody {
                for (loss in LOSSY_RATES) {
                    val monitor = SimNetworkMonitor.on(WIFI)
                    withMigrationSim(
                        simEnv(),
                        seed = 574_104L,
                        quicOptions =
                            migrationSimOptions(
                                idleTimeout = 5.minutes,
                                migration = MigrationPolicy.Automatic,
                                networkMonitor = NetworkMonitorSource.Supplied(monitor),
                            ),
                        primaryImpairment = PathImpairment(latency = DEFAULT_PATH_LATENCY, loss = loss),
                        probeImpairment = { PathImpairment(latency = 35.milliseconds) },
                    ) {
                        val serverJob =
                            client.launch {
                                val st = server.acceptStream()
                                while (true) {
                                    val d = st.read(STALL_ECHO_TIMEOUT)
                                    if (d !is ReadResult.Data) break
                                    st.write(d.buffer, 30.seconds)
                                    d.buffer.freeIfNeeded()
                                }
                            }
                        try {
                            val stream = client.openStream()
                            val primary = pipe.paths().first()
                            repeat(LOSSY_ECHOES) { round ->
                                val out = BufferFactory.network().allocate(8)
                                out.writeString("lossy$round", Charset.UTF8)
                                out.resetForRead()
                                stream.write(out, STALL_ECHO_TIMEOUT)
                                out.freeNativeMemory()
                                val r = stream.read(STALL_ECHO_TIMEOUT)
                                assertTrue(
                                    r is ReadResult.Data,
                                    "at ${loss * 100}% loss the connection stopped carrying data at round " +
                                        "$round, so the zero-migration assertion below would prove nothing",
                                )
                                r.buffer.freeIfNeeded()
                                delay(LOSSY_GAP)
                            }
                            for (attempt in client.timeline) {
                                val heard = pipe.lastHeardByClient(attempt.began) ?: Duration.ZERO
                                assertTrue(
                                    attempt.began - heard >= SILENT_PATH_MINIMUM_SILENCE,
                                    "a working path losing ${loss * 100}% of its datagrams bought a migration " +
                                        "attempt $attempt only ${attempt.began - heard} after the client last heard " +
                                        "from it. quiche counts every loss-detection expiry, not only backed-off " +
                                        "PTOs, so loss alone can reach the expiry threshold — the elapsed floor " +
                                        "is what keeps that from being a migration. Dropped: ${primary.stats.dropped}",
                                )
                            }
                            assertTrue(
                                primary.stats.dropped > 0,
                                "no datagram was dropped at ${loss * 100}% loss, so this arm measured nothing",
                            )
                            stream.close()
                        } finally {
                            serverJob.cancel()
                        }
                    }
                }
            }
        }

    /**
     * One run of [BLIP_ROUNDS] separate stalls, each sized by evidence rather than by the clock, under
     * an arbitrary [threshold] — the shape both the guard below and [theSilenceThresholdMarginIsWhereWeThinkItIs]
     * need, differing only in what they assert about the result.
     */
    private class BlipRun(
        /** Migration attempts recorded after each round, in order. */
        val attemptsPerRound: List<Int>,
        val probePathsOpened: Int,
        val datagramsSwallowed: Int,
        val darkMillisPerRound: List<Long> = emptyList(),
        val firesPerRound: List<Long> = emptyList(),
    )

    private suspend fun blipRoundsUnder(threshold: SilenceThreshold): BlipRun {
        val monitor = SimNetworkMonitor.on(WIFI)
        return withMigrationSim(
            simEnv(),
            seed = 574_103L,
            quicOptions =
                migrationSimOptions(
                    // Not the field deadline: quiche's backoff makes each successive stall
                    // longer, and surviving a 30s idle window is the #453 scenario's assertion,
                    // not this one's. Virtual, so the room costs nothing.
                    idleTimeout = 5.minutes,
                    migration = MigrationPolicy.Automatic,
                    networkMonitor = NetworkMonitorSource.Supplied(monitor),
                ),
            probeImpairment = { PathImpairment(latency = 35.milliseconds) },
            silenceThreshold = threshold,
        ) {
            val serverJob =
                client.launch {
                    val st = server.acceptStream()
                    while (true) {
                        val d = st.read(STALL_ECHO_TIMEOUT)
                        if (d !is ReadResult.Data) break
                        st.write(d.buffer, 30.seconds)
                        d.buffer.freeIfNeeded()
                    }
                }
            try {
                val stream = client.openStream()

                suspend fun write(payload: String) {
                    val out = BufferFactory.network().allocate(payload.length)
                    out.writeString(payload, Charset.UTF8)
                    out.resetForRead()
                    stream.write(out, STALL_ECHO_TIMEOUT)
                    out.freeNativeMemory()
                }

                suspend fun read(): String {
                    val r = stream.read(STALL_ECHO_TIMEOUT)
                    if (r !is ReadResult.Data) return "NO_DATA"
                    return r.buffer.readString(r.buffer.remaining(), Charset.UTF8).also { r.buffer.freeIfNeeded() }
                }

                write("before")
                assertEquals("before", read(), "the connection must be healthy before the first blip")
                awaitSpareDcids()

                // quiche's own cumulative fire count, read through the driver's stats seam —
                // the raw evidence, not the predicate under test. It sizes the stalls; every
                // assertion below is about migrations.
                suspend fun ptoFires(): Long = clientDriver.stats().pathStats?.totalPtoCount ?: 0L

                val primary = pipe.paths().first()
                val attemptsPerRound = mutableListOf<Int>()
                val darkMillis = mutableListOf<Long>()
                val firesPerRound = mutableListOf<Long>()
                repeat(BLIP_ROUNDS) { round ->
                    write("blip$round")
                    val firesBefore = ptoFires()
                    val sched = currentCoroutineContext()[kotlinx.coroutines.test.TestCoroutineScheduler]!!
                    val darkFrom = sched.currentTime
                    pipe.impair(primary.local, PathImpairment(reach = LinkReach(PathReach.Dark)))
                    withTimeout(DARK_ROUND_LIMIT) {
                        while (ptoFires() - firesBefore < DARK_ROUND_PTOS &&
                            (sched.currentTime - darkFrom).milliseconds < BLIP_ROUND_LIMIT
                        ) {
                            delay(50.milliseconds)
                        }
                    }
                    darkMillis += sched.currentTime - darkFrom
                    firesPerRound += ptoFires() - firesBefore
                    pipe.impair(primary.local, PathImpairment(latency = DEFAULT_PATH_LATENCY))
                    assertEquals(
                        "blip$round",
                        read(),
                        "round $round: the path healed but the echo never came back, so the " +
                            "rounds after it would prove nothing",
                    )
                    attemptsPerRound += client.attempts.size
                    // Ordinary traffic between the stalls. Not padding: each stall inflates the path's
                    // own RTT estimate, and a round trip that succeeds is the only thing that walks it
                    // back down — without them the second stall's PTO is already seconds long and the
                    // rounds after it contribute no expiries at all, which would leave the tally this
                    // test is built on below the threshold it has to cross.
                    repeat(BLIP_SETTLE_ECHOES) { settle ->
                        write("settle$round-$settle")
                        assertEquals("settle$round-$settle", read(), "round $round: settling echo $settle never came back")
                    }
                }
                val run =
                    BlipRun(
                        attemptsPerRound.toList(),
                        clientPaths().size,
                        primary.stats.blackholed,
                        darkMillis.toList(),
                        firesPerRound.toList(),
                    )
                stream.close()
                run
            } finally {
                serverJob.cancel()
            }
        }
    }

    /**
     * **"Consecutive" is the whole of the threshold: separate stalls must not add up.**
     *
     * The #385 guard next door shows that one blip of the recorded length is under the line. It does
     * not show that a *second* one starts from zero — and if it did not, the trigger would degenerate
     * into "migrate once this connection has accumulated four PTOs", which every long-lived connection
     * on an ordinarily lossy link reaches sooner or later. That is a worse #385 than #385: not a
     * migration caused by a blip, but a migration caused by nothing in particular, arriving later the
     * healthier the network is.
     *
     * So this runs [BLIP_ROUNDS] stalls with a **completed echo between each pair** — the echo is the
     * proof that the path answered, taken from the connection rather than from any counter the trigger
     * owns. Each stall is held dark until quiche's own `total_pto_count` has advanced by
     * [DARK_ROUND_PTOS], so every round is the same size wherever the backoff has got to, and three of
     * them are comfortably past a threshold that no single one reaches.
     *
     * ⚠️ **A fixed-length blip cannot express this, and the first cut of this test was decorative
     * because of it.** RFC 9002 §6.2.1 doubles the PTO on each consecutive fire and quiche does not
     * always bring it back down between stalls: measured here, the timer was 246ms entering the first
     * stall, 1.590s entering the second and 2.355s entering the third — so three 1.02s blips contained
     * *two* expiries in total, all of them in round one, and a lifetime tally sailed through. Sizing
     * the stall by the evidence rather than by the clock is what makes the mutation fail.
     */
    @Test
    fun separateBlipsDoNotAccumulateIntoAMigration() =
        runTest {
            wrapTestBody {
                val run = blipRoundsUnder(SILENT_PATH_THRESHOLD)
                run.attemptsPerRound.forEachIndexed { round, attempts ->
                    assertEquals(
                        0,
                        attempts,
                        "after ${round + 1} separate stall(s), each of them under the threshold " +
                            "on its own, the connection migrated. The run of " +
                            "unanswered expiries is not being cleared when the path answers, so it " +
                            "is a lifetime tally rather than a consecutive one — every long-lived " +
                            "connection reaches the threshold eventually, on no evidence at all. " +
                            "dark ms per round: ${run.darkMillisPerRound}",
                    )
                }
                // The two premises, because this test spent a release asserting neither. Without the
                // first it can pass with stalls too short to produce any evidence to accumulate;
                // without the second it can pass with stalls so long that "must not migrate" is the
                // wrong answer — which is what it did, at 20.3s. See [BLIP_ROUND_LIMIT].
                assertTrue(
                    run.firesPerRound.sum() >= SILENT_PATH_EXPIRY_THRESHOLD,
                    "the stalls produced ${run.firesPerRound} unanswered expiries in total, which never " +
                        "reaches the $SILENT_PATH_EXPIRY_THRESHOLD a lifetime tally would have had to " +
                        "cross — so a tally and a run are indistinguishable in this run and zero " +
                        "migrations proves nothing about which one the driver keeps",
                )
                run.darkMillisPerRound.forEachIndexed { round, dark ->
                    assertTrue(
                        dark.milliseconds <= BLIP_ROUND_LIMIT,
                        "round $round was dark for ${dark.milliseconds}, past the $BLIP_ROUND_LIMIT that " +
                            "keeps these stalls blips. A stall longer than $SILENT_PATH_PATIENCE *should* " +
                            "re-home — that is #574 — so asserting no migration across one asserts the " +
                            "defect. Rounds: ${run.darkMillisPerRound}",
                    )
                }
                assertTrue(
                    run.datagramsSwallowed >= BLIP_MIN_SWALLOWED * BLIP_ROUNDS,
                    "only ${run.datagramsSwallowed} datagram(s) were swallowed across " +
                        "$BLIP_ROUNDS stalls, so the data plane was never meaningfully dark",
                )
                assertEquals(
                    0,
                    run.probePathsOpened,
                    "no migration was recorded but ${run.probePathsOpened} probe path(s) were opened",
                )
            }
        }

    /**
     * **Where the margin actually is**, asserted rather than written down — the "holds" half.
     *
     * [SILENT_PATH_EXPIRY_THRESHOLD] is 4 because Chromium uses 4, and the honest question is how much
     * room that leaves. Measured here: the guard holds at 4 **and at 3**.
     *
     * ⚠️ At 2 the scenario stops *completing* — it dies on a 1m virtual-time `withTimeout` inside the
     * run rather than on the migration assertion — so "the boundary is at 2" is NOT asserted here. That
     * distinction is the point: a test that went red at 2 for an uncharacterised reason would read as
     * "the margin is one step" while actually proving something else. One step of margin below the
     * shipped value is what is measured and what is claimed.
     *
     * Two things this buys that a comment could not:
     *  - the sweep that established it ran on one host by editing a `const val`; this runs on every
     *    backend the shared suite runs on, each linking its own `libquiche`, so the boundary is
     *    checked against quiche's real loss-detection accounting rather than one platform's;
     *  - it is self-mutation-proving. A change that moves the boundary — in the predicate, in the
     *    reset, or in quiche's own `total_pto_count` semantics — fails this test instead of
     *    silently leaving the shipped value with less margin than the number implies.
     *
     * ⚠️ The #385 blip guard is NOT the one that discriminates here: it passes at 4, 3, 2 and 1,
     * because a 1.02s excursion is blocked by the time floor, not by the count. Reading a green
     * [aBlipTheLengthOfThe385ExcursionCostsNoMigration] as protection against a bad count is the
     * mistake these tests exist to prevent.
     *
     * ⚠️ One threshold per test body on purpose: two [withMigrationSim] runs in a single [runTest]
     * leave the first run's driver loops on the test scheduler, and the second run's establishment
     * budget then expires in virtual time before it can connect.
     *
     * ⚠️ Only one threshold is exercised here. A test at the shipped value would be a second run of
     * [separateBlipsDoNotAccumulateIntoAMigration] with identical seed, options and impairment — the
     * most expensive scenario in this file, re-run per backend for no new information — so the margin
     * is measured at the step below and nowhere else.
     */
    @Test
    fun separateBlipsDoNotAccumulateOneExpiryBelowTheShippedThreshold() = assertBlipMarginHolds(SILENT_PATH_EXPIRY_THRESHOLD - 1)

    private fun assertBlipMarginHolds(expiries: Long) =
        runTest {
            wrapTestBody {
                val run = blipRoundsUnder(SilenceThreshold(expiries, SILENT_PATH_MINIMUM_SILENCE))
                assertEquals(
                    BLIP_ROUNDS,
                    run.attemptsPerRound.size,
                    "the run did not complete every round, so a migration count read from it means nothing",
                )
                // Per round, not just the last: a migration in round 0 should name round 0, rather than
                // surfacing two rounds later as an echo that never came back.
                run.attemptsPerRound.forEachIndexed { round, attempts ->
                    assertEquals(
                        0,
                        attempts,
                        "at a threshold of $expiries expiries, ${round + 1} separate stall(s) — each under " +
                            "the threshold on its own — bought a migration, so the shipped " +
                            "$SILENT_PATH_EXPIRY_THRESHOLD has less margin than these tests assume",
                    )
                }
                // The same two premises the shipped-threshold guard checks. Without them a run that
                // never went dark, or that opened a probe path without recording an attempt, passes.
                assertTrue(
                    run.datagramsSwallowed >= BLIP_MIN_SWALLOWED * BLIP_ROUNDS,
                    "only ${run.datagramsSwallowed} datagram(s) were swallowed across $BLIP_ROUNDS stalls, " +
                        "so the data plane was never meaningfully dark and this margin is decorative",
                )
                assertEquals(
                    0,
                    run.probePathsOpened,
                    "no migration was recorded but ${run.probePathsOpened} probe path(s) were opened",
                )
            }
        }

    /** How a dark path's episode ended for [aPathThatGoesDarkUnderAWritingApplicationIsDeclaredSilentWithinThePatience]. */
    private sealed interface Detection {
        /** The reactor started probing [after] the path went dark. */
        data class Probed(
            val after: Duration,
        ) : Detection {
            override fun toString() = "probed $after after it went dark"
        }

        /** The connection closed without the path ever being declared silent. */
        data object ClosedFirst : Detection {
            override fun toString() = "never probed before the connection closed"
        }
    }

    private companion object {
        /** When the link releases the server's HANDSHAKE_DONE in [aNetworkChangeBeforeTheHandshakeIsConfirmedMigratesOnceItIs]. */
        val CONFIRMATION_HELD_UNTIL = 3.seconds

        /** Release, one-way latency and the validation round trip, with room. */
        val MIGRATION_AFTER_CONFIRMATION_WITHIN = 5.seconds

        /** A slow cellular path: 800 ms round trip. */
        val SLOW_PATH_ONE_WAY = 400.milliseconds

        /** Loss on it, so the reply needs retransmissions to arrive whole. */
        const val SLOW_PATH_LOSS = 0.3

        /** A reply several congestion windows long. */
        const val SLOW_REPLY_BYTES = 34 * 1024

        /** The link the connection is established on, and the one it hands off to. Ids are arbitrary. */
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val CELLULAR = NetworkId.Link(NetworkKind.Cellular, 2L)

        /** Dead-link attempts before the standby link attaches, in the backoff-cutting scenario. */
        const val FAILED_BEFORE_ATTACH = 3

        /**
         * The reactor's backoff after its third failed attempt (250ms doubling). A standby link that
         * attaches inside it must not wait it out.
         */
        val BACKOFF_AFTER_THIRD_ATTEMPT = 1.seconds

        /**
         * How long the real connection survived on its dead path before `IdleTimeout` killed it, on the
         * 2026-08-23 walk (30s, RFC 9000 §10.1). Used as the sim's idle timeout so "did the reactor
         * recover in time" is decided by the deadline the field actually gave us rather than by a number
         * chosen to make a test pass — the same constant, and the same reasoning, as
         * `AutoMigrationReactorTests.idleTimeoutInTheField`.
         */
        val IDLE_TIMEOUT_IN_THE_FIELD = 30.seconds

        /**
         * How long the 71h Android walk's `ConnectivityManager` kept calling a dead Wi-Fi link
         * `validated=true` before the reactor was handed anything: 11.5s, 11.5s and 11.9s across the
         * three real handoffs, 17 failed echoes in each. The smallest of those is the bound
         * [aDeadPathReHomesWhileTheMonitorStillCallsTheLinkHealthy] holds the data-plane trigger to —
         * a trigger no faster than the signal it exists to beat would be no fix at all. It is a
         * measurement, never a threshold: nothing in production reads it.
         */
        val ANDROID_MONITOR_LAG = 11_500.milliseconds

        /** The 2026-09-24 walk probe's echo cadence (`echoIntervalMs=250`). */
        val WALK_ECHO_INTERVAL = 250.milliseconds

        /**
         * How long after the default link answers again a connection parked on the standby link must be
         * back on it. The 2026-09-26 walk paid 62.7h; this is the scale of the silence detection that
         * moved it off.
         */
        val STANDBY_RETURN_BOUND = 5.seconds

        /** How long after the move onto cellular the 2026-09-26 walk's Wi-Fi answered again. */
        val WIFI_BACK_AFTER_THE_MOVE = 400.milliseconds

        /** How often the dark-default scenario writes, so the standby path stays inside its idle timeout. */
        val STANDBY_KEEPALIVE = 5.seconds

        /** Long enough for the return schedule to reach its ceiling and stay there for several probes. */
        val DARK_DEFAULT_WATCH = 10.minutes

        /** A write cadence under the sim path's PTO, so no expiry fires at all: the walk's v4 connection 2. */
        val FAST_WRITE_INTERVAL = 100.milliseconds

        /** Room for the reactor to put its probe on the wire once silence is declared. */
        val UNANSWERED_WRITE_SLACK = 500.milliseconds

        /**
         * The cellular excursion #385 recorded on a real iPhone ride trace — Wi-Fi → cellular → Wi-Fi
         * in 1.02s — replayed here as what it looks like from *inside* the connection: the active path
         * stops carrying anything for 1.02s and then comes back. Stated to three digits because it is
         * quoted, not chosen.
         */
        val BLIP_385 = 1_020.milliseconds

        /**
         * Datagrams the blip must have swallowed for
         * [aBlipTheLengthOfThe385ExcursionCostsNoMigration] to be measuring anything. Measured on this
         * rig at 4 (the write in flight plus two PTO probes); three leaves room for the seeded
         * sequence to shift without the guard turning into a green that means nothing.
         */
        const val BLIP_MIN_SWALLOWED = 3

        /**
         * Stalls [separateBlipsDoNotAccumulateIntoAMigration] runs back to back, and the unanswered PTO
         * fires each one is held open for.
         *
         * Two fires is under the shipped threshold on its own — the #385 guard next door pins that from
         * the other side, measuring that the threshold has to be dropped to two before one stall of the
         * recorded length trips it. `BLIP_ROUNDS × DARK_ROUND_PTOS` is comfortably over it, which is the
         * whole arithmetic: a tally that never resets crosses inside this test and a run that resets
         * never does.
         */
        const val BLIP_ROUNDS = 4
        const val DARK_ROUND_PTOS = 2L

        /**
         * ⚠️ **Ceiling on one stall, and the reason this test stopped meaning what it said.**
         *
         * The rounds used to be sized by [DARK_ROUND_PTOS] alone, with no bound on how long two expiries
         * were allowed to take. They compound: a stall inflates the path's own RTT estimate (`srtt=540ms
         * rttvar=966ms` measured on a path that had been dark), so the next stall's two expiries cost
         * four times as much. Measured, the three "blips" this file asserted must not migrate were
         * **750ms, 4.8s and 20.3s** — and it was the 20.3s one that made the guard read as "a twenty
         * second blackout must not re-home", which is #574 itself, defended by a test named for #385.
         *
         * With this bound and [BLIP_SETTLE_ECHOES] between rounds, every stall is 700–750ms — shorter
         * than [BLIP_385], the longest excursion actually on record — and the tally still crosses.
         */
        val BLIP_ROUND_LIMIT = 2.seconds

        /**
         * Successful round trips between stalls, which is what walks the inflated RTT estimate back
         * down. Not padding: at four of them the later rounds contribute no expiries at all
         * (`fires=[2, 1, 1, 0]`) and the tally never reaches the threshold, so the test passes while
         * proving nothing. At twenty it is `fires=[2, 2, 2, 2]`.
         */
        const val BLIP_SETTLE_ECHOES = 20

        /**
         * Bound on one stall, so a round that can never see its fires fails loudly instead of hanging
         * the suite. Generous against a PTO that has already backed off to seconds, and virtual.
         */
        val DARK_ROUND_LIMIT = 60.seconds

        /**
         * One-way latencies [aBlipTheLengthOfThe385ExcursionCostsNoMigration] sweeps. The low end is
         * where a count-only threshold re-opens #385 (2/10/20ms bought a migration, 40/60/120ms did
         * not) and is also where #385's own trace lived — an iPhone on Wi-Fi, 10–30ms to a CDN edge.
         * Virtual time, so the whole sweep is free.
         */
        val BLIP_LATENCIES = listOf(2, 10, 20, 40, 60, 120).map { it.milliseconds }

        /**
         * Loss rates [aLossyPathIsNotASilentOne] sweeps on a path that is otherwise fine. 30% is well
         * past anything a usable link does; the point is that the expiry counter runs at all under
         * loss, not that the link is realistic.
         */
        val LOSSY_RATES = listOf(0.10, 0.20, 0.30)

        /** Echoes per loss rate — enough round trips that the expiry counter has time to run ahead. */
        const val LOSSY_ECHOES = 12

        /** Idle gap between lossy echoes, so the loss timer is armed and expiring rather than idle. */
        val LOSSY_GAP = 500.milliseconds

        /**
         * Read/write bound for [separateBlipsDoNotAccumulateIntoAMigration]. Each stall leaves the echo
         * waiting on the *next* PTO after the heal, and that gap has itself been doubling all test, so
         * this is deliberately far past any of them. Virtual.
         */
        val STALL_ECHO_TIMEOUT = 2.minutes

        /**
         * Quiet time after the blip has healed, before the "no migration" verdict is taken. Comfortably
         * past the fourth consecutive PTO of the *original* silence (3.675s from the last packet
         * received, at this rig's 120ms round trip), so a trigger that merely armed late would still be
         * caught. Virtual, so it is free.
         */
        val BLIP_SETTLE = 10.seconds

        /**
         * How much past its own idle timeout each arm of
         * [aDeadPathHandoffIsEndedByTheConnectionsOwnDeadline] waits for the connection to close.
         * Generous, and virtual: a tight bound would turn "did it die" into a race.
         */
        const val DEADLINE_SLACK = 4

        /**
         * Options for [aHandoffOntoALinkThatNeverAnswersBacksOffWithoutGivingUp].
         *
         * The two quiet windows in that test add up to longer than any real idle timeout, and a
         * blackholed probe brings back nothing to restart the timer, so the idle deadline is moved out
         * of the way deliberately — surviving a *field* deadline is
         * [aLostProbeIsRetriedUntilTheConnectionRehomes]'s assertion, and that test is about where the
         * asking stops.
         */
        fun quietHandoffOptions(monitor: SimNetworkMonitor) =
            migrationSimOptions(
                idleTimeout = 5.minutes,
                migration = MigrationPolicy.Automatic,
                networkMonitor = NetworkMonitorSource.Supplied(monitor),
            )

        /**
         * The `active_connection_id_limit` the field echo server advertised on the 2026-09-10 and
         * 2026-09-12 iPhone walks (read from the walk qlog's remote `parameters_set`): the old default,
         * which caps the client's spare pool at [WALK_PEER_SPARES] regardless of the client's own limit.
         */
        const val WALK_PEER_CID_LIMIT = 4L

        /** Spares a client holds against [WALK_PEER_CID_LIMIT]: the limit minus the id in use — one probe each. */
        const val WALK_PEER_SPARES = WALK_PEER_CID_LIMIT - 1

        /** The walk's server side: same ALPN and idle window as the client, the old CID limit. */
        fun walkPeerOptions(): QuicOptions =
            QuicOptions(
                alpnProtocols = listOf("migsim"),
                verifyPeer = false,
                idleTimeout = IDLE_TIMEOUT_IN_THE_FIELD,
                activeConnectionIdLimit = WALK_PEER_CID_LIMIT,
            )
    }
}
