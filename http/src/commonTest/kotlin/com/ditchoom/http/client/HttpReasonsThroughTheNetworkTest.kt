package com.ditchoom.http.client

import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseLost
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.transport.ScopeEnded
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * The HTTP reasons a call can end with, one case each, through the fake network. A case that other tests of this module drive is named here
 * with where: [DialFailureTest] (a dial refused with a failure of the transport's own is [RequestNotSent.Intercepted]), [PoolTest] (a pool that
 * is full is [RequestNotSent.AllBusy]), [Http3FirstTest] (neither HTTP/3 nor TCP made a connection is [com.ditchoom.http.NeitherConnected]),
 * [HttpClientPoolTest] (a request the server did not act on is [NotProcessed]), [ClientSilenceTest] (a server that says nothing is
 * [com.ditchoom.http.Silent]) and the HTTP/2 wait tests ([ResponseLost.NoAnswer.WaitPassed]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HttpReasonsThroughTheNetworkTest {
    @Test
    fun aDialThatNobodyOwnsAnyMoreIsNoConnectionAndNamesTheOwnerThatEnded() =
        runTest {
            val o = Origin()
            val call = async { o.get("/a") }
            runCurrent()
            val ended = ScopeEnded(ScopeEnd.ShutdownCalled)
            o.net.refuse(ended)
            val why = assertIs<RequestNotSent.NoConnection>(call.await().failure())
            assertSame(ended, why.why)
        }

    @Test
    fun aClientThatWasClosedSendsNothingAndSaysSo() =
        runTest {
            val o = Origin()
            o.http.endNow()
            assertSame(RequestNotSent.ClientClosed, o.get("/a").failure())
        }

    @Test
    fun aConnectionThatEndsUnderARequestThatLeftIsAConnectionEndedAndNeverARequestNotSent() =
        runTest {
            val o = Origin()
            val call = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.finish()
            val why = call.await().failure()
            assertIs<ResponseLost.ConnectionEnded>(why)
            assertIs<End>(why.end)
        }

    @Test
    fun aPeerThatEndedBeforeTheRequestWentLeftNobodyAndIsNotProcessed() =
        runTest {
            val o = Origin()
            val call = async { o.get("/a") }
            runCurrent()
            o.net.refuse(End.PeerReset(com.ditchoom.outcome.EndCode.None))
            assertEquals(com.ditchoom.outcome.EndCode.None, assertIs<NotProcessed>(call.await().failure()).code)
        }
}
