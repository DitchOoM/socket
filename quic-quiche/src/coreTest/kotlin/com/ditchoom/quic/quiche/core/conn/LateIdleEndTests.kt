package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.CoreTestRules
import com.ditchoom.quic.quiche.core.testing.RigMemory
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A phone's radio comes back after the server's idle timeout, and the server answers with a stateless reset, which quiche records nothing of.
 * Nothing had come for the idle time: that is the end's name, not "no error recorded". The stub's peer has an idle timeout of 10 s.
 */
class LateIdleEndTests {
    /** The loop hands the connection a datagram that arrived. */
    private class Arrival(
        private val rig: ConnRig,
        private val bytes: NativeBytes,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) =
            rig.conn.received(bytes, 100, PathKey(4, 443, 0L, 0x7F000001L), rig.clock.at, rig.carried.read().ticket)

        override fun gone(end: ConnEnd) = Unit
    }

    private class Fixture(
        idle: IdleTimeout = IdleTimeout.Never,
    ) {
        private val api = StubQuicheApi()
        private val memory = RigMemory()
        private val bytes = memory.native(100)
        private val rig =
            ConnRig(
                api,
                SlotRules.forWaits(
                    WaitResolution(1_000_000L),
                    CoreTestRules.handshake,
                    CoreTestRules.close,
                    mismatch = MismatchResponse.Fail,
                    idle = idle,
                ),
                own = memory,
            )

        init {
            answer(Duration.ZERO)
        }

        fun answer(at: Duration) {
            pass(at, 1)
        }

        private fun pass(
            at: Duration,
            datagrams: Int,
        ) {
            repeat(datagrams) { rig.loop.port.submit(Arrival(rig, bytes)) }
            rig.pass(at.inWholeNanoseconds)
        }

        /** The peer's reset, [copies] times: quiche closes at the first and records nothing. */
        fun reset(
            at: Duration,
            copies: Int = 1,
        ): ConnEnd {
            api.onConnRecv = { api.closed = true }
            pass(at, copies)
            return rig.sink.ended.single()
        }
    }

    @Test
    fun aResetAfterThePeersIdleTimeoutIsTheIdleTimeout() {
        assertIs<ConnEnd.IdleTimeout>(Fixture().reset(12.seconds))
        assertIs<ConnEnd.IdleTimeout>(Fixture().reset(12.seconds, copies = 2))
    }

    /** RFC 9000 section 10.1: the shorter of the two counts, so a peer's own 10 s say nothing where ours are 3. */
    @Test
    fun ourOwnIdleTimeoutCountsWhereItIsTheShorter() {
        val ours = assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(3.seconds)).timeout
        assertIs<ConnEnd.IdleTimeout>(Fixture(ours).reset(4.seconds))
        assertSame(ConnEnd.NoErrorRecorded, Fixture().reset(4.seconds))
    }

    /** A server that lost its state resets a live connection: that is no idle timeout, however long the quiet before the last answer was. */
    @Test
    fun aResetSoonAfterAnAnswerIsNot() {
        val f = Fixture()
        f.answer(11.seconds)
        assertSame(ConnEnd.NoErrorRecorded, f.reset(11.seconds + 300.milliseconds))
    }

    /** An idle timeout under a second: the quiet that marks a reset is as long as the timeout, not a second. */
    @Test
    fun anIdleTimeoutUnderASecondCountsToo() {
        val ours = assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(500.milliseconds)).timeout
        assertIs<ConnEnd.IdleTimeout>(Fixture(ours).reset(700.milliseconds))
        assertSame(ConnEnd.NoErrorRecorded, Fixture(ours).reset(300.milliseconds))
    }
}
