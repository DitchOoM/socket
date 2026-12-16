@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.SecretInvalid
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Planted secrets: a header value, a cookie, a token in a path, body text, one of them cut between two arrivals and one between two parts. */
class ScrubbedTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    private val bearer = "Bearer s3cr3t-T0KEN"
    private val cookie = "sid=9f8e7d6c"
    private val token = "Zk3PqW9x"
    private val bodyText = "private-body-text"
    private val all = listOf(bearer, cookie, token, bodyText)

    private fun runSavedToAFile(): PlatformBuffer {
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
                "GET /reset/$token Cookie: $cookie Authorization: $bearer",
                listOf("private-bo", "dy-text"),
            )
        session.reserve(call, { error("full") }, { error("ended") }) { place ->
            val _ = session.submit(place)
        }
        transport.advance(1_000)
        link.feed("NOTE sid=9f8e")
        transport.advance(1_000)
        link.feed("7d6c\n")
        transport.advance(1_000)
        link.feed("TICKET 12")
        transport.advance(1_000)
        link.feed("34\nTICKET 7\n")
        transport.advance(1_000)
        link.finish()
        assertEquals(1, tickets.broken)
        val saved = recorder.recording().encode(memory, tickets.machine, RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    private var played: Tickets? = null

    private fun bugged(): Tickets = Tickets(bug = true).also { played = it }

    private fun fixed(): Tickets = Tickets(bug = false).also { played = it }

    private fun failsWithBrokenLines(unused: Played): Verdict<BrokenLines> {
        val n = played!!.broken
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
                scrubbed(read, ::bugged, Secrets.of(*all.toTypedArray()), memory = memory, check = ::failsWithBrokenLines),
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
        assertTrue(first.startsWith("socket-recording v2 SCRUBBED"), first)

        // The scrubbed file reads back, follows itself, fails with the bug, passes with the fix.
        val again = read(scrubbedFile)
        assertEquals(com.ditchoom.sansio.RecordingLabel.Scrubbed, again.label)
        val buggy = play(again, bugged(), memory)
        assertEquals(Course.Followed, buggy.course, "$buggy")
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
        val done =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(read, ::bugged, Secrets.None, ScrubContents.Overwrite(bugged()), memory, check = ::failsWithBrokenLines),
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
                scrubbed(read, ::bugged, Secrets.of("TICKET 12"), memory = memory, check = ::failsWithBrokenLines),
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
        assertIs<Scrubbed.NotFailing>(scrubbed(read, ::fixed, Secrets.of(bearer), memory = memory, check = ::failsWithBrokenLines))
        read.release()
        finish(file)
    }

    @Test
    fun aSecretIsOneToAKilobyteOfCharacters() {
        assertFailsWith<SecretInvalid> { Secrets.of("") }
        assertFailsWith<SecretInvalid> { Secrets.of("x".repeat(Secrets.MAX_LENGTH + 1)) }
        assertEquals("Secrets(2)", Secrets.of("a", "b").toString())
    }
}
