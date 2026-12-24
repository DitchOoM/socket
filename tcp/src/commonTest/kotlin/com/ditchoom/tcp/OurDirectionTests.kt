package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OurDirectionTests {
    @Test
    fun aGoodbyeThatWasSentEndsTheDirectionAndASecondSendsNothing() =
        runTest {
            val direction = OurDirection()
            var sent = 0
            direction.endWith(abort = { error("no abort") }) { begins ->
                begins()
                sent++
            }
            direction.endWith(abort = { error("no abort") }) { begins ->
                begins()
                sent++
            }
            assertEquals(1, sent)
            assertTrue(direction.isEnded())
        }

    @Test
    fun aGoodbyeCancelledBeforeItWasSentAbortsTheLinkAndASecondCallIsNotSuccess() =
        runTest {
            val direction = OurDirection()
            var aborted = 0
            val sending = CompletableDeferred<Unit>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    direction.endWith(abort = { aborted++ }) { begins ->
                        begins()
                        sending.await()
                    }
                }
            first.cancel()
            first.join()
            assertEquals(1, aborted)
            assertFalse(direction.isEnded(), "no FIN was sent")
            val second = assertFailsWith<TransportException> { direction.endWith(abort = { aborted++ }) { error("must not send again") } }
            assertIs<ClosedFault>(second.failure)
            assertEquals(1, aborted)
        }

    @Test
    fun aGoodbyeCancelledWhileItWaitsForItsTurnChangesNothing() =
        runTest {
            val direction = OurDirection()
            val turn = CompletableDeferred<Unit>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) { direction.endWith(abort = { error("no abort") }) { turn.await() } }
            first.cancel()
            first.join()
            direction.refuseWrite()
            direction.endWith(abort = { error("no abort") }) { begins -> begins() }
            assertTrue(direction.isEnded())
        }

    @Test
    fun aSecondGoodbyeAnswersAsTheFirstWent() =
        runTest {
            val direction = OurDirection()
            val sending = CompletableDeferred<Unit>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    direction.endWith(abort = { error("no abort") }) { begins ->
                        begins()
                        sending.await()
                    }
                }
            val second =
                launch(start = CoroutineStart.UNDISPATCHED) { direction.endWith(abort = { error("no abort") }) { error("sent twice") } }
            assertTrue(second.isActive, "the first is still on its way")
            sending.complete(Unit)
            first.join()
            second.join()
            assertTrue(direction.isEnded() && !second.isCancelled)
        }
}
