@file:OptIn(ExperimentalSansIoApi::class, ShowsSecrets::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The design's `CallStarted`: a target, header fields and a content size, told as they are decided to be shown. */
internal class CallStarted(
    val target: Target,
    val headers: Headers,
    val content: ByteCount,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("target", target)
        out.put("headers", headers)
        out.put("content", content)
    }
}

class FactTests {
    private val fields = listOf("authorization" to "Bearer 7f3a91c2", "content-type" to "application/json", "x-trace" to "abcdef012345")

    private fun call(disclosure: Disclosure) =
        CallStarted(
            disclosure.target(Shown("GET"), Shown("api.example.com"), Shown("/orders/42"), "page=2&ref=mail&token=k3y9pq"),
            disclosure.headers(fields.take(1)),
            214.bytes,
            Where.Link("call#9"),
        )

    @Test
    fun theLineInProductionHidesWhatIsNotNamed() {
        val production = Disclosure.Default.showingQuery("page")
        assertEquals(
            "Info call#9 CallStarted(GET api.example.com/orders/42?page=2&ref=<4 B>&token=<secret>, authorization=<secret>, content=214 B)",
            call(production).toString(),
        )
    }

    @Test
    fun theLineInATestShowsEverything() {
        assertEquals(
            "Info call#9 CallStarted(GET api.example.com/orders/42?page=2&ref=mail&token=k3y9pq, authorization=Bearer 7f3a91c2, content=214 B)",
            call(Disclosure.Everything).toString(),
        )
    }

    @Test
    fun aHiddenSecretIsNeverCopied() {
        assertTrue(Disclosure.Default.secret("hunter2") === Secret.Hidden)
        assertTrue(Disclosure.Everything.secret("hunter2") is Secret.Revealed)
        assertEquals("<secret>", Disclosure.Everything.secret("hunter2").toString(), "a secret cannot print itself")
    }

    @Test
    fun unknownHeaderValuesAreSizedAndSafeOnesShown() {
        val headers = Disclosure.Default.headers(fields)
        val line = StringBuilder().also { LineWriter(it.append('(')).put("h", headers) }.toString()
        assertEquals("(authorization=<secret>, content-type=application/json, x-trace=<12 B>", line)
        val shown = Disclosure.Default.showingHeaders("x-trace").headers(fields)
        assertTrue(shown.toString().contains("x-trace=abcdef012345"))
    }

    @Test
    fun aSizeCountsUtf8BytesNotCharacters() {
        assertEquals(5, utf8Size("é€"), "2 + 3 bytes are not 2 characters")
        assertEquals(4, utf8Size("😀"), "a surrogate pair is one 4 byte point")
    }

    @Test
    fun aThrownValueIsItsTypeNeverItsMessage() {
        val line = Defect("hunter2 is the password").toString()
        assertFalse(line.contains("hunter2"), line)
        assertTrue(line.contains("IllegalStateException"), line)
    }

    @Test
    fun aPeersCloseTextIsItsSizeOnly() {
        val line =
            Closed(
                End.PeerClosed(
                    com.ditchoom.outcome.EndCode.None,
                    com.ditchoom.outcome.PeerReason
                        .of("secret-reason"),
                ),
            ).toString()
        assertFalse(line.contains("secret-reason"), line)
        assertTrue(line.contains("reason=<13 B>"), line)
    }

    @Test
    fun noSessionFactPrintsWhatAnExceptionOrAPeerSaid() {
        val marker = "k3y9pqMARKED"
        val threw = End.Threw(IllegalStateException("token=$marker"))
        val closed =
            End.PeerClosed(
                com.ditchoom.outcome.EndCode.None,
                com.ditchoom.outcome.PeerReason
                    .of("reason $marker"),
            )
        val at = Where.Session("session#3")
        val facts =
            listOf(
                SessionChanged(SessionState.Waiting(1.seconds, threw), at),
                SessionChanged(SessionState.Closed(closed), at),
                SessionChanged(SessionState.Live(RungName("tcp")), at),
                SessionChanged(SessionState.Connecting(2), at),
            )
        for (fact in facts) assertFalse(fact.toString().contains(marker), "$fact")
        assertEquals(
            "Warning session#3 SessionChanged(state=Waiting(retryIn=1s, last=Threw(cause=IllegalStateException)))",
            facts[0].toString(),
        )
        assertEquals("Info session#3 SessionChanged(state=Connecting(attempt=2))", facts[3].toString())
    }

    @Test
    fun aDroppedCountPrintsAsACount() {
        assertEquals("Warning delivery Dropped(count=3)", Dropped(3).toString())
    }

    private class Defect(
        message: String,
    ) : Fact() {
        private val cause = IllegalStateException(message)
        override val level: Level get() = Level.Problem
        override val at: Where get() = Where.Network

        override fun write(out: FactWriter): Unit = out.put("cause", cause)
    }

    private class Closed(
        val end: End,
    ) : Fact() {
        override val level: Level get() = Level.Info
        override val at: Where get() = Where.Network

        override fun write(out: FactWriter): Unit = out.put("end", end)
    }
}
