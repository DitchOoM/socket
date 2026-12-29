@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopGauge
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.testkit.flight.LoopBlockingError
import com.ditchoom.testkit.flight.guardLoops
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration

/** The process of [FfmFirstUseTests]: loads the binding, and says what the load left for the first calls. */
fun main() {
    val api = loadQuicheApi()
    println("unlinked after the load: " + unlinked().ifEmpty { listOf("LINKED") }.joinToString())
    val conns = List(2) { bareClient(api, it) }
    val held = holdEveryAccessorTheJdkWouldBuild()
    val answer =
        recordedBlocking {
            try {
                guardLoops { conns.mapIndexed { i, conn -> firstCallsOnALoop("first-use-$i", api, conn) }.awaitAll() }
                "CALLED"
            } catch (blocked: LoopBlockingError) {
                blocked.toString()
            } finally {
                held.countDown()
            }
        }
    println("a loop's first call: $answer")
    exitProcess(0)
}

/** The classes of downcall handles that are not initialised, asked of the JVM without initialising them. */
private fun unlinked(): List<String> {
    val unsafe = Class.forName("jdk.internal.misc.Unsafe")
    val jvm = unsafe.getMethod("getUnsafe").invoke(null)
    val open = unsafe.getMethod("shouldBeInitialized", Class::class.java)
    return listOf("HotCalls", "ConnCalls", "ConfigCalls", "ServerCalls", "PathCalls", "MultipathCalls", "SimulationCalls", "LibcCalls")
        .filter { open.invoke(jvm, Class.forName("com.ditchoom.quic.quiche.$it", false, QuicheApi::class.java.classLoader)) as Boolean }
}

/**
 * Stands where another loop stands while the JDK builds a layout's accessor for it: inside the JDK's own cache, at the layout's
 * entry. Whoever needs that cache for one of these layouts waits until the answer is counted down.
 */
@Suppress("UNCHECKED_CAST")
private fun holdEveryAccessorTheJdkWouldBuild(): CountDownLatch {
    val cache =
        Class
            .forName("jdk.internal.foreign.Utils\$1VarHandleCache")
            .getDeclaredField("HANDLE_MAP")
            .apply { isAccessible = true }
            .get(null) as java.util.concurrent.ConcurrentHashMap<Any, Any>
    val layouts = Class.forName("java.lang.foreign.ValueLayout")
    val release = CountDownLatch(1)
    for (name in listOf("JAVA_BOOLEAN", "JAVA_BYTE", "JAVA_INT", "JAVA_LONG")) {
        val layout = layouts.getField(name).get(null)
        val inside = CountDownLatch(1)
        val holder =
            thread(isDaemon = true, name = "builds-$name") {
                cache.compute(layout) { _, there ->
                    inside.countDown()
                    release.await()
                    there
                }
            }
        // Two layouts may share a bin of the map: the second holder then waits for the first, and the bin is held all the same.
        while (inside.count > 0 && holder.state != Thread.State.BLOCKED) Thread.onSpinWait()
    }
    return release
}

/** What a loop asks of a connection in its first turn, on a thread that is listed as a loop. */
private fun firstCallsOnALoop(
    name: String,
    api: QuicheApi,
    conn: QuicheConn,
): CompletableDeferred<Long> {
    val done = CompletableDeferred<Long>()
    LateLoops.register(
        object : LoopGauge {
            override val name: String = name

            override fun passRunningFor(): Duration = Duration.ZERO

            override fun passes(): Long = 0
        },
    )
    thread(isDaemon = true, name = name) {
        done.complete(if (api.connIsEstablished(conn)) -1L else api.connActivePathProbes(conn))
    }
    return done
}

private fun bareClient(
    api: QuicheApi,
    at: Int,
): QuicheConn {
    val memory = leakedMemory()
    val config = api.configNew(1)
    val host = "localhost"
    val name = memory.allocate((host.length + 1).bytes)
    name.writeText(host)
    name.writeByte(0)
    val scid = testScid(memory, Random(at))
    val local = InetSocketAddress("127.0.0.1", 55_555 + at).toNativeSockAddr(memory)
    val peer = InetSocketAddress("127.0.0.1", 4433).toNativeSockAddr(memory)
    return api.connect(
        name.nativeMemoryAccess!!.nativeAddress,
        host.length,
        scid.nativeMemoryAccess!!.nativeAddress,
        QUIC_ISSUED_CONN_ID_LEN,
        local.address,
        local.length,
        peer.address,
        peer.length,
        config,
    )
}
