@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalHttpApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A request that fails while its content is built gives back every buffer its encoder took. */
class LostWhileBuiltTests {
    private val url = "$PLAIN/x"
    private val small = "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok"

    private class Unencodable : RuntimeException()

    /** Buffers still held after [calls] on a client that then ended. */
    private suspend fun TestScope.heldAfter(calls: suspend TestScope.(ClientRig) -> Unit): Int {
        val counted = CountedMemory()
        val rig = ClientRig(memory = counted)
        // The client's memory is used, so that there is something to hold.
        val first = async { rig.http.get(url, Bodies.Text) }
        runCurrent()
        rig.link(PLAIN).feed(small)
        runCurrent()
        first.await().let { }
        calls(rig)
        rig.cut().let { }
        runCurrent()
        return counted.held
    }

    private val throwing =
        object : BodyEncoder<String> by Bodies.PlainText {
            override fun encode(
                value: String,
                buffers: BufferFactory,
            ): ReadBuffer = throw Unencodable()
        }

    @Test
    fun nothingIsHeldWhenNothingWentWrong() = runTest { assertEquals(0, heldAfter { }) }

    @Test
    fun anEncoderThatThrewWithoutTakingABufferLeavesNothingHeld() =
        runTest {
            assertEquals(
                0,
                heldAfter { rig -> assertFailsWith<Unencodable> { rig.http.post(url, HttpContent.of(throwing, "one"), Bodies.Text) } },
            )
        }

    /** The verb: an encoder that took a buffer from the client's memory and then threw. */
    @Test
    fun anEncoderThatTookABufferAndThrewLeavesNothingHeld() =
        runTest {
            val encoder =
                object : BodyEncoder<String> by Bodies.PlainText {
                    override fun encode(
                        value: String,
                        buffers: BufferFactory,
                    ): ReadBuffer {
                        buffers.allocate(16.bytes)
                        throw Unencodable()
                    }
                }
            val held =
                heldAfter { rig -> assertFailsWith<Unencodable> { rig.http.post(url, HttpContent.of(encoder, "one"), Bodies.Text) } }
            assertEquals(0, held, "buffers nobody gave back")
        }
}
