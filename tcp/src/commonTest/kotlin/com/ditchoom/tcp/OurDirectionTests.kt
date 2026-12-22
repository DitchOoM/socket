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
            direction.endWith(abort = { error("no abort") }) { sent++ }
            direction.endWith(abort = { error("no abort") }) { sent++ }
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
                    direction.endWith(abort = { aborted++ }) { sending.await() }
                }
            first.cancel()
            first.join()
            assertEquals(1, aborted)
            assertFalse(direction.isEnded(), "no FIN was sent")
            val second = assertFailsWith<TransportException> { direction.endWith(abort = { aborted++ }) { error("must not send again") } }
            assertIs<ClosedFault>(second.failure)
            assertEquals(1, aborted)
        }
}
