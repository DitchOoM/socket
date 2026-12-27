@file:OptIn(ExperimentalSansIoApi::class, ShowsSecrets::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
        val line = StringBuilder().also { LineWriter(it.append('('), Disclosure.Default).put("h", headers) }.toString()
        assertEquals("(authorization=<secret>, content-type=application/json, x-trace=<12 B>", line)
        val shown = Disclosure.Default.showingHeaders("x-trace").headers(fields)
        assertTrue(shown.toString().contains("x-trace=abcdef012345"))
    }

    @Test
    fun aSizeCountsUtf8BytesNotCharacters() {
        assertEquals(5, utf8Size("é€"), "2 + 3 bytes are not 2 characters")
        assertEquals(4, utf8Size("😀"), "a surrogate pair is one 4 byte point")
    }

    private val planted = "password=k3y9pqMARKED"

    private fun thrown(cause: Throwable) = Defect(cause)

    @Test
    fun aForeignExceptionInProductionIsItsTypeAndTheSizeOfItsMessage() {
        assertEquals(
            "Problem network Defect(cause=IllegalStateException(<21 B>))",
            Disclosure.Default.print(thrown(IllegalStateException(planted))),
        )
    }

    @Test
    fun aForeignExceptionInATestIsItsTypeItsMessageAndItsCauses() {
        val wrapped = RuntimeException("connect failed", IllegalStateException(planted))
        assertEquals(
            "Problem network Defect(cause=RuntimeException(connect failed) caused by IllegalStateException($planted))",
            Disclosure.Everything.print(thrown(wrapped)),
        )
    }

    @Test
    fun theChainOfCausesIsKeptInProductionByTypeAndSize() {
        val wrapped = RuntimeException("connect failed", IllegalStateException(planted))
        val line = Disclosure.Default.print(thrown(wrapped))
        assertEquals("Problem network Defect(cause=RuntimeException(<14 B>) caused by IllegalStateException(<21 B>))", line)
        assertFalse(line.contains("MARKED"), line)
    }

    @Test
    fun anExceptionWithNoMessageIsItsTypeAlone() {
        assertEquals("Problem network Defect(cause=IllegalStateException)", Disclosure.Default.print(thrown(IllegalStateException())))
        assertEquals("Problem network Defect(cause=IllegalStateException)", Disclosure.Everything.print(thrown(IllegalStateException())))
    }

    @Test
    fun aCauseThatIsItsOwnCauseEndsTheChain() {
        class Loop : Exception("again") {
            override val cause: Throwable get() = this
        }
        assertEquals("Problem network Defect(cause=Loop(<5 B>))", Disclosure.Default.print(thrown(Loop())))
    }

    @Test
    fun anOwnTypedExceptionPutsItsPartsInBothModesAndItsMessageAsTheModeSays() {
        val refused = Refusal(443, "refused: $planted")
        assertEquals("Problem network Defect(cause=Refusal(port=443, message=<30 B>))", Disclosure.Default.print(thrown(refused)))
        assertEquals(
            "Problem network Defect(cause=Refusal(port=443, message=refused: $planted))",
            Disclosure.Everything.print(thrown(refused)),
        )
    }

    @Test
    fun aPeersCloseTextIsItsSizeInProductionAndItsTextInATest() {
        val closed =
            Closed(
                End.PeerClosed(
                    com.ditchoom.outcome.EndCode.None,
                    com.ditchoom.outcome.PeerReason
                        .of("secret-reason"),
                ),
            )
        assertEquals("Info network Closed(end=PeerClosed(code=NONE, reason=<13 B>))", Disclosure.Default.print(closed))
        assertEquals("Info network Closed(end=PeerClosed(code=NONE, reason=secret-reason))", Disclosure.Everything.print(closed))
    }

    @Test
    fun aThrowingEndPrintsItsCauseThroughTheSameRule() {
        val closed = Closed(End.Threw(IllegalStateException(planted)))
        assertEquals("Info network Closed(end=Threw(cause=IllegalStateException(<21 B>)))", Disclosure.Default.print(closed))
        assertEquals("Info network Closed(end=Threw(cause=IllegalStateException($planted)))", Disclosure.Everything.print(closed))
    }

    @Test
    fun aFailureWhoseTextDoesNotNameItsPathPrintsAsItsTypeNotItsText() {
        @OptIn(ProtocolAuthor::class)
        class Careless : Failure {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = planted
        }
        val line = Disclosure.Everything.print(Failed(Careless()))
        assertEquals("Info network Failed(failure=Careless)", line)
    }

    @Test
    fun aFailureThatDescribesItselfPutsItsTypedPartsAndItsForeignTextAsTheModeSays() {
        @OptIn(ProtocolAuthor::class)
        class Unreachable :
            Failure,
            Described {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(out: FactWriter) {
                out.put("port", 443)
                out.put("platform", Foreign(planted))
            }
        }
        assertEquals("Info network Failed(failure=Unreachable(port=443, platform=<21 B>))", Disclosure.Default.print(Failed(Unreachable())))
        assertEquals(
            "Info network Failed(failure=Unreachable(port=443, platform=$planted))",
            Disclosure.Everything.print(Failed(Unreachable())),
        )
    }

    @Test
    fun theWatchThatOffersAFactDecidesWhatItsToStringShows() {
        val seen = mutableListOf<Observed>()
        val production = Watch.of({ e -> seen.add(e) }, { lane -> lane.drain() })
        production.tell { thrown(IllegalStateException(planted)) }
        production.disclosing(Disclosure.Everything).tell { thrown(IllegalStateException(planted)) }
        assertEquals(
            listOf(
                "Problem network Defect(cause=IllegalStateException(<21 B>))",
                "Problem network Defect(cause=IllegalStateException($planted))",
            ),
            seen.map { it.toString() },
        )
    }

    @Test
    fun aFactMadeOutsideAWatchPrintsAsProduction() {
        assertEquals("Problem network Defect(cause=IllegalStateException(<21 B>))", thrown(IllegalStateException(planted)).toString())
    }

    private class Refusal(
        val port: Int,
        message: String,
    ) : Exception(message),
        Described {
        override fun describe(out: FactWriter) = out.put("port", port)
    }

    private class Defect(
        private val cause: Throwable,
    ) : Fact() {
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

    private class Failed(
        val failure: Failure,
    ) : Fact() {
        override val level: Level get() = Level.Info
        override val at: Where get() = Where.Network

        override fun write(out: FactWriter): Unit = out.put("failure", failure)
    }
}
