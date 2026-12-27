@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.SecretForm
import com.ditchoom.sansio.SecretInvalid
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Planted secrets: a header value, a cookie, a token in a path, body text, one of them cut between two arrivals and one between two parts. */
@OptIn(ProtocolAuthor::class)
private class TextRejected(
    private val text: String,
) : Failure {
    override val kind: FailureKind get() = FailureKind.declined

    override fun toString(): String = text
}

@OptIn(ExperimentalEncodingApi::class)
class ScrubbedTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    private val bearer = "Bearer s3cr3t-T0KEN"
    private val cookie = "sid=9f8e7d6c"
    private val token = "Zk3PqW9x"
    private val bodyText = "private-body-text"
    private val all = listOf(bearer, cookie, token, bodyText)

    private fun runSavedToAFile(
        callNote: String = "GET /reset/$token Cookie: $cookie Authorization: $bearer",
        feeds: List<String> = listOf("NOTE sid=9f8e", "7d6c\n", "TICKET 12", "34\nTICKET 7\n"),
        end: Failure? = null,
    ): PlatformBuffer {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val tickets = Tickets(bug = true)
        val session = tickets.session()
        session.startOn(transport)
        val link = transport.open()
        val call =
            tickets.Total(
                session,
                Seq(0),
                callNote,
                listOf("private-bo", "dy-text"),
            )
        session.reserve(call, { error("full") }, { error("ended") }) { place ->
            val _ = session.submit(place)
        }
        transport.advance(1_000)
        for (feed in feeds) {
            link.feed(feed)
            transport.advance(1_000)
        }
        if (end == null) link.finish() else link.end(end)
        assertEquals(1, tickets.broken)
        val saved = recorder.recording().encode(memory, tickets.name, RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    private var played: Tickets? = null

    private fun bugged(): Tickets = Tickets(bug = true).also { played = it }

    private fun fixed(): Tickets = Tickets(bug = false).also { played = it }

    private fun failsWithBrokenLines(unused: Played): Verdict<BrokenLines> {
        val n = played!!.takeBroken()
        return if (n == 0) Verdict.Passes else Verdict.Fails(BrokenLines(n))
    }

    private fun contains(
        file: PlatformBuffer,
        text: String,
    ): Boolean {
        for (i in 0..file.limit() - text.length) {
            var same = true
            for (j in text.indices) {
                if (file[i + j] != text[j].code.toByte()) {
                    same = false
                    break
                }
            }
            if (same) return true
        }
        return false
    }

    private fun read(file: PlatformBuffer): ReadBack.Replayable = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))

    private fun finish(vararg buffers: PlatformBuffer) {
        for (b in buffers) b.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount(), "every copy was given back")
    }

    @Test
    fun knownSecretsAreNowhereInTheScrubbedFile_notCutBetweenArrivals_notCutBetweenParts() {
        val file = runSavedToAFile()
        for (s in listOf(
            bearer,
            cookie,
            token,
            "9f8e",
            "7d6c",
            "private-bo",
            "dy-text",
        )) {
            assertTrue(contains(file, s), "the original holds $s")
        }
        val read = read(file)
        val done =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(read, bugged(), Secrets.of(*all.toTypedArray()), memory = memory, check = ::failsWithBrokenLines),
            )
        assertEquals(BrokenLines(1), done.why)
        // The cookie is in the call and in what the peer sent: twice. Bytes that were an x already are not counted.
        val once = all.sumOf { it.count { c -> c != 'x' } }
        assertEquals((once + cookie.length).toLong(), done.overwritten.inWholeBytes)
        val scrubbedFile = done.recording.encode(memory)
        for (s in all + listOf("9f8e", "7d6c", "9f8e7d", "private-bo", "dy-text", "s3cr3t", "Zk3P")) {
            assertFalse(contains(scrubbedFile, s), "$s is in the scrubbed file")
        }
        assertTrue(contains(scrubbedFile, "GET /reset/"), "what is not secret stays")
        val first = ByteArray(40) { scrubbedFile[it] }.decodeToString()
        assertTrue(first.startsWith("socket-recording v11 SCRUBBED"), first)

        // The scrubbed file reads back, follows itself, fails with the bug, passes with the fix.
        val again = read(scrubbedFile)
        assertEquals(com.ditchoom.sansio.RecordingLabel.Scrubbed, again.label)
        val buggy = play(again, bugged(), memory)
        assertEquals(ReplayResult.Same, buggy.result, "$buggy")
        assertEquals(Verdict.Fails(BrokenLines(1)), failsWithBrokenLines(buggy))
        buggy.close()
        val clean = play(again, fixed(), memory)
        assertEquals(Verdict.Passes, failsWithBrokenLines(clean))
        clean.close()

        again.release()
        done.recording.release()
        read.release()
        finish(scrubbedFile, file)
    }

    @Test
    fun contentsAreOverwrittenWhenAsked_withNoSecretNamed() {
        val file = runSavedToAFile()
        val read = read(file)
        val protocol = bugged()
        val done =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(read, protocol, Secrets.None, ScrubContents.Overwrite(protocol), memory, check = ::failsWithBrokenLines),
            )
        assertEquals(bodyText.count { it != 'x' }.toLong(), done.overwritten.inWholeBytes)
        val scrubbedFile = done.recording.encode(memory)
        assertFalse(contains(scrubbedFile, "private-bo"))
        assertFalse(contains(scrubbedFile, "dy-text"))
        assertTrue(contains(scrubbedFile, bearer), "only contents were asked for")
        done.recording.release()
        read.release()
        finish(scrubbedFile, file)
    }

    @Test
    fun aSecretTheFailureNeedsIsAnsweredWithWhatChanged() {
        val file = runSavedToAFile()
        val read = read(file)
        val changed =
            assertIs<Scrubbed.Changed<BrokenLines>>(
                scrubbed(read, bugged(), Secrets.of("TICKET 12"), memory = memory, check = ::failsWithBrokenLines),
            )
        assertEquals(BrokenLines(1), changed.was)
        assertEquals(Verdict.Passes, changed.now)
        read.release()
        finish(file)
    }

    @Test
    fun aRecordingThatDoesNotFailHasNothingToScrub() {
        val file = runSavedToAFile()
        val read = read(file)
        assertIs<Scrubbed.NotFailing>(scrubbed(read, fixed(), Secrets.of(bearer), memory = memory, check = ::failsWithBrokenLines))
        read.release()
        finish(file)
    }

    @Test
    fun aSecretIsOneToAKilobyteOfCharacters() {
        assertFailsWith<SecretInvalid> { Secrets.of("") }
        assertFailsWith<SecretInvalid> { Secrets.of("x".repeat(Secrets.MAX_LENGTH + 1)) }
        assertEquals("Secrets(2)", Secrets.of("a", "b").toString())
    }

    // ── the other forms of a secret ──────────────────────────────────────────────────────────────────────────────

    private val phrase = "p@ss word!/9f8e7d6c5b"

    /** The base64 text of [pad] bytes, the secret, then `END`: its middle holds only characters made of the secret's own bytes. */
    private fun base64Line(pad: Int): String = Base64.encode(("a".repeat(pad) + phrase + "END").encodeToByteArray())

    private fun core(pad: Int): String = base64Line(pad).let { it.substring(4, it.length - 6) }

    private fun cutAnywhere(
        text: String,
        at: Int,
    ): List<String> = listOf("NOTE " + text.substring(0, at), text.substring(at) + "\n")

    @Test
    fun percentEncodedAndBase64FormsAreFoundAtEveryAlignment_inArrivalsCutAnywhereAndInCallParts() {
        val percent = "p%40ss%20word%21%2F9f8e7d6c5b"
        val feeds = ArrayList<String>()
        feeds += cutAnywhere(percent, 7)
        for (pad in 0..2) feeds += cutAnywhere(base64Line(pad), 9 + pad)
        feeds += listOf("TICKET 12", "34\nTICKET 7\n")
        val callNote = "GET /x?q=$percent&b=${base64Line(1)}"
        val file = runSavedToAFile(callNote, feeds)
        assertTrue(contains(file, "GET /x?q=$percent"), "the original holds the percent-encoded form in the call")
        assertTrue(contains(file, core(1)), "the original holds base64 in the call")
        val read = read(file)
        val done =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(read, bugged(), Secrets.of(phrase), memory = memory, check = ::failsWithBrokenLines),
            )
        assertEquals(SecretForm.All, done.searched)
        val scrubbedFile = done.recording.encode(memory)
        assertFalse(contains(scrubbedFile, percent), "percent-encoded form is in the scrubbed file")
        assertFalse(contains(scrubbedFile, "p%40ss"))
        for (pad in 0..2) assertFalse(contains(scrubbedFile, core(pad)), "base64 at alignment $pad is in the scrubbed file")
        assertFalse(contains(scrubbedFile, base64Line(1).substring(4, 14)), "the call's base64 form")
        assertTrue(contains(scrubbedFile, "GET /x?q="), "what is not secret stays")
        done.recording.release()
        read.release()
        finish(scrubbedFile, file)
    }

    @Test
    fun aSecretInAPeersFailureTextIsOverwritten_andAProtocolsOwnFailureIsNamedAsNotSearched() {
        val reason = "bye $bearer"
        val file = runSavedToAFile(end = End.PeerClosed(EndCode.None, PeerReason.of(reason)))
        assertTrue(contains(file, bearer), "the original holds the secret in the failure's text")
        val read = read(file)
        val done =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(read, bugged(), Secrets.of(bearer, "TICKET 7"), memory = memory, check = ::failsWithBrokenLines),
            )
        val scrubbedFile = done.recording.encode(memory)
        assertFalse(contains(scrubbedFile, bearer))
        assertTrue(contains(scrubbedFile, "bye "), "the rest of the text stays")
        done.recording.release()
        read.release()
        finish(scrubbedFile, file)

        val threw = runSavedToAFile(end = TextRejected("no such token $token"))
        val readThrew = read(threw)
        val could =
            assertIs<Scrubbed.CouldNotCheck>(
                scrubbed(readThrew, bugged(), Secrets.of(token, "TICKET 7"), memory = memory, check = ::failsWithBrokenLines),
            )
        assertEquals(1, could.places.filterIsInstance<NotSearched.FailureText>().size, "${could.places}")
        readThrew.release()
        finish(threw)
    }

    @Test
    fun aLayerThatEncodesWhatThePeerSendsIsNamedAndTheFileIsNotCalledScrubbed() {
        val file = runSavedToAFile()
        val read = read(file)
        val could =
            assertIs<Scrubbed.CouldNotCheck>(
                scrubbed(
                    read,
                    bugged().also {
                        it.encoding = BytesEncoding.Layer("HPACK")
                    },
                    Secrets.of(bearer),
                    memory = memory,
                    check = ::failsWithBrokenLines,
                ),
            )
        val encoded = could.places.filterIsInstance<NotSearched.Encoded>()
        assertEquals(listOf("HPACK"), encoded.map { it.by })
        assertEquals(1, could.places.size, "${could.places}")
        read.release()
        finish(file)
    }

    @Test
    fun aSecretFoundNowhereWhileTheMachineSentBytesMayBeInTheChecksumOfWhatItSent() {
        val file = runSavedToAFile()
        val read = read(file)
        val could =
            assertIs<Scrubbed.CouldNotCheck>(
                scrubbed(read, bugged(), Secrets.of(bearer, "from-the-settings"), memory = memory, check = ::failsWithBrokenLines),
            )
        assertEquals(1, could.places.filterIsInstance<NotSearched.SentSecret>().size, "${could.places}")
        read.release()
        finish(file)
    }
}
