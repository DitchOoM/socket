@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.http.client.HttpBindingApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.file.path.FilePath
import com.ditchoom.http.client.http
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.AppFiles
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.recordAppOn
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** What the shared pool has handed out and not got back: its largest size so far less what is idle now. */
private fun outstanding(): Int = BufferPool.io.stats().let { it.peakPoolSize - it.currentPoolSize }

private class Files : AppFiles {
    val written = LinkedHashMap<String, PlatformBuffer>()
    override val rawDirectory: FilePath = pathOf("scratch/raw")

    override fun write(
        path: FilePath,
        bytes: ReadBuffer,
    ): Boolean {
        val copy = BufferFactory.managed().allocate(maxOf(1, bytes.remaining()).bytes)
        copy.write(bytes.slice())
        copy.resetForRead()
        written[path.text] = copy
        return true
    }
}

private val orders = mapOf("GET /orders?page=1" to Canned(body = "one", wait = 120.milliseconds))

/** An app whose owner is made on its scope. [shutdown]: it ends the owner itself; otherwise the end of the scope does. */
private suspend fun AppRun.app(shutdown: Boolean) {
    val owner = ConnectionScope(backgroundScope, config)
    val shop = Shop(owner.http(transport(ShopOrigin.dial, ClientTls.Plaintext), ShopOrigin, settings = httpSettings))
    shop.orders(1)
    if (shutdown) owner.shutdown()
}

/**
 * A helper of the kit that ends an application's scope itself lets the graceful end of the connections run before it returns: a
 * cancelled scope ends its owner on the test's scheduler, and nothing steps the scheduler once `runTest` is over, so on wasm (where
 * linear memory is never collected) every run the connections held stayed out. The canned server of the test's network keeps its own
 * run until the test ends, so each case compares the runs a helper leaves out for an app that never calls `shutdown()` with those for
 * an app that does: they must be the same.
 */
class ScopeEndGivesBuffersBackTests {
    private suspend fun TestScope.recordLeavesOut(shutdown: Boolean): Int {
        val before = outstanding()
        val files = Files()
        val _ =
            recordAppOn(cannedNetwork(orders), pathOf("o.rec"), HttpPeer.Default, files = files, where = RunsWhere.Local) { app(shutdown) }
        files.written.values.forEach { it.freeNativeMemory() }
        return outstanding() - before
    }

    private suspend fun TestScope.replayLeavesOut(
        shutdown: Boolean,
        peer: HttpPeer = HttpPeer.Default,
    ): Int {
        val file = recordShop(orders) { it.orders(1) }
        val before = outstanding()
        replayApp(recordingOf(file), peer, realBytes = RealBytes.Allow) { app(shutdown) }
        file.freeNativeMemory()
        return outstanding() - before
    }

    @Test
    fun recordAppOnReturnsAfterTheConnectionsOfACancelledAppGaveTheirBuffersBack() =
        runTest {
            // The pool is the process's: what the test before this one still held comes back during the first run, which is not counted.
            val _ = recordLeavesOut(shutdown = true)
            val withShutdown = recordLeavesOut(shutdown = true)
            assertEquals(withShutdown, recordLeavesOut(shutdown = false), "runs of the shared pool still out after recordAppOn returned")
        }

    @Test
    fun replayAppReturnsAfterTheConnectionsOfTheAppGaveTheirBuffersBack() =
        runTest {
            // The pool is the process's: what the test before this one still held comes back during the first run, which is not counted.
            val _ = replayLeavesOut(shutdown = true)
            val withShutdown = replayLeavesOut(shutdown = true)
            assertEquals(withShutdown, replayLeavesOut(shutdown = false), "runs of the shared pool still out after replayApp returned")
        }

    /** An answer cut after its head: what the connection held of it goes back too. */
    @Test
    fun replayAppOfAnAnswerThatIsCutGivesItsBuffersBack() =
        runTest {
            val cut = HttpPeer.Default.withAnswersCutAfter(0)
            // The pool is the process's: what the test before this one still held comes back during the first run, which is not counted.
            val _ = replayLeavesOut(shutdown = true, cut)
            val withShutdown = replayLeavesOut(shutdown = true, cut)
            assertEquals(withShutdown, replayLeavesOut(shutdown = false, cut), "runs of the shared pool still out after the cut answer")
        }
}
