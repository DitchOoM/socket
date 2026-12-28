@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.testkit.MemoryByteLink
import com.ditchoom.io.testkit.edge.MemoryKind
import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A machine that aborts with a code its link cannot carry made a mistake: it is thrown, and the link and its memory are given back all the same. */
class AbortTheLinkCannotCarryTests {
    @Test
    fun theThrowOfAnAbortStillClosesTheLinkAndGivesItsMemoryBack() =
        runTest {
            val memory = MemoryKind.PooledNative.memory()
            val link = CarriesSmallCodes(MemoryByteLink().apply { peerSends("go") })
            val session = Session(AbortsWith(RawCode(TOO_LARGE)), Limits.Default, Reconnect.Never)
            assertFailsWith<CodeOutOfRange> { session.runOn(Over(link, memory.factory)) }
            assertEquals(1, link.closes, "the link was closed")
            memory.assertHome()
        }

    private class CarriesSmallCodes(
        private val under: MemoryByteLink,
    ) : ByteLink by under {
        var closes = 0

        override suspend fun abort(code: EndCode) {
            if (code is WireCode && code.wire >= TOO_LARGE) throw CodeOutOfRange(code.wire)
            under.abort(code)
        }

        override suspend fun close() {
            closes++
            under.close()
        }
    }

    private class Over(
        private val link: ByteLink,
        override val memory: BufferFactory,
    ) : Transport {
        override val clock: Clock get() = StandsStill

        override suspend fun run(session: Driven): End = drive(link, session, clock, Limits.Default, 1024.bytes, memory)

        override suspend fun idle(
            until: Nanos,
            redial: Redial,
        ) = Unit
    }

    private object StandsStill : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
    }

    /** Aborts once the peer spoke. */
    private class AbortsWith(
        private val code: EndCode,
    ) : Machine,
        MachineFactory {
        private var next: Next = Next.Idle

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = this

        override fun verdict(end: Failure): Failure = end

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            input.bytes.let { it.position(it.limit()) }
            next = Next.abort(code)
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = next

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private companion object {
        const val TOO_LARGE = 1_000L
    }
}
