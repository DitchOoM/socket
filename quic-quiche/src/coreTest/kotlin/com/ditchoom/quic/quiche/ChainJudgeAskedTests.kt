package com.ditchoom.quic.quiche

import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.SystemTrustVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The one rule for a judge that throws, which a server's check of its client and a client's check of its server share. */
class ChainJudgeAskedTests {
    @Test
    fun aJudgeThatThrowsHasRefusedTheChain() =
        recordedBlocking {
            val judge = ChainJudge { _, _ -> error("the platform's trust fell over") }
            val verdict = assertIs<SystemTrustVerdict.Refused>(judge.judgedOrRefused("name", emptyList()))
            assertTrue(assertIs<PeerCertificateRejection.RejectedByVerifier>(verdict.rejection).toString().contains("fell over"))
        }

    @Test
    fun aCallerThatLeftIsNoRefusalOfTheJudge() =
        recordedBlocking {
            val asked = CompletableDeferred<Unit>()
            var said = "nothing"
            val waiting =
                launch {
                    try {
                        ChainJudge { _, _ ->
                            asked.complete(Unit)
                            CompletableDeferred<Unit>().await()
                            error("unreachable")
                        }.judgedOrRefused("name", emptyList())
                        said = "an answer"
                    } catch (e: CancellationException) {
                        said = "cancelled"
                        throw e
                    }
                }
            asked.await()
            waiting.cancelAndJoin()
            assertEquals("cancelled", said)
        }
}
