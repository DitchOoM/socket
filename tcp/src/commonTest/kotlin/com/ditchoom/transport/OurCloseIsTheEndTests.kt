@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.MiB
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.MemoryLink
import com.ditchoom.tcp.Tcp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Once our side asked the link to close, its end is ours; before that, the end is whatever the link met first. Both orders are
 * forced: the peer's cut (an end without close_notify) comes before the ask, or after it, with a read waiting or one that
 * comes later.
 */
class OurCloseIsTheEndTests {
    private fun watched(link: MemoryLink): Recorder<*> {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        link.linkReads.observe(TransportConfig.Default.observe(Tcp.Info, recorder).watch, Where.Link("tcp#1"), Tcp)
        return recorder
    }

    private fun endTold(recorder: Recorder<*>): End =
        recorder
            .recording()
            .of(Tcp)
            .map { it.fact }
            .filterIsInstance<Ended>()
            .single()
            .end

    private suspend fun MemoryLink.readEnd(): Failure {
        val link =
            object : ByteIn {
                override val readPolicy: Deadline = Deadline.UntilClosed
                override val scopedReads = linkReads
            }
        return link.read { }.fold({ error("read $it") }, { it })
    }

    @Test
    fun aCutAfterTheAskEndsAReadThatWasWaitingAsOurs() =
        runTest {
            val link = MemoryLink()
            val recorder = watched(link)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { link.readEnd() }
            link.linkReads.askedClose(CloseWaits.Nothing)
            link.lose(LossKind.EndUnconfirmed)
            assertEquals<Failure>(LinkFailures.weClosed, waiting.await())
            assertEquals<Failure>(LinkFailures.weClosed, link.readEnd())
            link.linkReads.close()
            assertEquals<End>(LinkFailures.weClosed, endTold(recorder))
        }

    @Test
    fun aCutAfterTheAskEndsTheNextReadAsOursToo() =
        runTest {
            val link = MemoryLink()
            val recorder = watched(link)
            link.linkReads.askedClose(CloseWaits.Nothing)
            link.lose(LossKind.EndUnconfirmed)
            assertEquals<Failure>(LinkFailures.weClosed, link.readEnd())
            link.linkReads.close()
            assertEquals<End>(LinkFailures.weClosed, endTold(recorder))
        }

    @Test
    fun aCutBeforeTheAskStaysTheEndTheLinkWasToldButEveryReadAfterTheAskIsOurs() =
        runTest {
            val link = MemoryLink()
            val recorder = watched(link)
            link.lose(LossKind.EndUnconfirmed)
            assertEquals<Failure>(LinkFailures.unconfirmed, link.readEnd())
            link.linkReads.askedClose(CloseWaits.Nothing)
            assertEquals<Failure>(LinkFailures.weClosed, link.readEnd())
            link.linkReads.close()
            assertEquals<End>(LinkFailures.unconfirmed, endTold(recorder))
        }

    @Test
    fun aCutBeforeTheAskReachesAWaitingReadFirstAndTheAskChangesNothingForIt() =
        runTest {
            val link = MemoryLink()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { link.readEnd() }
            link.lose(LossKind.EndUnconfirmed)
            assertEquals<Failure>(LinkFailures.unconfirmed, waiting.await())
            link.linkReads.askedClose(CloseWaits.Nothing)
        }
}
