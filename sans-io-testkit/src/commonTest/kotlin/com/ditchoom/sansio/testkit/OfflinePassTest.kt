package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.KiB
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.CancelledOpReused
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.DueNotAhead
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OfflinePassBegan
import com.ditchoom.sansio.OfflinePassRunning
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.QueuedCancelled
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.StoreAnswered
import com.ditchoom.sansio.StorePlace
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a session does with its queued operations while no link is up, on a [VirtualClock] that moves only when the test moves it:
 * expiry, cancel, the store's group commit, the one timer kept, a link that comes up in the middle of a pass, and every ending. Each
 * test counts its messages' buffers out and in.
 */
class OfflinePassTest {
    private val clock = VirtualClock()
    private val transport = VirtualTransport(clock)
    private val memory = LiveBuffers()
    private val journal = Journal()
    private val lost = End.Lost(LossKind.Other)

    private fun at(second: Int) = Due.at(Nanos(second * Posts.SECOND))

    private fun secondsKept() = clock.wakesKept.map { it.raw / Posts.SECOND }

    private fun advance(seconds: Int) = transport.advance(seconds * Posts.SECOND)

    private fun Posts.session() = Session(this, Replaying.Off)

    // ── expiry, and the one timer ───────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMessageExpiresAtItsTimeWithNoLinkAndGivesItsPlaceAndItsMemoryBack() {
        val posts = Posts(memory, limits = Limits.Default.withMaxInFlightOps(1))
        val session = posts.session()
        session.startOn(transport)
        val post = posts.post(session, "hello", at(5))
        assertEquals(listOf(5L), secondsKept())
        advance(4)
        assertEquals("", post.log.toString())
        advance(1)
        assertEquals("released;settled -1;", post.log.toString())
        assertEquals(emptyList(), secondsKept(), "nothing waits, so nothing is armed")
        memory.assertNoneLive()
        val next = posts.post(session, "the only place")
        assertEquals("the only place", transport.open().written())
        assertEquals("run;released;settled 14;", next.log.toString())
        memory.assertNoneLive()
    }

    @Test
    fun whileNothingIsDueNothingIsArmed() {
        val posts = Posts(memory)
        val session = posts.session()
        session.startOn(transport)
        assertEquals(emptyList(), clock.wakesKept, "a session that queued nothing")
        posts.post(session, "waits for ever")
        assertEquals(emptyList(), clock.wakesKept, "a message that never expires")
        assertEquals("waits for ever", transport.open().written())
        memory.assertNoneLive()
    }

    @Test
    fun anEarlierTimeMovesTheTimerAndALaterOneDoesNot() {
        val posts = Posts(memory)
        val session = posts.session()
        session.startOn(transport)
        posts.post(session, "b", at(20))
        posts.post(session, "c", at(30))
        assertEquals(listOf(20L), secondsKept())
        posts.post(session, "a", at(10))
        assertEquals(listOf(10L), secondsKept(), "one timer, moved")
        advance(10)
        assertEquals(listOf(20L), secondsKept())
        advance(10)
        assertEquals(listOf(30L), secondsKept())
        advance(10)
        assertEquals(emptyList(), secondsKept())
        assertEquals(listOf("b@0", "c@0", "a@0", "a@10", "b@20", "c@30"), posts.asked, "each is asked at first, and when it is due")
        memory.assertNoneLive()
    }

    @Test
    fun aLinkThatComesUpDropsTheTimerAndOneThatEndsArmsItAgainForWhatIsStillQueued() {
        val posts = Posts(memory)
        val session = posts.session()
        session.startOn(transport)
        posts.post(session, "sent", at(50))
        val link = transport.open()
        assertEquals("sent", link.written())
        assertEquals(emptyList(), secondsKept())
        link.end(lost)
        posts.post(session, "x", at(3))
        assertEquals(listOf(3L), secondsKept())
        // The next dial fails: there is still no link, and the message still expires.
        advance(1)
        transport.refuse(lost)
        assertEquals(listOf(3L), secondsKept())
        advance(2)
        assertEquals(emptyList(), secondsKept())
        memory.assertNoneLive()
    }

    @Test
    fun theStoreNamesATimeTooAndGetsItsPass() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        journal.due = at(7)
        session.startOn(transport)
        assertEquals(listOf(7L), secondsKept(), "a store is asked when the session begins")
        val before = journal.commits
        journal.due = Due.Never
        advance(7)
        assertEquals(before + 1, journal.commits)
        assertEquals(emptyList(), secondsKept())
    }

    // ── cancel ──────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aCancelledMessageGivesItsMemoryBackAtOnceAndNeverReachesALink() {
        val posts = Posts(memory, limits = Limits.Default.withMaxInFlightOps(2))
        val session = posts.session()
        session.startOn(transport)
        val gone = posts.post(session, "gone", at(5))
        val kept = posts.post(session, "kept")
        assertEquals(QueuedCancel.Cancelled, session.cancelQueued(gone.seq))
        assertEquals("released;cancelled;", gone.log.toString())
        assertEquals(1, memory.live)
        assertEquals(emptyList(), secondsKept(), "nothing is due any more")
        assertEquals(QueuedCancel.LaneWasFaster, session.cancelQueued(gone.seq), "decided once")
        val next = posts.post(session, "+next")
        assertEquals("kept+next", transport.open().written(), "its place was free again with no link")
        assertEquals(QueuedCancel.LaneWasFaster, session.cancelQueued(kept.seq))
        assertEquals("released;cancelled;", gone.log.toString())
        assertEquals("run;released;settled 5;", next.log.toString())
        memory.assertNoneLive()
    }

    @Test
    fun aMessageWhoseCallerLeftIsStillSentExpiresAndCanBeCancelled() {
        val posts = Posts(memory)
        val session = posts.session()
        session.startOn(transport)
        val expires = posts.post(session, "expires", at(1))
        val cancelled = posts.post(session, "cancelled")
        val sent = posts.post(session, "sent")
        for (post in listOf(expires, cancelled, sent)) assertEquals(Settle.Settled, session.abandon(post.seq))
        assertEquals(QueuedCancel.Cancelled, session.cancelQueued(cancelled.seq))
        assertTrue(session.abandon(cancelled.seq).isGone)
        advance(1)
        assertEquals("released;", expires.log.toString(), "its caller is not told, its memory is given back")
        assertEquals("sent", transport.open().written())
        assertEquals("run;released;", sent.log.toString())
        memory.assertNoneLive()
    }

    @Test
    fun aCancelWhileTheLaneAsksTheMessageWinsAndItsBytesAreGivenBackOnlyAfterTheAnswer() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        session.startOn(transport)
        var answer: QueuedCancel = QueuedCancel.LaneWasFaster
        val live = ArrayList<Int>()
        // The session's first place is 0; its pass runs inside the submit.
        posts.inThePass = {
            answer = session.cancelQueued(Seq(0))
            live += memory.live
        }
        val post = posts.post(session, "asked")
        assertEquals(QueuedCancel.Cancelled, answer)
        assertEquals(listOf(1), live, "the lane is reading the bytes")
        assertEquals("released;cancelled;", post.log.toString())
        assertEquals("+asked-asked|", journal.log.toString(), "the removal comes after the record, in the same commit")
        assertEquals("", transport.open().written())
        memory.assertNoneLive()
    }

    @Test
    fun aCancelThatWinsWhileTheMessageExpiresIsTheOneAnswer() {
        val posts = Posts(memory)
        val session = posts.session()
        session.startOn(transport)
        val post = posts.post(session, "x", at(1))
        var answer: QueuedCancel = QueuedCancel.LaneWasFaster
        posts.inThePass = { answer = session.cancelQueued(post.seq) }
        advance(1)
        assertEquals(QueuedCancel.Cancelled, answer)
        assertEquals("settled too late;released;cancelled;", post.log.toString())
        memory.assertNoneLive()
    }

    // ── a link that comes up ────────────────────────────────────────────────────────────────────────────────────────

    /** A transport whose dial the test opens as a real pump does: waiting for the lane first. */
    private fun opening(
        dial: SessionTest.Dial,
        opened: () -> Unit,
    ) = suspend { dial.driven.awaitOpen() }.startCoroutine(
        Continuation(EmptyCoroutineContext) {
            it.getOrThrow()
            opened()
        },
    )

    @Test
    fun aLinkThatComesUpInAPassWaitsForItsCommitThenRunsWhatIsStillQueuedInOrder() {
        val scripted = SessionTest.Scripted(clock, "tcp")
        val posts = Posts(memory, journal)
        val session = posts.session()
        SessionTest.Running(session, scripted)
        val expired = posts.post(session, "a", at(2))
        posts.post(session, "b", at(2 + 1))
        val happened = ArrayList<String>()
        posts.inThePass = {
            opening(scripted.dial) { happened += "open after ${journal.commits} commits, asked ${posts.asked.size}" }
            assertEquals(emptyList(), happened, "a pass runs")
            assertFailsWith<OfflinePassRunning> { scripted.dial.driven.opened(LinkInfo.ByteStream, LaneWake { }, clock.now()) }
            // Submitted while the link waits: the link's, not this pass's.
            posts.post(session, "c")
        }
        val before = journal.commits
        clock.advance(2 * Posts.SECOND)
        assertEquals(listOf("open after ${before + 1} commits, asked 3"), happened)
        assertEquals(emptyList(), secondsKept(), "the link's lane keeps no offline timer")
        val link = scripted.dial.open(clock)
        assertEquals("bc", link.written(), "in order, and not what expired in the pass")
        assertEquals("released;settled -1;", expired.log.toString())
        memory.assertNoneLive()
    }

    @Test
    fun onceALinkHasTheLaneNoPassStartsUntilItIsOver() {
        val scripted = SessionTest.Scripted(clock, "tcp")
        val posts = Posts(memory)
        val session = posts.session()
        SessionTest.Running(session, scripted)
        opening(scripted.dial) { }
        posts.post(session, "x", at(1))
        assertEquals(emptyList(), posts.asked)
        // The dial failed after all.
        scripted.dial.fail(lost)
        assertEquals(listOf("x@0"), posts.asked)
        assertEquals(listOf(1L), secondsKept())
        clock.advance(Posts.SECOND)
        memory.assertNoneLive()
    }

    @Test
    fun aMessageWhoseAppendIsNotFinishedRunsOnTheLinkAndIsToldOfItThere() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        session.startOn(transport)
        val post = posts.post(session, "x")
        assertEquals("+x|", journal.log.toString())
        val link = transport.open(room = 0)
        assertEquals("run;", post.log.toString(), "the link does not wait for the store")
        assertEquals(Settle.Settled, session.stored(journal.places.single(), Settlement.Done))
        assertEquals("run;stored Done;", post.log.toString(), "told on the link's turn, and not asked again")
        assertEquals(listOf("x@0"), posts.asked)
        link.room(1)
        assertEquals("x", link.written())
        assertEquals("run;stored Done;released;settled 1;", post.log.toString())
        memory.assertNoneLive()
    }

    // ── the store ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aPassIsOneCommitAndTheStoreAnswersFromInsideTheAppendOrLater() {
        val inline =
            object : Journal() {
                lateinit var session: Session

                override fun append(
                    record: String,
                    place: StorePlace,
                ) {
                    super.append(record, place)
                    if (record == "+now") assertEquals(Settle.Settled, session.stored(place, Settlement.Done))
                }
            }
        val posts = Posts(memory, inline)
        val session = posts.session()
        inline.session = session
        // Three in the inbox before the session runs: one pass takes them all.
        val a = posts.post(session, "a")
        val now = posts.post(session, "now")
        val b = posts.post(session, "b")
        session.startOn(transport)
        assertEquals("+a+now+b|", inline.log.toString())
        assertEquals("stored Done;", now.log.toString())
        assertEquals(Settle.Settled, session.stored(inline.places[0], Settlement.Done))
        assertEquals(Settle.AlreadySettled, session.stored(inline.places[0], Settlement.Abandoned))
        assertEquals("stored Done;", a.log.toString())
        assertEquals(Settle.Settled, session.stored(inline.places[2], Settlement.Abandoned))
        assertEquals("stored Abandoned;released;settled -2;", b.log.toString(), "it cannot be kept, and says so")
        assertEquals(Settle.Superseded, session.stored(inline.places[2], Settlement.Done), "a stale answer touches nothing")
        assertEquals("anow", transport.open().written())
        memory.assertNoneLive()
    }

    @Test
    fun anAnswerForAPlaceThatHasANewOwnerIsSuperseded() {
        val posts = Posts(memory, journal, limits = Limits.Default.withMaxInFlightOps(1))
        val session = posts.session()
        session.startOn(transport)
        val first = posts.post(session, "first", at(1))
        advance(1)
        val second = posts.post(session, "second")
        assertEquals("released;settled -1;", first.log.toString())
        assertEquals(Settle.Superseded, session.stored(journal.places[0], Settlement.Abandoned))
        assertEquals("", second.log.toString(), "the second is not told what happened to the first")
        assertEquals(Settle.Settled, session.stored(journal.places[1], Settlement.Done))
        assertEquals("stored Done;", second.log.toString())
        assertEquals("second", transport.open().written())
        memory.assertNoneLive()
    }

    @Test
    fun aCancelBeforeTheStoreAnsweredRemovesTheRecordAfterItAndTheAnswerIsSuperseded() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        session.startOn(transport)
        val post = posts.post(session, "x")
        assertEquals(QueuedCancel.Cancelled, session.cancelQueued(post.seq))
        assertEquals("+x|-x|", journal.log.toString())
        assertEquals(Settle.Superseded, session.stored(journal.places.single(), Settlement.Done))
        assertEquals("released;cancelled;", post.log.toString())
        assertEquals("", transport.open().written())
        memory.assertNoneLive()
    }

    @Test
    fun aLinksTurnsEndAtTheStoreToo() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        session.startOn(transport)
        val link = transport.open()
        journal.due = at(9)
        val before = journal.commits
        link.flush()
        assertEquals(before + 1, journal.commits)
        journal.due = Due.Never
        advance(9)
        assertEquals(before + 2, journal.commits, "the link's own timer serves the store")
    }

    // ── the end ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aCloseWhileWaitingEndsEveryMessageOnceAndCommits() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        val run = session.startOn(transport)
        transport.refuse(lost)
        val a = posts.post(session, "a", at(50))
        val b = posts.post(session, "b")
        session.cancelQueued(b.seq)
        session.close(1.seconds, EndCode.None)
        assertTrue(run.isOver)
        assertEquals("released;ended ${End.WeFinished};", a.log.toString())
        assertEquals("released;cancelled;", b.log.toString())
        assertEquals("+a|+b|-b|", journal.log.toString(), "what ended is still in the store, what was cancelled is not")
        assertEquals(Settle.Superseded, session.stored(journal.places[0], Settlement.Done))
        assertEquals(QueuedCancel.LaneWasFaster, session.cancelQueued(a.seq))
        assertEquals(emptyList(), clock.wakesKept)
        memory.assertNoneLive()
    }

    @Test
    fun aCancelledScopeIsAGracefulEndWithALastPassForWhatIsNew() {
        val scripted = SessionTest.Scripted(clock, "tcp")
        val posts = Posts(memory, journal)
        val session = posts.session()
        val run = SessionTest.Running(session, scripted)
        val old = posts.post(session, "old", at(50))
        // The lane is a link's that never opens: what comes now waits in the inbox.
        opening(scripted.dial) { }
        val new = posts.post(session, "new")
        assertEquals("+old|", journal.log.toString())
        scripted.dial.cancel()
        assertIs<CancellationException>(run.result!!.exceptionOrNull())
        assertEquals("+old|+new|", journal.log.toString(), "the last pass kept it")
        for (post in listOf(old, new)) assertEquals("released;ended ${End.WeFinished};", post.log.toString())
        assertEquals(emptyList(), clock.wakesKept)
        memory.assertNoneLive()
    }

    @Test
    fun aPlanThatGivesUpEndsWhatIsQueued() {
        val posts = Posts(memory, reconnect = Reconnect.Never)
        val session = posts.session()
        val run = session.startOn(transport)
        val post = posts.post(session, "x", at(50))
        transport.refuse(lost)
        assertSame(lost, run.closed.last)
        assertEquals("released;ended $lost;", post.log.toString())
        assertEquals(emptyList(), clock.wakesKept)
        memory.assertNoneLive()
    }

    @Test
    fun aPassThatThrowsEndsTheSessionWithThatForEveryMessage() {
        val posts = Posts(memory)
        val session = posts.session()
        val run = session.startOn(transport)
        transport.refuse(lost)
        val a = posts.post(session, "a")
        val bug = IllegalStateException("a bug in a protocol")
        posts.inThePass = { throw bug }
        val b = posts.post(session, "b")
        assertTrue(run.isOver, "the wait for the next dial ends at once")
        assertSame(bug, assertFailsWith<IllegalStateException> { run.closed })
        for (post in listOf(a, b)) assertTrue(post.log.startsWith("released;ended ${End.Threw(bug)}"), "${post.log}")
        memory.assertNoneLive()
    }

    @Test
    fun aTimeThatIsNotAheadFailsATest() {
        val posts = Posts(memory, journal)
        val session = posts.session()
        journal.due = at(0)
        val run = session.startOn(transport)
        transport.refuse(lost)
        assertFailsWith<DueNotAhead> { run.closed }
    }

    @Test
    fun aTimeThatIsNotAheadLosesNothingInProductionAndDoesNotSpin() {
        // A transport as real ones are: it does nothing about the mistake.
        val scripted = SessionTest.Scripted(clock, "tcp")
        val posts = Posts(memory, journal)
        val told = SessionTest.States()
        val session = Session(posts, posts.limits, posts.reconnect, told, told.drains)
        val run = SessionTest.Running(session, scripted)
        journal.due = at(0)
        val post = posts.post(session, "kept")
        assertEquals(listOf(1L), secondsKept(), "asked again a second later, not at once")
        val before = journal.commits
        clock.advance(Posts.SECOND)
        assertEquals(before + 1, journal.commits)
        journal.due = Due.Never
        clock.advance(Posts.SECOND)
        assertEquals(emptyList(), secondsKept())
        assertEquals(null, run.result, "the session goes on")
        assertEquals("kept", scripted.dial.open(clock).written())
        assertEquals("run;released;settled 4;", post.log.toString())
        assertEquals(2, told.missed, "each mistake is told")
        memory.assertNoneLive()
    }

    // ── what a pass costs, and what it refuses ──────────────────────────────────────────────────────────────────────

    @Test
    fun aPassAsksWhatIsDueHoweverMuchIsQueued() {
        val many = 10_000
        val posts = Posts(memory, limits = Limits.Default.withMaxInFlightOps(many))
        val session = posts.session()
        session.startOn(transport)
        // One is due each second, in an order that has nothing to do with the order they were queued in.
        for (i in 0 until many) posts.post(session, "m", at(1 + (i * 7_919) % many))
        posts.asked.clear()
        repeat(100) { advance(1) }
        assertEquals((1..100).map { "m@$it" }, posts.asked, "one is due each second, and only that one is asked")
        assertEquals(listOf(101L), secondsKept())
        session.close(1.seconds, EndCode.None)
        transport.refuse(lost)
        memory.assertNoneLive()
    }

    @Test
    fun aCancelledMessageCannotBePlacedAgain() {
        val posts = Posts(memory)
        val session = posts.session()
        session.startOn(transport)
        val post = posts.post(session, "x")
        assertEquals(QueuedCancel.Cancelled, session.cancelQueued(post.seq))
        assertFailsWith<CancelledOpReused> { session.reserve(post, { }, { }) { } }
        assertEquals("", transport.open().written())
        memory.assertNoneLive()
    }

    // ── recorded and replayed ───────────────────────────────────────────────────────────────────────────────────────

    @OptIn(RecordsRealBytes::class)
    @Test
    fun aRecordingHoldsThePassesAndAReplayRunsThemAtTheSamePointsAndAnswersTheSame() {
        val recorder = Recorder(256.KiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val old = Posts(memory, journal)
        val session = old.session()
        val run = session.startOn(transport)
        old.post(session, "expires", at(3))
        val cancelled = old.post(session, "cancelled", at(9))
        old.post(session, "not kept")
        old.post(session, "sent")
        advance(1)
        session.cancelQueued(cancelled.seq)
        session.stored(journal.places[2], Settlement.Abandoned)
        session.stored(journal.places[3], Settlement.Done)
        advance(2)
        val link = transport.open()
        assertEquals("sent", link.written())
        advance(1)
        session.close(1.seconds, EndCode.None)
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
        val facts = recorder.recording().all.map { it.fact }
        assertTrue(facts.any { it is OfflinePassBegan && it.now.raw == 3 * Posts.SECOND }, "$facts")
        assertEquals(1, facts.count { it is QueuedCancelled })
        assertEquals(2, facts.count { it is StoreAnswered })

        val fresh = PostsProtocol(memory) { Journal() }
        val played = play(recorder.recording(), fresh, memory)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered)
        assertEquals(old.asked, fresh.sessions.single().asked, "asked in the same passes, at the same times")
        assertEquals(journal.log.toString(), (fresh.sessions.single().store as Journal).log.toString())
        played.close()

        // The same from a file: every new kind of fact is written and read back.
        val file = recorder.recording().encode(memory, "posts/1", RealBytesOnCi.Allow)
        recorder.release()
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val fromFile = PostsProtocol(memory) { Journal() }
        val again = play(read, fromFile, memory)
        assertEquals(ReplayResult.Same, again.result, "$again")
        assertEquals(old.asked, fromFile.sessions.single().asked)
        val readBack = read.recorder.recording().all
        assertEquals(facts.map { it::class }, readBack.map { it.fact::class })
        again.close()
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }
}
