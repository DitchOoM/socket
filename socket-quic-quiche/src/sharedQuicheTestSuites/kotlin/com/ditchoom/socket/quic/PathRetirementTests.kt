@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * How the 4.x driver spends the source connection ids a peer at its `active_connection_id_limit` holds: after a move it
 * pushes the left path's id out with Retire Prior To, unless the peer still holds an unused one, and it reads which
 * retirements show a peer that frees paths. The core client has no push-out yet: against a stock quiche server it moves
 * three times and the fourth move's probes go unanswered. These tests stay until that is decided for the core.
 *
 * They run on [runTest]'s single-threaded virtual scheduler with [StubQuicheApi] scripting quiche.
 */
class PathRetirementTests {
    private val bufferFactory = BufferFactory.deterministic()

    /**
     * Fake pinned sockaddrs, never dereferenced — [StubQuicheApi] decodes them from its registry.
     * First-page addresses can never collide with a real allocation (see PathValidationTimeoutTests).
     */
    private val peerAddr = 0x1100L
    private val primaryAddr = 0x1200L
    private val primaryPort = 40000
    private val probePortBase = 41000

    /**
     * A [UdpChannel] double that reports the three lifecycle facts retirement is about: datagrams
     * egressed ([sendCount]), the socket closed ([closeCount]), and the reader loop actually ended
     * ([readerCancelled] — completed from the `finally` around the parked receive, so its completion
     * is the reader's own last act, not an inference).
     */
    private class RetirementChannel : UdpChannel {
        var sendCount = 0
            private set
        var closeCount = 0
            private set
        val readerCancelled = CompletableDeferred<Unit>()

        override suspend fun receive(buffer: PlatformBuffer): Int {
            try {
                awaitCancellation()
            } finally {
                readerCancelled.complete(Unit)
            }
        }

        override suspend fun send(
            buffer: PlatformBuffer,
            len: Int,
            target: SendTarget,
        ): SendOutcome {
            sendCount++
            return SendOutcome.Sent
        }

        override fun close() {
            closeCount++
        }
    }

    /** Counts `recvInfoFree` so "the primary's recv_info must NOT be freed at migration" is measured. */
    private class CountingFreeApi(
        delegate: QuicheApi,
    ) : QuicheApi by delegate {
        var recvInfoFrees = 0
            private set

        override fun recvInfoFree(info: QuicheRecvInfo) {
            recvInfoFrees++
        }
    }

    /**
     * Mints a distinct synthetic sockaddr per opened path and registers it with the stub, so each
     * path decodes to its own [PathKey] (see `ScriptedPathFactory` in PathValidationTimeoutTests).
     * [collideFirstPathWithPort] registers the FIRST opened path under that port instead — the
     * wildcard-bind edge case where the OS hands back the 4-tuple the active path already occupies.
     */
    private class RetirementPathFactory(
        private val api: StubQuicheApi,
        private val portBase: Int,
        private val collideFirstPathWithPort: Int? = null,
        override val localEndpointSupport: LocalEndpointSupport = LocalEndpointSupport.Bindable,
    ) : UdpChannelFactory {
        val channels = mutableListOf<RetirementChannel>()
        val opened: Int get() = channels.size

        var releases = 0
            private set

        /** The IPv4 address the next path binds on — where the platform routes from. Another address is another link. */
        var route: Long = STUB_LOOPBACK_V4

        fun portOfPath(index: Int): Int = portBase + index

        fun sockAddrOfPath(index: Int): Long = SOCKADDR_BASE + index * SOCKADDR_STRIDE

        override suspend fun openPath(
            localHost: String?,
            localPort: Int,
        ): NewPath {
            val index = channels.size + 1
            val sockAddr = SOCKADDR_BASE + index * SOCKADDR_STRIDE
            val port =
                if (index == 1 && collideFirstPathWithPort != null) collideFirstPathWithPort else portOfPath(index)
            api.registerSockAddr(sockAddr, port, route)
            val channel = RetirementChannel()
            channels += channel
            return NewPath(
                channel = channel,
                localSockAddrAddress = sockAddr,
                localSockAddrLength = 16,
                localEndpoint = QuicLocalEndpoint("127.0.0.1", port),
                release = { releases++ },
            )
        }

        private companion object {
            const val SOCKADDR_BASE = 0x3000L
            const val SOCKADDR_STRIDE = 0x100L
        }
    }

