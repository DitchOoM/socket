package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.ReadinessSeat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import java.nio.channels.DatagramChannel as NioChannel

class ClosedKeyProbe {
    @Test
    fun probe() {
        val loop = ChannelLoop("probe").also { it.start() }
        var stuck = 0
        repeat(4000) {
            val channel = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
            val seat = ReadinessSeat(channel, loop) { error("stopped") }
            runBlocking(Dispatchers.Default) {
                val waiting = async { seat.awaitIncoming() }
                while (!channel.isRegistered) Thread.onSpinWait()
                seat.close()
                channel.close()
                assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
                while (channel.isRegistered && System.nanoTime() < deadline) Thread.onSpinWait()
                if (channel.isRegistered) {
                    stuck++
                    val t = Thread.getAllStackTraces().entries.filter { it.key.name.contains("probe") }
                    fun f(o: Any, n: String): Any? {
                        var c: Class<*>? = o.javaClass
                        while (c != null) { try { val fl = c.getDeclaredField(n); fl.isAccessible = true; return fl.get(o) } catch (_: NoSuchFieldException) { c = c.superclass } }
                        return null
                    }
                    val port = f(loop, "port")!!
                    val inbox = f(port, "inbox")!!
                    println("PROBE sleep=" + f(port, "sleep") + " inboxHead=" + f(inbox, "head") + " seatKey=" + f(seat, "key") + " reads=" + f(seat, "reads") + " wakes=" + loop.wakes)
                    println("PROBE stuck open=${channel.isOpen} threads=" + t.joinToString { e -> e.key.name + ":" + e.key.state + ":" + e.value.take(8).joinToString("|") })
                    val more = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (channel.isRegistered && System.nanoTime() < more) Thread.onSpinWait()
                    println("PROBE after3s registered=" + channel.isRegistered)
                }
            }
        }
        println("PROBE stuck=$stuck")
        assertEquals(0, stuck)
    }
}
