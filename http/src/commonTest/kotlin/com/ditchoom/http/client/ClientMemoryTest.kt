@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a client takes from the memory it was given, it gives back: nothing is held once it has ended, whatever its calls did. */
class ClientMemoryTest {
    private val url = "$PLAIN/x"

    /** What is still held after [calls] on a client that then ended. */
    private suspend fun TestScope.heldAfter(calls: suspend TestScope.(ClientRig) -> Unit): Int {
        val memory = CountedMemory()
        val rig = ClientRig(memory = memory)
        calls(rig)
        assertTrue(memory.made > 0)
        rig.cut()
        runCurrent()
        return memory.held
    }

    private suspend fun TestScope.answered(
        rig: ClientRig,
        answer: String,
        call: suspend HttpClient.() -> HttpResult<*>,
    ): MachineHarness {
        val result = async { rig.http.call() }
        runCurrent()
        val link = rig.link(PLAIN)
        link.feed(answer)
        runCurrent()
        result.await().let { }
        return link
    }

    private val small = "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok"
    private val big = "HTTP/1.1 200 OK\r\ncontent-length: 20000\r\n\r\nfirst"

    @Test
    fun aCallAnsweredWhole() = runTest { assertEquals(0, heldAfter { rig -> answered(rig, small) { get(url, Bodies.Text) }.let { } }) }

    @Test
    fun aContentInManyPieces() =
        runTest {
            val held =
                heldAfter { rig ->
                    val call = async { rig.http.get(url, Bodies.Text) }
                    runCurrent()
                    val link = rig.link(PLAIN)
                    link.feed("HTTP/1.1 200 OK\r\ncontent-length: 4\r\n\r\nab")
                    link.feed("cd")
                    runCurrent()
                    assertEquals("abcd", call.await().success())
                }
            assertEquals(0, held)
        }

    @Test
    fun aRefusalAndAContentSent() =
        runTest {
            val held =
                heldAfter { rig ->
                    val no = "HTTP/1.1 400 Bad Request\r\nx-why: size\r\ncontent-length: 2\r\n\r\nno"
                    answered(rig, no) { post(url, HttpContent.of(Bodies.PlainText, "one"), Bodies.Text) }.let { }
                }
            assertEquals(0, held)
        }

    @Test
    fun aBlockThatLeavesItsAnswer() =
        runTest { assertEquals(0, heldAfter { rig -> answered(rig, big) { get(url) { head.status.code } }.let { } }) }

    @Test
    fun aRedirectAndABlockThatLeavesItsAnswer() =
        runTest {
            val held =
                heldAfter { rig ->
                    val call = async { rig.http.get(url) { head.status.code } }
                    runCurrent()
                    val link = rig.link(PLAIN)
                    link.feed("HTTP/1.1 302 Found\r\nlocation: /y\r\ncontent-length: 0\r\n\r\n")
                    runCurrent()
                    link.feed(big)
                    runCurrent()
                    call.await().success()
                }
            assertEquals(0, held)
        }

    @Test
    fun aCallCancelledBeforeItsAnswerAndOneCancelledInIt() =
        runTest {
            for (answer in listOf("", big)) {
                val held =
                    heldAfter { rig ->
                        val call = async { rig.http.get(url, Bodies.Text) }
                        runCurrent()
                        val link = rig.link(PLAIN)
                        if (answer.isNotEmpty()) link.feed(answer)
                        runCurrent()
                        call.cancel()
                        runCurrent()
                    }
                assertEquals(0, held, answer)
            }
        }

    @Test
    fun theSameOverHttp2() =
        runTest {
            val held =
                heldAfter { rig ->
                    val whole = async { rig.http.get("$A/x", Bodies.Text) }
                    val left = async { rig.http.get("$A/x") { head.status.code } }
                    val cancelled = async { rig.http.get("$A/x", Bodies.Text) }
                    runCurrent()
                    val peer = peer(rig, A)
                    peer.head(1, 200)
                    peer.data(1, "ok", end = true)
                    peer.head(3, 200)
                    peer.data(3, "first")
                    runCurrent()
                    assertEquals("ok", whole.await().success())
                    assertEquals(200, left.await().success())
                    cancelled.cancel()
                    runCurrent()
                }
            assertEquals(0, held)
        }

    @Test
    fun callsThatWereLeftDoNotUseUpTheReuse() =
        runTest {
            val rig = ClientRig()
            repeat(70) {
                val call = async { rig.http.get(url, Bodies.Text) }
                runCurrent()
                rig.link(PLAIN).let { }
                call.cancel()
                runCurrent()
            }
            assertEquals(0, rig.http.core.exchanges.size)
            answered(rig, small) { get(url, Bodies.Text) }.let { }
            assertEquals(1, rig.http.core.exchanges.size)
            rig.cut()
        }
}

/** Counts the buffers made and not freed. */
private class CountedMemory(
    private val inner: BufferFactory = BufferFactory.managed(),
) : BufferFactory by inner {
    var held = 0
        private set
    var made = 0
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Counted(inner.allocate(size, byteOrder)).also { held++ }.also { made++ }

    private inner class Counted(
        private val buffer: PlatformBuffer,
    ) : PlatformBuffer by buffer,
        BufferWrapper {
        private var freed = false

        override fun wrapped(): PlatformBuffer = buffer

        override fun freeNativeMemory() {
            if (!freed) held--
            freed = true
            buffer.freeNativeMemory()
        }
    }
}
