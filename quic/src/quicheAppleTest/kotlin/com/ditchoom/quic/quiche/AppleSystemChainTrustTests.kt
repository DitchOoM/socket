@file:OptIn(ExperimentalEncodingApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.forEach
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The Security.framework evaluation answers on a dispatch queue after the caller may be gone. Cancelling
 * it at any instant must neither hang, crash nor resume twice, and one left to finish must still answer.
 * The chain is the test's self-signed certificate, which the system store refuses, so a verdict of
 * [SystemTrustVerdict.Untrusted] is the expected answer wherever the evaluation completes.
 */
class AppleSystemChainTrustTests {
    private fun chain(): List<ReadBuffer> {
        val pem = AppleTestCerts.readText(AppleTestCerts.requireGenerated("cert.crt"))
        return pem
            .split("-----BEGIN CERTIFICATE-----")
            .drop(1)
            .map { block ->
                val der = Base64.Mime.decode(block.substringBefore("-----END CERTIFICATE-----").filterNot { it.isWhitespace() })
                BufferFactory.deterministic().allocate(der.size.bytes).apply {
                    der.forEach { writeByte(it) }
                    resetForRead()
                }
            }
    }

    private suspend fun evaluate() = (appleSystemChainTrust as PlatformChainTrust.AfterHandshake).evaluate("localhost", chain())

    /**
     * The first evaluation in a fresh simulator waits on the host's trust daemon, and run 48051550910 saw none come
     * back in 30 s (the next test's 60 evaluations then finished in 24 s). A slow system and a lost callback look
     * alike from one evaluation, so past [SLOW] a second, independent one is started while the first keeps its
     * place: the first still answers (slow, and how long it took is printed), or only the second does (the first's
     * callback was lost: our code), or neither does (the system, not the callback).
     */
    @Test
    fun anEvaluationLeftToFinishAnswersUntrusted() =
        recordedTest(timeout = 180.seconds) {
            AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleSystemChainTrustTests::class) {
                withContext(Dispatchers.Default) {
                    val began = TimeSource.Monotonic.markNow()
                    val first = async { evaluate() }
                    try {
                        var verdict: SystemTrustVerdict? = withTimeoutOrNull(SLOW) { first.await() }
                        if (verdict == null) {
                            println("no answer after ${began.elapsedNow()}; a second evaluation starts beside it")
                            val second = async { withTimeoutOrNull(SECOND) { evaluate() } }
                            verdict = withTimeoutOrNull(LATE) { first.await() }
                            val secondAnswered = second.await() != null
                            val where =
                                when {
                                    verdict != null -> "first answered after ${began.elapsedNow()} (second: $secondAnswered): a slow system"
                                    secondAnswered -> "only the second answered within $SECOND: the first's callback was lost"
                                    else -> "none answered (first waited ${began.elapsedNow()}): the system, not our callback"
                                }
                            println(where)
                            assertIs<SystemTrustVerdict.Untrusted>(verdict, where)
                        } else {
                            assertIs<SystemTrustVerdict.Untrusted>(verdict, "a self-signed chain is refused by the system store")
                        }
                    } finally {
                        first.cancel()
                    }
                }
            }
        }

    @Test
    fun anEvaluationCancelledAtAnyInstantReturnsAndLeavesTheNextOneWorking() =
        recordedTest(timeout = 120.seconds) {
            AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleSystemChainTrustTests::class) {
                withContext(Dispatchers.Default) {
                    val random = Random(11)
                    var hung = 0
                    repeat(60) {
                        val scope = CoroutineScope(Dispatchers.Default + Job())
                        val work = scope.async { evaluate() }
                        repeat(random.nextInt(0, 20)) { yield() }
                        if (random.nextBoolean()) delay(random.nextLong(0, 3))
                        work.cancel()
                        if (withTimeoutOrNull(5.seconds) { work.join() } == null) hung++
                    }
                    assertEquals(0, hung, "cancelled evaluations that did not return within 5 s, of 60")
                    // Callbacks from the abandoned evaluations arrive meanwhile; a fresh one is unaffected.
                    assertTrue(withTimeoutOrNull(30.seconds) { evaluate() } is SystemTrustVerdict.Untrusted)
                }
            }
        }

    private companion object {
        val SLOW = 30.seconds
        val SECOND = 30.seconds
        val LATE = 60.seconds
    }
}
