@file:OptIn(ExperimentalCoroutinesApi::class, InternalIoApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.pipe.ReadTurns
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.time.Duration.Companion.seconds

/** A read of a content by a coroutine that outlives the block it was lent to, stopped between its verb's steps: the next call's content is not its. */
class ReadPastItsBlockTest {
    /** What the verbs of a read run through, kept past the block of the first of two calls; [late] is run in the second's, before it reads. */
    private fun TestScope.lateRead(late: (ScopedReads) -> Unit): String {
        val rig = ClientRig()
        val kept = ArrayList<ScopedReads>()
        val first =
            async {
                rig.http.get(URL) {
                    // As a read's verb does first: it found the block not over.
                    kept += body.scopedReads
                    body.readEach { skip() }
                }
            }
        runCurrent()
        rig.link(PLAIN).feed("HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\nfirst")
        runCurrent()
        first.getCompleted().success()
        var got = ""
        val next =
            async {
                rig.http.get(URL) {
                    late(kept[0])
                    body.readEach { while (remaining > 0) got += readByte().toInt().toChar() }
                }
            }
        runCurrent()
        rig.net(PLAIN).link.feed("HTTP/1.1 200 OK\r\ncontent-length: 6\r\n\r\nsecond")
        runCurrent()
        next.getCompleted().success()
        return got
    }

    @Test
    fun aReadThatTakesItsTurnInTheNextCallIsRefused() =
        runTest {
            val read =
                lateRead { reads ->
                    assertFailsWith<ResponseAfterBlock> { if (reads.takeNow(1) === reads) reads.readDone() }.let { }
                }
            assertEquals("second", read)
        }

    @Test
    fun aReadStoppedInItsBlockTakesNoByteOfTheNextCall() =
        runTest {
            val stolen = StringBuilder()
            val read =
                lateRead { reads ->
                    try {
                        if (!reads.isNotNow(reads.takeNow(1))) {
                            while (reads.lent.remaining > 0) {
                                stolen.append(
                                    reads.lent
                                        .readByte()
                                        .toInt()
                                        .toChar(),
                                )
                            }
                            reads.readDone()
                        }
                    } catch (_: ResponseAfterBlock) {
                    }
                }
            assertEquals("", stolen.toString())
            assertEquals("second", read)
        }

    @Test
    fun aBoundedReadThatWaitsAsItsBlockEndsTellsTheNextCallNothing() =
        runTest {
            val told = ArrayList<String>()
            val content = LentContent(BufferFactory.managed(), VirtualClock()).also { it.begins() }
            content.tells(
                object : ReadTurns {
                    override fun waits() {
                        told += "waits"
                    }

                    override fun took() {
                        told += "took"
                    }

                    override fun gaveUp() {
                        told += "gave up"
                    }
                },
            )
            val late = async { content.read(Deadline.Within(5.seconds)) { skip() } }
            runCurrent()
            assertEquals(listOf("waits"), told)
            content.leave()
            val end = late.await().fold({ "bytes" }, { it })
            assertEquals(true, end is End.WeClosed, "$end")
            assertEquals(listOf("waits"), told, "whose turn it is is the next call's by now")
        }

    /** Its server's side may be between the head's arrival and the content's beginning, and says the rest to the content it knows. */
    @Test
    fun aTryAfterOneThatWasLeftHasAContentOfItsOwn() =
        runTest {
            val contents = ArrayList<LentContent>()
            val leaves =
                object : Interceptor {
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> {
                        withTimeoutOrNull(1.seconds) { attempt.run() }.let { }
                        contents += (call as Exchange).content
                        withTimeoutOrNull(1.seconds) { attempt.run() }.let { }
                        contents += call.content
                        return CallResult.failed(End.WeFinished)
                    }
                }
            val rig = ClientRig()
            val one =
                async {
                    rig.http
                        .at(PLAIN)
                        .intercept(leaves)
                        .get(RequestTarget("/x")) { }
                }
            runCurrent()
            rig.link(PLAIN).let { }
            advanceUntilIdle()
            one.await().let { }
            assertNotSame(contents[0], contents[1])
            rig.cut().let { }
        }

    private companion object {
        const val URL = "http://plain.test/x"
    }
}
