@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramsTruncated
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.CutDatagrams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** What an observer hears of dropped datagrams: all of them, in few words, since a stranger decides how many there are. */
class CutDatagramsTests {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)

    private fun TestScope.cut() =
        CutDatagrams(64.bytes).apply {
            val config = TransportConfig.Default.observe(DatagramLayer.Warning, recorder)
            tellTo(config.watch, Where.Link("udp"), testScheduler.virtualClocks().monotonic)
        }

    private fun told() =
        recorder
            .recording()
            .of(DatagramLayer)
            .map { it.fact }
            .filterIsInstance<DatagramsTruncated>()
            .map { it.count }

    @Test
    fun aFloodIsOneFactASecondThatNamesThemAll() =
        runTest {
            val cut = cut()
            repeat(3_000) {
                cut.drop()
                advanceTimeBy(1.milliseconds)
            }
            assertEquals(listOf(1L, 1_000L, 1_000L), told())
            cut.tellRest()
            assertEquals(listOf(1L, 1_000L, 1_000L, 999L), told(), "the channel closed")
            assertEquals(3_000L, cut.count)
        }

    @Test
    fun oneThatComesAloneIsToldAtOnceAndNotAgainAtTheClose() =
        runTest {
            val cut = cut()
            cut.drop()
            assertEquals(listOf(1L), told())
            cut.tellRest()
            assertEquals(listOf(1L), told())
        }
}
