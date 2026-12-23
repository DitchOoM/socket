@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.readText
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import java.security.Provider
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A peer's KeyUpdates against real engines: no peer is refused for how long our answer takes to leave, and more in a row than the limit
 * are refused where they are read. Everything runs on the test's one thread; when an answer's sender runs, and when the socket takes bytes,
 * is the test's.
 */
class TlsKeyUpdateTests {
    private fun engines(block: (Side, Provider?, String) -> Unit) {
        for (side in Side.entries) {
            for (provider in if (side == Side.Client) listOf(null, Conscrypt.newProvider()) else listOf(null)) {
                block(side, provider, "$side ${provider?.name ?: "JDK"}")
            }
        }
    }

    /** One request, then only data, the answer's sender not yet run: the engine says it has something to send at every record. */
    @Test
    fun oneKeyUpdateThenDataIsReadWholeWhileTheAnswerHasNotLeft() =
        engines { side, provider, where ->
            for (chunk in listOf(1, Int.MAX_VALUE)) {
                val open = open(side, "TLSv1.3", provider)
                var wire = seal(open.peer, "start.") + open.peer.beginAgain()
                repeat(RECORDS) { wire += seal(open.peer, "d$it.") }
                open.arrive(wire, chunk)
                val (text, failure) = open.readToTheEnd()
                assertEquals("start." + (0 until RECORDS).joinToString("") { "d$it." }, text, "$where, $chunk at a time: $failure")
                assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, failure, where)
            }
        }

    /** The same while an upload of ours waits at a full socket and holds the order of the writes: the answer cannot pass it. */
    @Test
    fun oneKeyUpdateThenDataIsReadWholeWhileAnUploadWaitsAtTheSocket() =
        engines { side, provider, where ->
            val open = open(side, "TLSv1.3", provider)
            runBlocking {
                val full = CompletableDeferred<Unit>()
                open.socketFull = full
                open.answers = Answers.In(this)
                val upload = launch(start = CoroutineStart.UNDISPATCHED) { open.writing("upload") }
                var wire = seal(open.peer, "start.") + open.peer.beginAgain()
                repeat(RECORDS) { wire += seal(open.peer, "d$it.") }
                open.arrive(wire, 1)
                val (text, failure) = open.readAll()
                assertEquals(RECORDS + 1, text.count { it == '.' }, "$where: $failure")
                assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, failure, where)
                full.complete(Unit)
                upload.join()
            }
            assertEquals("upload", open.peerReads(), where)
        }

    /** A fast download: full records, each handed over with no wait between, after one request. */
    @Test
    fun oneKeyUpdateThenAFastDownloadIsReadWhole() =
        engines { side, provider, where ->
            val open = open(side, "TLSv1.3", provider)
            val big = "x".repeat(16_000) + "."
            var wire = seal(open.peer, "start.") + open.peer.beginAgain()
            repeat(RECORDS) { wire += seal(open.peer, big) }
            open.arrive(wire, Int.MAX_VALUE)
            val (text, failure) = open.readToTheEnd()
            assertEquals(RECORDS + 1, text.count { it == '.' }, "$where: $failure")
        }

    /** Hundreds of requests in one read, nothing between them: refused in that read, what came before them handed over first. */
    @Test
    fun manyKeyUpdatesInOneReadAreRefusedInIt() =
        engines { side, provider, where ->
            val open = open(side, "TLSv1.3", provider)
            var wire = seal(open.peer, "start.")
            repeat(500) { wire += open.peer.beginAgain() }
            open.arrive(wire + seal(open.peer, "end."), Int.MAX_VALUE)
            val (text, failure) = open.readToTheEnd()
            assertEquals("start.", text, "$where: $failure")
            assertIs<TransportFailure.Tls>(failure, where)
            open.runAnswers()
            assertTrue(open.sent.sumOf { it.size } < 40 * KEY_UPDATE_RECORD, "$where: ${open.sent.sumOf { it.size }} bytes of answers")
        }

    /** The most in a row that a peer may send with no data between them, and one more; the data after the most starts the count anew. */
    @Test
    fun thirtyTwoKeyUpdatesInARowAreTakenAndThirtyThreeAreNot() =
        engines { side, provider, where ->
            for (chunk in listOf(1, Int.MAX_VALUE)) {
                for ((requests, expected) in listOf(32 to "a.b.c.", 33 to "a.")) {
                    val open = open(side, "TLSv1.3", provider)
                    open.answers = Answers.Inline
                    var wire = seal(open.peer, "a.")
                    for (text in listOf("b.", "c.")) {
                        repeat(requests) { wire += open.peer.beginAgain() }
                        wire += seal(open.peer, text)
                    }
                    open.arrive(wire, chunk)
                    val (text, failure) = open.readToTheEnd()
                    val at = "$where, $requests in a row, $chunk at a time: $failure"
                    assertEquals(expected, text, at)
                    assertEquals(requests > 32, failure is TransportFailure.Tls, at)
                }
            }
        }

    /**
     * The limit in a row counts the same whether answers are owed or not: the read does not wait for the socket (it takes nothing here)
     * before the limit is reached. Both orders: the answers owed first and the row behind them, and the row first.
     */
    @Test
    fun theLimitInARowHoldsWithAnswersOwedInEitherOrder() =
        engines { side, provider, where ->
            for (order in listOf("owed, then the row", "the row, then owed")) {
                for (owed in listOf(31, 32, 40, 63)) {
                    for (chunk in listOf(1, Int.MAX_VALUE)) {
                        val open = open(side, "TLSv1.3", provider)
                        var wire = ByteArray(0)
                        val pairs = { repeat(owed) { wire += open.peer.beginAgain() + seal(open.peer, "d$it.") } }
                        val row = { repeat(33) { wire += open.peer.beginAgain() } }
                        if (order.startsWith("owed")) {
                            pairs()
                            row()
                        } else {
                            row()
                            pairs()
                        }
                        open.arrive(wire + seal(open.peer, "end."), chunk)
                        val at = "$where, $order, $owed owed, $chunk at a time"
                        val (text, failure) = runBlocking { withTimeout(10.seconds) { open.readAll() } }
                        assertIs<TransportFailure.Tls>(failure, "$at: $failure")
                        assertEquals(if (order.startsWith("owed")) (0 until owed).joinToString("") { "d$it." } else "", text, at)
                    }
                }
            }
        }

    /** KeyUpdates that ask for nothing owe no answer, and count towards the limit all the same. */
    @Test
    fun keyUpdatesThatAskForNothingAreCountedToo() =
        engines { side, provider, where ->
            val open = open(side, "TLSv1.3", provider)
            var wire = seal(open.peer, "a.")
            repeat(100) { wire += open.peer.keyUpdateAskingForNothing() }
            open.arrive(wire + seal(open.peer, "b."), Int.MAX_VALUE)
            val (text, failure) = open.readToTheEnd()
            assertEquals("a.", text, "$where: $failure")
            assertIs<TransportFailure.Tls>(failure, where)
            assertEquals(0, open.sent.size, where)
        }

    /**
     * While no answer can leave, the read waits at [OwedAnswers.MOST] of them, within its own deadline; nobody is refused, and once the
     * socket takes bytes again everything is read and everything opens at the peer.
     */
    @Test
    fun aPeerThatRekeysWhileNoAnswerCanLeaveIsReadNoFurtherAndNeverRefused() {
        for (side in Side.entries) {
            for (chunk in listOf(1, Int.MAX_VALUE)) {
                val clock = ControlledClock()
                val open = open(side, "TLSv1.3", clock = clock)
                val where = "$side, $chunk at a time"
                runBlocking {
                    val full = CompletableDeferred<Unit>()
                    open.socketFull = full
                    open.answers = Answers.In(this)
                    val upload = launch(start = CoroutineStart.UNDISPATCHED) { open.writing("upload") }
                    var wire = ByteArray(0)
                    val asked = 3 * OwedAnswers.MOST
                    repeat(asked) { wire += open.peer.beginAgain() + seal(open.peer, "d$it.") }
                    open.arrive(wire, chunk)
                    val text = StringBuilder()
                    val first = async(start = CoroutineStart.UNDISPATCHED) { open.readAll(text, within = 5.seconds) }
                    assertTrue(first.isActive, "$where: the read went on past what the engine may hold")
                    clock.awaitSleepUntil(5.seconds)
                    // The engine holds all it may after the request of the 64th pair, and the data of that pair, which asks for nothing, is read.
                    assertEquals(OwedAnswers.MOST, text.count { it == '.' }, "$where: read before the engine held all it may")
                    clock.advance(5.seconds)
                    assertIs<TransportFailure.Timeout.Read>(first.await().second, "$where: the wait is the read's own")
                    val rest = async(start = CoroutineStart.UNDISPATCHED) { open.readAll(text) }
                    full.complete(Unit)
                    assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, rest.await().second, where)
                    assertEquals((0 until asked).joinToString("") { "d$it." }, text.toString(), where)
                    upload.join()
                }
                assertEquals("upload", open.peerReads(), where)
            }
        }
    }

    /** Our direction is cut while a read waits for the answers to leave: none will, so none is kept, and the peer is read to its end. */
    @Test
    fun aReadThatWaitsForTheAnswersReadsOnWhenOurDirectionIsCut() =
        assertEquals(3 * OwedAnswers.MOST, readAfterAWaitEndedBy { it.socketFull?.completeExceptionally(IllegalStateException("cut")) })

    /** The connection closes while a read waits for the answers to leave: the read ends too, and what it had not opened is dropped. */
    @Test
    fun aReadThatWaitsForTheAnswersEndsWithTheConnection() =
        assertEquals(OwedAnswers.MOST + 1, readAfterAWaitEndedBy { it.records.release() })

    /** How many of the peer's records a read hands over, when it waits for room and [ends] is what comes. */
    private fun readAfterAWaitEndedBy(ends: (Open) -> Unit): Int {
        val open = open(Side.Client, "TLSv1.3")
        val text = StringBuilder()
        runBlocking {
            open.socketFull = CompletableDeferred()
            open.answers = Answers.In(CoroutineScope(coroutineContext + SupervisorJob()))
            var wire = ByteArray(0)
            repeat(3 * OwedAnswers.MOST) { wire += open.peer.beginAgain() + seal(open.peer, "d$it.") }
            open.arrive(wire, 1)
            val reading = async(start = CoroutineStart.UNDISPATCHED) { open.readAll(text) }
            assertTrue(reading.isActive, "the read waits")
            ends(open)
            withTimeout(10.seconds) { reading.await() }
        }
        return text.count { it == '.' }
    }

    /** Both ends ask at once, again and again: each answers the other's request besides its own, and everything opens in order. */
    @Test
    fun bothSidesRekeyingAtOnceLoseNothing() {
        for (side in Side.entries) {
            for (runs in listOf(Answers.Inline, Answers.WhenTheTestRunsThem)) {
                val open = open(side, "TLSv1.3")
                open.answers = runs
                var got = ""
                repeat(5) { round ->
                    // Our own request is queued in our engine as the peer's is on the wire.
                    open.ours.beginHandshake()
                    open.peer.beginHandshake()
                    open.arrive(open.peer.allItHasThen("p$round."), 1)
                    got += open.readToTheEndOfWhatArrived()
                    open.runAnswers()
                    open.write("o$round.")
                    assertEquals("o$round.", open.peerReads(), "$side, round $round")
                }
                assertEquals((0 until 5).joinToString("") { "p$it." }, got, "$side")
            }
        }
    }

    /** One record of text, read; the connection stays open for the next round. */
    private fun Open.readToTheEndOfWhatArrived(): String =
        runBlocking {
            val read = records.unwrap(Duration.INFINITE)
            val text = read.readText(read.remaining())
            records.giveBack(read)
            text
        }

    private companion object {
        /** Everything this engine has to send of its own (an answer, a request), then [text]. */
        fun SSLEngine.allItHasThen(text: String): ByteArray {
            var wire = ByteArray(0)
            while (handshakeStatus == HandshakeStatus.NEED_WRAP) wire += seal(this, "")
            return wire + seal(this, text)
        }

        /** A KeyUpdate with update_not_requested, by this engine's own record layer (tcp/build.gradle.kts opens the package). */
        fun SSLEngine.keyUpdateAskingForNothing(): ByteArray {
            val context = javaClass.getDeclaredField("conContext").apply { isAccessible = true }.get(this)
            val pkg = "sun.security.ssl"
            val post = Class.forName("$pkg.PostHandshakeContext")
            val made = post.getDeclaredConstructor(context.javaClass).apply { isAccessible = true }.newInstance(context)
            val kickstart = post.getDeclaredMethod("kickstart").apply { isAccessible = true }
            // The engine asks for nothing back when it calls its own inbound closed: the one path to that byte.
            val input =
                context.javaClass
                    .getDeclaredField("inputRecord")
                    .apply { isAccessible = true }
                    .get(context)
            val closed = Class.forName("$pkg.InputRecord").getDeclaredField("isClosed").apply { isAccessible = true }
            closed.setBoolean(input, true)
            try {
                kickstart.invoke(made)
            } finally {
                closed.setBoolean(input, false)
            }
            return seal(this, "")
        }

        /** More data records after the request than any count of reads this layer ever had. */
        const val RECORDS = 40

        /** A KeyUpdate on the wire: 5 of header, 5 of message, the type byte and the tag. */
        const val KEY_UPDATE_RECORD = 43
    }
}
