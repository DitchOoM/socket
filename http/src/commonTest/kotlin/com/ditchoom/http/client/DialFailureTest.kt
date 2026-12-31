package com.ditchoom.http.client

import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RequestNotSent
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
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
    /** A transport's own dial failures, as a transport declares them. */
    @OptIn(ProtocolAuthor::class)
    private object Unreachable : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    @OptIn(ProtocolAuthor::class)
    private object Untrusted : Failure {
        override val kind: FailureKind get() = FailureKind.declined
    }

    private suspend fun TestScope.failureOf(
        end: Failure,
        dials: (Int) -> Unit = {},
    ): Failure {
        val o = Origin()
        val call = async { o.get("/a") }
        runCurrent()
        o.net.refuse(end)
        val failed = call.await().failure()
        dials(o.net.dials)
        return if (failed is RequestNotSent.Intercepted) failed.why else failed
    }

    @Test
    fun aRefusedDialIsTheTransportsOwnFailure() = runTest { assertSame<Failure>(Unreachable, failureOf(Unreachable)) }

    @Test
    fun anUntrustedCertificateIsRejectedAndNotRetried() =
        runTest {
            var dials = -1
            assertSame<Failure>(Untrusted, failureOf(Untrusted) { dials = it })
            assertEquals(1, dials)
        }

    @Test
    fun aPeerThatEndedBeforeTheRequestIsStillNotProcessed() =
        runTest {
            assertIs<NotProcessed>(failureOf(End.PeerReset(EndCode.None)))
        }
}
