@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.io.readEach
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A copy of a head's fields that is under way as the block returns: the octets it reads stay until it is done, and go back once. */
class HeadPastItsBlockTest {
    /** Copies the fields of a call's head, and at the first octet ends its block; [then] runs before the copy goes on. */
    private suspend fun TestScope.copiesAsItsBlockEnds(
        length: Int,
        content: String,
        then: (ClientRig) -> Unit,
    ): WatchedMemory {
        val memory = WatchedMemory()
        val rig = ClientRig(memory = memory)
        val kept = ArrayList<ReceivedHead>()
        val inBlock = ArrayList<Continuation<Unit>>()
        val ended = ArrayList<HttpResult<Unit>>()
        suspend {
            rig.http.get(URL) {
                kept += head
                if (content.length == length) body.readEach { skip() }
                // No dispatcher: whoever resumes it runs the block to its end, and the call with it.
                suspendCoroutine { inBlock += it }
            }
        }.startCoroutine(Continuation(EmptyCoroutineContext) { ended += it.getOrThrow() })
        runCurrent()
        rig.link(PLAIN).feed("HTTP/1.1 200 OK\r\ncontent-length: $length\r\nx-name: one\r\n\r\n$content")
        runCurrent()
        memory.atRead = {
            inBlock.single().resume(Unit)
            ended.single().success()
            then(rig)
        }
        assertFailsWith<ResponseAfterBlock> { kept.single().fields.size }.let { }
        assertEquals(0, memory.readsAfterFree.load(), "octets are read while they are there")
        rig.cut().let { }
        runCurrent()
        assertEquals(emptyList(), memory.made.filter { it.frees.load() > 1 }, "given back once")
        return memory
    }

    @Test
    fun theOctetsOfACallThatIsGivenUpStayForItsCopy() =
        runTest {
            copiesAsItsBlockEnds(1_000_000, "on") {}.let { }
        }

    @Test
    fun theOctetsOfTheNextHeadAreNotThoseOfACopy() =
        runTest {
            val many = (0 until 64).joinToString("") { "x-of-the-next-$it: a value that needs more room\r\n" }
            copiesAsItsBlockEnds(5, "whole") { rig ->
                val next = async { rig.http.get(URL) { head.fields.size } }
                runCurrent()
                rig.net(PLAIN).link.feed("HTTP/1.1 200 OK\r\ncontent-length: 0\r\n$many\r\n")
                runCurrent()
                assertEquals(65, next.getCompleted().success())
            }.let { }
        }

    private companion object {
        const val URL = "http://plain.test/x"
    }
}
