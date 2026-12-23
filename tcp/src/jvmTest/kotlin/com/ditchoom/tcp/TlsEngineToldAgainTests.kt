@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.net.ssl.SSLEngine
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * An engine that calls its outbound done may still hold an alert, the answer to the peer's close_notify; told to close again it drops it
 * (Android 9 and 10's Conscrypt, and any engine whose word for its end is "made", not "handed out"). So no site tells a done engine to close.
 */
class TlsEngineToldAgainTests {
    /** [engine], counting the closes it is told once it calls itself done. */
    private class CountsClosesWhenDone(
        engine: SSLEngine,
    ) : NoRepeatEngine(engine) {
        @Volatile var done = false
        var toldWhileDone = 0

        override fun isOutboundDone(): Boolean = done || super.isOutboundDone()

        override fun closeOutbound() {
            if (isOutboundDone) toldWhileDone++
            super.closeOutbound()
        }
    }

    /** A read that waits for the answers owed, with our direction done: the engine is not told to close again. */
    @Test
    fun aReadThatWaitsForAnswersDoesNotTellADoneEngineToCloseAgain() {
        var counted: CountsClosesWhenDone? = null
        val real = open(Side.Client, "TLSv1.3")
        val open = Open(real.ours, real.peer, wrap = { CountsClosesWhenDone(it).also { engine -> counted = engine } })
        counted!!.done = true
        runBlocking {
            open.socketFull = CompletableDeferred()
            open.answers = Answers.In(CoroutineScope(coroutineContext + SupervisorJob()))
            var wire = ByteArray(0)
            repeat(3 * OwedAnswers.MOST) { wire += open.peer.beginAgain() + seal(open.peer, "d$it.") }
            open.arrive(wire, 1)
            val reading = async(start = CoroutineStart.UNDISPATCHED) { open.readAll(StringBuilder()) }
            open.socketFull?.completeExceptionally(IllegalStateException("cut"))
            withTimeout(10.seconds) { reading.await() }
        }
        assertEquals(0, counted!!.toldWhileDone, "a done engine was told to close again")
    }

    /** The handler's own close, after the engine calls itself done: nothing is told to it. */
    @Test
    fun theHandlersCloseDoesNotTellADoneEngineToCloseAgain() {
        var counted: CountsClosesWhenDone? = null
        handshakeAnsweredWith(
            alertRecord(2, 40),
            afterTheFailure = {
                counted!!.done = true
                it.closeOutbound()
            },
        ) { CountsClosesWhenDone(clientEngineOf(null)).also { counted = it } }
        assertEquals(0, counted!!.toldWhileDone, "a done engine was told to close again")
    }
}