    private inner class Fixture(
        collideFirstPathWithPort: Int? = null,
        /**
         * The spare destination CIDs the stub reports, fixed for the test. Above the driver's reserve
         * a retry can afford a fresh socket; at it, a retry on the kept path's link probes that path.
         */
        spares: Long = 4L,
    ) {
        val stub =
            StubQuicheApi().apply {
                established = true
                // The peer issued spare destination CIDs, so handleMigrate reaches the probe
                // instead of answering NoSpareConnectionId.
                availableDcids = spares
                registerSockAddr(primaryAddr, primaryPort)
            }
        val api = CountingFreeApi(stub)
        val factory = RetirementPathFactory(stub, probePortBase, collideFirstPathWithPort)
        val primaryChannel = RetirementChannel()

        val driver =
            QuicheDriver(
                migration =
                    MigrationCapability.Supported(
                        peer = PinnedSockAddr(peerAddr, 16),
                        primaryLocal = PinnedSockAddr(primaryAddr, 16),
                        channelFactory = factory,
                    ),
                rawApi = api,
                conn = QuicheConn(1L),
                bufferFactory = bufferFactory,
                recvInfo = PRIMARY_RECV_INFO,
                sendInfo = QuicheSendInfo(1L),
                udpChannel = primaryChannel,
                // No primary reader loop: nothing ever delivers a datagram here. Probed paths still
                // start their own readers via handleMigrate, which is what the reader assertions use.
                role = QuicRole.Client,
                ingress = DatagramIngress.ExternalPump,
                driverContext = EmptyCoroutineContext,
            )

        /** Ask the driver to migrate, exactly as every platform `QuicScope.migrate` does. */
        suspend fun migrate(): CompletableDeferred<MigrationResult> {
            val deferred = CompletableDeferred<MigrationResult>()
            driver.commands.send(QuicheCmd.Migrate(MigrationTarget.FreshLocalEndpoint, deferred))
            return deferred
        }

        /**
         * Queue the peer's `Validated` answer for path [index] and a benign wake so the driver's
         * next `afterCommand` drains it. Callers `runCurrent()` after this; the migration result is
         * then completed (or the test's `isCompleted` assertion says why not).
         */
        suspend fun validate(
            index: Int,
            v4: Long = STUB_LOOPBACK_V4,
        ) {
            stub.pathEvents += StubPathEvent(QuichePathEventType.Validated, factory.portOfPath(index), v4)
            wake()
        }

        /** The mirror of [validate]: quiche gives up on path [index]'s PATH_CHALLENGE. */
        suspend fun failValidation(index: Int) {
            stub.pathEvents += StubPathEvent(QuichePathEventType.FailedValidation, factory.portOfPath(index))
            wake()
        }

        /** quiche evicts the path on [port] from its table, which is what frees that path's port. */
        suspend fun evict(port: Int) {
            stub.pathEvents += StubPathEvent(QuichePathEventType.Closed, port)
            wake()
        }

        /**
         * A peer with an `active_connection_id_limit` of 5 takes our ids 1–4, and four moves fill it: the push
         * after the fourth issues our id 5 with Retire Prior To 1, asking the peer to retire our id 0.
         */
        suspend fun fillAPeerLimitOfFiveWithFourMoves(scope: TestScope) {
            fillAPeerLimitWithOurIds(scope, 5L)
            for (move in 1..4) move(scope, move)
            assertEquals(5, stub.newScidCalls, "the fourth move did not push the original path's id out")
        }

        /** A peer with an `active_connection_id_limit` of [limit] takes our ids 1 to [limit] - 1 beside the handshake id. */
        suspend fun fillAPeerLimitWithOurIds(
            scope: TestScope,
            limit: Long,
        ) {
            stub.peerActiveConnIdLimit = limit
            stub.scidsLeft = limit - 1
            stub.activeScidCount = limit.toInt()
            scope.runCurrent()
            wake()
            scope.runCurrent()
            wake()
            scope.runCurrent()
            assertEquals(limit.toInt() - 1, stub.newScidCalls, "the peer's limit of $limit was not filled with our ids")
        }

        /**
         * The peer retires our ids [seqs] in the datagram that also frees their slots, so quiche has room for as many
         * new ids on the wake that reads it.
         */
        suspend fun peerRetiresAndFreesSlots(
            scope: TestScope,
            vararg seqs: Int,
        ) {
            stub.peerRetires(*seqs)
            stub.scidsLeft += seqs.size
            wake()
            scope.runCurrent()
        }

        /** Move [index], which must succeed, and give the driver the wake after it. */
        suspend fun move(
            scope: TestScope,
            index: Int,
        ) {
            val result = migrate()
            scope.runCurrent()
            validate(index)
            scope.runCurrent()
            result.assertSucceeded()
            wake()
            scope.runCurrent()
        }

        /** One benign driver-loop wake (a no-op stream open), so `afterCommand` runs again. */
        suspend fun wake() {
            driver.commands.send(QuicheCmd.OpenStream(CompletableDeferred()))
        }
    }

