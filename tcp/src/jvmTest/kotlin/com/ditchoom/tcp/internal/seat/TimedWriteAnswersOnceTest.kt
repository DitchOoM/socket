@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.chunk.WriterResume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A timed write ends on its owner's thread in the moment its deadline falls due on the loop's: one of them answers the caller, whichever comes
 * second says nothing. Forced: the answers are held and not delivered, so the caller still waits when the second side comes, as it does when a
 * resume is posted to another thread.
 */
class TimedWriteAnswersOnceTest {
    private class HeldAnswers : WriterResume {
        val answers = ArrayList<Result<Unit>>()

        override fun resume(
            cont: CancellableContinuation<Unit>,
            result: Result<Unit>,
        ) {
            answers += result
        }
    }

    private fun answersTo(ends: TimedWrite.() -> Unit): List<Result<Unit>> =
        runBlocking {
            val held = HeldAnswers()
            val write = TimedWrite(BufferFactory.managed().allocate(4.bytes), held) { LocalStall.Unsupported }
            val caller = launch(Dispatchers.Unconfined) { suspendCancellableCoroutine<Unit> { write.cont = it } }
            write.ends()
            caller.cancel()
            held.answers
        }

    @Test
    fun aWriteThatEndsBeforeItsDeadlineIsAnsweredByTheWriteAlone() {
        val answers =
            answersTo {
                written()
                run()
            }
        assertEquals(listOf(Result.success(Unit)), answers)
    }

    @Test
    fun aDeadlineThatFallsDueFirstIsTheOnlyAnswerWhateverBecomesOfTheWrite() {
        val done =
            answersTo {
                run()
                written()
            }
        assertIs<WriteDeadlineExpired>(done.single().exceptionOrNull())
        val failed =
            answersTo {
                run()
                failed(IllegalStateException("the link went"))
            }
        assertIs<WriteDeadlineExpired>(failed.single().exceptionOrNull())
    }
}
