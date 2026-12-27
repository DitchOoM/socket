@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.bytes
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.chunk.KeptMemory
import com.ditchoom.io.readEach
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * HTTP/2: paused downloads whose content came in between that of a download that is read. Each of their pieces lies in a read buffer that is
 * otherwise the live download's: held where it lies, 1 KiB keeps 4 KiB, and the link's bound is reached long before the windows are full.
 */
class PausedBesideLiveTest {
    @Test
    fun twentyPausedDownloadsStopNeitherALiveOneNorSmallCalls() = pausedBesideALiveOne(20)
}

private const val WINDOW = 16_384L
private const val READ_BUFFER = 4096L

/** [count] paused downloads beside a live one, on a link that may hold what their windows need ([KeptMemory]) and no more. */
internal fun pausedBesideALiveOne(count: Int) =
    runTest {
        val memory = CountedMemory()
        val config =
            TransportConfig.Default
                .withIo(
                    TransportConfig.Default.io.withReadBufferSize(READ_BUFFER.bytes),
                ).withBufferFactory(memory)
        val link = KeptMemory.linkFor((count + 1L) * WINDOW, count, READ_BUFFER)
        val on = HeldDownloads(this, windowsOf(WINDOW.bytes), config.withHeldBytes(link.bytes))
        on.completesAtOnce()
        val before = memory.heldBytes
        var live = 0L
        val reading =
            async {
                on.http.get("http://files.test/live") {
                    body
                        .readEach {
                            live += remaining
                            skip()
                        }.let { }
                }
            }
        val paused = List(count) { on.holds("/drip") }
        var most = 0L
        val rounds = (on.window.inWholeBytes / HeldDownloads.DRIP).toInt() + 2
        repeat(rounds) {
            val was = live
            delay(count.toLong())
            runCurrent()
            assertTrue(
                live >= was + (count - 1L) * HeldDownloads.LIVE,
                "round $it: the live download got ${live - was} octets in $count ms",
            )
            on.completesAtOnce()
            most = maxOf(most, memory.heldBytes - before)
        }
        assertEquals(List(count) { on.window.inWholeBytes }, paused.map { it.taken() }, "each its window, and no more")
        val unread = count * on.window.inWholeBytes
        assertTrue(most <= link / 8 + unread + 2 * count * READ_BUFFER, "$most bytes hold $unread of $count paused downloads")
        on.liveEnds.complete(Unit)
        for (one in paused) one.wholeOf(on.content)
        assertIs<HttpResult.Success<*>>(reading.await())
    }