    private fun CompletableDeferred<MigrationResult>.assertSucceeded(): MigrationResult.Succeeded {
        assertTrue(isCompleted, "migrate() never completed — the Validated event was not consumed")
        val result = getCompleted()
        assertIs<MigrationResult.Succeeded>(result, "migration did not succeed — cannot assert retirement: $result")
        return result
    }

    /**
     * **At the peer's limit, a migration pushes the left path's source id out.** quiche links one of
     * our source ids to each path the peer answered on, and only the peer's RETIRE_CONNECTION_ID unlinks
     * it; a peer that retires nothing on its own leaves the left path's id occupying a slot, and once all
     * are linked the next probe is refused. With no capacity left (`scids_left` = 0), the switch must be
     * followed by exactly one new id issued with retire_if_needed (Retire Prior To past the lowest), and
     * no more on later wakes.
     */
    @Test
    fun aMigrationAtThePeersLimitIssuesOneIdThatRetiresTheLeftPathsId() =
        runTest {
            val f = Fixture()
            f.stub.scidsLeft = 0L
            f.driver.start(this)
            try {
                runCurrent()
                f.wake()
                runCurrent()
                assertEquals(0, f.stub.newScidCalls, "at the limit with nothing left behind, no id is owed")

                val result = f.migrate()
                runCurrent()
                f.validate(1)
                runCurrent()
                result.assertSucceeded()
                f.wake()
                runCurrent()
                assertEquals(1, f.stub.newScidCalls, "the left path's source id was never pushed out")

                f.wake()
                runCurrent()
                assertEquals(1, f.stub.newScidCalls, "one left path owes one id, not one per wake")
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **At the peer's limit with unused ids of ours left, a migration pushes nothing out.** The peer still
     * holds ids no path of it uses, so the next probe has one; issuing at the limit would have the peer hold
     * one id more than it allowed until it applies Retire Prior To, and xquic closes the connection for that
     * (CONNECTION_ID_LIMIT_ERROR) the moment our client first migrates.
     */
    @Test
    fun aMigrationAtThePeersLimitPushesNothingOutWhileThePeerHoldsAnUnusedIdOfOurs() =
        runTest {
            val f = Fixture()
            f.stub.scidsLeft = 0L
            f.stub.activeScidCount = 8
            f.driver.start(this)
            try {
                runCurrent()
                val result = f.migrate()
                runCurrent()
                f.validate(1)
                runCurrent()
                result.assertSucceeded()
                f.wake()
                runCurrent()
                assertEquals(0, f.stub.newScidCalls, "an id was issued at the peer's limit although it held six unused ones")
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **A peer that frees paths still has the left path's id pushed out when no id of ours is unused.**
     * Freeing paths is not retiring our ids: s2n-quic retires our handshake id unasked, which marks it as
     * freeing paths, yet retires none of the ids its left paths hold, and quiche cannot open a path without
     * a source id of ours free. Every id the peer holds is still linked, so once every one is linked, a move is followed by a push.
     */
    @Test
    fun aPeerThatFreesPathsStillGetsTheLeftPathsIdPushedOutWhenNoIdOfOursIsUnused() =
        runTest {
            val f = Fixture()
            f.stub.peerActiveConnIdLimit = 3L
            f.stub.scidsLeft = 0L
            f.stub.activeScidCount = 3
            f.stub.peerRetires(0)
            f.driver.start(this)
            try {
                runCurrent()
                f.wake()
                runCurrent()
                val first = f.migrate()
                runCurrent()
                f.validate(1)
                runCurrent()
                first.assertSucceeded()
                f.wake()
                runCurrent()
                assertEquals(0, f.stub.newScidCalls, "after one move the peer still holds an unused id of ours")

                val second = f.migrate()
                runCurrent()
                f.validate(2)
                runCurrent()
                second.assertSucceeded()
                f.wake()
                runCurrent()
                assertEquals(1, f.stub.newScidCalls, "a peer that retired an id unasked was taken to hold an unused one")
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **A retirement no Retire Prior To asked for shows the peer frees paths, whatever it did with the ask.**
     * mvfst (run 45763399479): its limit of 5 is full after four moves, the id pushed out after the fourth asks
     * it to retire our id 0 (Retire Prior To 1), and it retires our id 3 instead, the id of a path it left.
     * One retirement for one ask, but not the one asked for: the fifth move is probed.
     */
    @Test
    fun aRetirementAboveRetirePriorToShowsThePeerFreesPathsThoughTheAskWentUnanswered() =
        runTest {
            val f = Fixture()
            f.driver.start(this)
            try {
                f.fillAPeerLimitOfFiveWithFourMoves(this)
                f.stub.peerRetires(3)
                f.wake()
                runCurrent()

                val fifth = f.migrate()
                runCurrent()
                f.validate(5)
                runCurrent()
                fifth.assertSucceeded()
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **A retirement read on the wake that issues the id it makes room for was not asked for by that id.** kwik
     * (run 45772979122, limit 3): it retires our handshake id at 1991.7 ms, right after move 1 and before any Retire
     * Prior To of ours, and its datagram frees the slot our id 3 is issued into at 1994.1 ms. The driver issued
     * first and judged the retirement after, against the Retire Prior To that issue set, so it took the retirement
     * as asked and refused move 3.
     */
    @Test
    fun aRetirementMadeBeforeTheIssueOnTheSameWakeWasUnaskedKwik() =
        runTest {
            val f = Fixture()
            f.driver.start(this)
            try {
                f.fillAPeerLimitWithOurIds(this, 3L)
                f.move(this, 1)
                f.peerRetiresAndFreesSlots(this, 0)
                assertEquals(3, f.stub.newScidCalls, "the slot the retirement freed was not refilled")
                f.move(this, 2)

                val third = f.migrate()
                runCurrent()
                f.validate(3)
                runCurrent()
                third.assertSucceeded()
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **The same order before any move.** quinn (run 45772979122, limit 5): it retires our handshake id at 112.4 ms,
     * once our ids 1-4 have arrived, and our id 5 fills the freed slot at 113.9 ms. Every move after that fits;
     * judged against the Retire Prior To of the issue that followed it, the retirement looked asked and move 5 was
     * refused.
     */
    @Test
    fun aRetirementMadeBeforeTheIssueOnTheSameWakeWasUnaskedQuinn() =
        runTest {
            val f = Fixture()
            f.driver.start(this)
            try {
                f.fillAPeerLimitWithOurIds(this, 5L)
                f.peerRetiresAndFreesSlots(this, 0)
                assertEquals(5, f.stub.newScidCalls, "the slot the retirement freed was not refilled")
                for (move in 1..4) f.move(this, move)

                val fifth = f.migrate()
                runCurrent()
                f.validate(5)
                runCurrent()
                fifth.assertSucceeded()
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **The retirement a Retire Prior To asked for frees no path.** The partner of the test above: a quiche peer
     * retires our id 0 as asked and links a fresh id to the path it left, so it still holds five paths and the
     * fifth move is refused unprobed.
     */
    @Test
    fun theRetirementRetirePriorToAskedForLeavesAPeerLimitOfFiveFullAfterFourMoves() =
        runTest {
            val f = Fixture()
            f.driver.start(this)
            try {
                f.fillAPeerLimitOfFiveWithFourMoves(this)
                f.stub.peerRetires(0)
                f.wake()
                runCurrent()

                val fifth = f.migrate()
                runCurrent()
                assertEquals(MigrationResult.Unmoved.Failed.NoSpareConnectionId, fifth.await())
                assertEquals(4, f.factory.opened, "a socket was opened for a move the peer cannot admit")
            } finally {
                f.driver.destroy()
            }
        }

    /**
     * **A peer with room for two paths that frees none gets no probe it would drop.** Its
     * `active_connection_id_limit` of 2 caps the paths it holds at two; once the client has moved off the
     * original path, and the peer has retired nothing it was not asked to, a move to a new 4-tuple is
     * answered NoSpareConnectionId at once, with no socket opened and no probe sent.
     */
    @Test
    fun aSecondMoveAgainstAPeerWithRoomForTwoPathsIsRefusedWithoutAProbe() =
        runTest {
            val f = Fixture()
            f.stub.peerActiveConnIdLimit = 2L
            f.driver.start(this)
            try {
                runCurrent()
                val first = f.migrate()
                runCurrent()
                f.validate(1)
                runCurrent()
                first.assertSucceeded()

                val second = f.migrate()
                runCurrent()
                assertEquals(MigrationResult.Unmoved.Failed.NoSpareConnectionId, second.await())
                assertEquals(1, f.factory.opened, "a socket was opened for a move the peer cannot admit")
            } finally {
                f.driver.destroy()
            }
        }

    private companion object {
        /** [StubQuicheApi]'s default `sockAddrV4` answer for a registered sockaddr (127.0.0.1). */
        const val STUB_LOOPBACK_V4 = 0x7F000001L

        /** The recv_info the fixture's driver is built with, which is the primary path's. */
        val PRIMARY_RECV_INFO = QuicheRecvInfo(1L)
    }
}
