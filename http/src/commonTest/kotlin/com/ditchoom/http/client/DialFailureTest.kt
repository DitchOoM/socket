package com.ditchoom.http.client

import com.ditchoom.http.HttpFailure
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A dial that ends before any link is the call's answer with the dial's end kept, not "not processed". */
@OptIn(ExperimentalCoroutinesApi::class)
class DialFailureTest {
    private suspend fun TestScope.failureOf(
        end: End<*>,
        dials: (Int) -> Unit = {},
    ): HttpFailure {
        val o = Origin()
        val call = async { o.get("/a") }
        runCurrent()
        o.net.refuse(end)
        val failed = assertIs<CallResult.Failed<HttpFailure>>(call.await())
        dials(o.net.dials)
        return failed.failure
    }

    @Test
    fun aRefusedDialIsNotConnectedAndKeepsItsEnd() =
        runTest {
            val refused = End.Failed.Link.Unreachable(EndDetail.None)
            val failure = assertIs<HttpFailure.Unavailable.NotConnected>(failureOf(refused))
            assertSame(refused, failure.end)
            assertEquals(FailureKind.Unreachable, failure.kind)
        }

    @Test
    fun anUntrustedCertificateIsRejectedAndNotRetried() =
        runTest {
            val untrusted = End.Failed.Link.Other(FailureKind.Untrusted, EndDetail.None)
            var dials = -1
            val failure = assertIs<HttpFailure.Rejected.Untrusted>(failureOf(untrusted) { dials = it })
            assertSame(untrusted, failure.end)
            assertEquals(1, dials)
        }

    @Test
    fun aPeerThatEndedBeforeTheRequestIsStillNotProcessed() =
        runTest {
            val failure = failureOf(End.ByPeer.Reset(Unit, PeerReason.None))
            assertIs<HttpFailure.Unavailable.NotProcessed>(failure)
        }
}
