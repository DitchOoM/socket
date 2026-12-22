@file:OptIn(com.ditchoom.http.client.HttpBindingApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.http
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.testkit.app.AppFiles
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.recordAppOn
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** What the shared pool has handed out and not got back: its largest size so far less what is idle now. */
private fun outstanding(): Int = BufferPool.io.stats().let { it.peakPoolSize - it.currentPoolSize }

private class Files : AppFiles {
    val written = LinkedHashMap<String, PlatformBuffer>()
    override val rawDirectory: String = "scratch/raw"

    override fun write(
        path: String,
        bytes: ReadBuffer,
    ): Boolean {
        val copy = BufferFactory.managed().allocate(maxOf(1, bytes.remaining()).bytes)
        copy.write(bytes.slice())
        copy.resetForRead()
        written[path] = copy
        return true
    }
}

private val orders = mapOf("GET /orders?page=1" to Canned(body = "one", wait = 120.milliseconds))

/** An app that never calls `shutdown()`: its owner ends with the scope it was made on. */
private suspend fun AppRun.appWithoutShutdown() {
    val owner = ConnectionScope(backgroundScope, config)
    val shop = Shop(owner.http(transport(ShopOrigin.dial), ShopOrigin, settings = httpSettings))
    shop.orders(1)
}

/**
 * A helper of the kit that ends an application's scope itself lets the graceful end of the connections run before it returns: a
 * cancelled scope ends its owner on the test's scheduler, and nothing steps the scheduler once `runTest` is over, so on wasm (where
 * linear memory is never collected) every run the connections held stayed out.
 */
class ScopeEndGivesBuffersBackTests {
    @Test
    fun recordAppOnReturnsAfterTheConnectionsOfACancelledAppGaveTheirBuffersBack() =
        runTest {
            val before = outstanding()
            val files = Files()
            val _ = recordAppOn(cannedNetwork(orders), "o.rec", HttpPeer.Default, files = files, where = RunsWhere.Local) { appWithoutShutdown() }
            files.written.values.forEach { it.freeNativeMemory() }
            assertEquals(before, outstanding(), "runs of the shared pool still out after recordAppOn returned")
        }

    @Test
    fun replayAppReturnsAfterTheConnectionsOfTheAppGaveTheirBuffersBack() =
        runTest {
            val file = recordShop(orders) { it.orders(1) }
            val before = outstanding()
            replayApp(recordingOf(file), HttpPeer.Default, realBytes = RealBytes.Allow) { appWithoutShutdown() }
            file.freeNativeMemory()
            assertEquals(before, outstanding(), "runs of the shared pool still out after replayApp returned")
        }
}
