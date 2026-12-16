package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.LoopLoad
import com.ditchoom.quic.quiche.core.observe.LoopWindow
import com.ditchoom.quic.quiche.core.observe.MoveWhy
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.observe.kind
import com.ditchoom.quic.quiche.core.observe.word
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where a stream's steps should run, from their times and their loop's windows: [StreamSteer]'s rules, one at a time. */
class StreamSteerTests {
    private val load = LoopLoad()
    private var window = 0L

    /** The loop's clock, driven by hand: a window closes at it, a step ends at it. */
    private var clock = 1_000_000_000L
    private val moves = ArrayList<StreamSide>()
    private val whys = ArrayList<MoveWhy>()
    private val crowd = ConnSteer(load)

    private fun steer(start: StreamSide = StreamSide.Loop) =
        StreamSteer(
            load,
            crowd,
            start,
            object : SeatReport {
                override fun moved(
                    to: StreamSide,
                    why: MoveWhy,
                ) {
                    moves += to
                    whys += why
                }

                override fun held(
                    on: StreamSide,
                    nanos: Long,
                ) = Unit
            },
        )

    /** The loop closes a window that was [busy] per mille in passes and [handler] per mille in handler steps. */
    private fun close(
        busy: Int = 100,
        handler: Int = 10,
    ) = load.publish(LoopWindow.of(++window, busy, handler), clock)

    /** A step of [nanos] ending now, on the test's clock. */
    private fun StreamSteer.stepped(nanos: Long): StreamSide = stepped(nanos, clock)

    /** [windows] windows of the loop's time pass, and the loop, parked, closes none. */
    private fun idleFor(windows: Int) {
        clock += windows * LoopCounts.LOAD_WINDOW_NANOS
    }

    @Test
    fun shortStepsOnACalmLoopStayOnTheLoop() {
        val steer = steer()
        repeat(100) {
            close()
            repeat(50) { assertEquals(StreamSide.Loop, steer.stepped(MICRO)) }
        }
        assertEquals(emptyList(), moves)
    }

    @Test
    fun twoLongStepsMoveTheStreamToTheWorkers() {
        val steer = steer()
        close()
        assertEquals(StreamSide.Loop, steer.stepped(StreamSteer.LONG_STEP_NANOS - 1))
        assertEquals(StreamSide.Loop, steer.stepped(StreamSteer.LONG_STEP_NANOS), "one long step may be a pause of the process")
        assertEquals(StreamSide.Workers, steer.stepped(StreamSteer.LONG_STEP_NANOS))
        assertEquals(listOf(StreamSide.Workers), moves)
    }

    @Test
    fun longStepsWithACalmWindowBetweenThemDoNotMoveTheStream() {
        val steer = steer()
        repeat(50) {
            close()
            steer.stepped(StreamSteer.LONG_STEP_NANOS)
            close()
            // The long step's own window is not calm, so a calm one passes before the next long step.
            close()
            assertEquals(StreamSide.Loop, steer.stepped(MICRO))
            close()
            assertEquals(StreamSide.Loop, steer.stepped(MICRO))
        }
        assertEquals(emptyList(), moves)
    }

    /**
     * The two long steps of CoreStreamPlacementTests' moved stream, as a slow runner or a paused process spreads them: the stream's
     * short steps in a window of their own between the long steps are a calm window, and the long count starts over.
     */
    @Test
    fun aWindowOfOnlyShortStepsBetweenTwoLongStepsKeepsTheStreamOnTheLoop() {
        val steer = steer()
        close()
        steer.stepped(StreamSteer.LONG_STEP_NANOS * 3 / 2)
        close()
        steer.stepped(MICRO)
        close()
        assertEquals(StreamSide.Loop, steer.stepped(StreamSteer.LONG_STEP_NANOS * 3 / 2))
        assertEquals(emptyList(), moves)
    }

    /** The same steps with the short one in the long step's next window and the second long step in it too: moved at the second. */
    @Test
    fun aShortStepAndTheNextLongStepInTheWindowAfterTheFirstMoveTheStream() {
        val steer = steer()
        close()
        steer.stepped(StreamSteer.LONG_STEP_NANOS * 3 / 2)
        close()
        steer.stepped(MICRO)
        assertEquals(StreamSide.Workers, steer.stepped(StreamSteer.LONG_STEP_NANOS * 3 / 2))
        assertEquals(listOf(StreamSide.Workers), moves)
    }

    @Test
    fun aStreamThatHogsALoopBusyWithHandlerStepsMoves() {
        val steer = steer()
        close(busy = 800, handler = StreamSteer.HOG_LOOP_PERMILLE)
        var spent = 0L
        while (spent + STEP < StreamSteer.HOG_STREAM_NANOS) {
            assertEquals(StreamSide.Loop, steer.stepped(STEP), "under its share of the window it stays")
            spent += STEP
        }
        assertEquals(StreamSide.Workers, steer.stepped(STEP))
    }

    @Test
    fun aStreamAloneOnItsLoopIsNotMovedForTakingItsHandlerTime() {
        val steer = steer()
        // Each window, the stream's own steps are all of the loop's handler steps: 400 per mille of it.
        val perWindow = LoopCounts.LOAD_WINDOW_NANOS * 400 / 1000
        // Its first window: before it, the loop ran no handler steps.
        close()
        repeat(20) { round ->
            if (round > 0) close(busy = 700, handler = 400)
            var spent = 0L
            while (spent < perWindow) {
                assertEquals(StreamSide.Loop, steer.stepped(STEP))
                spent += STEP
            }
        }
        assertEquals(emptyList(), moves)
    }

    @Test
    fun aStreamAloneOnItsLoopIsNotMovedForAStepTheLoopClosedItsWindowOver() {
        // The numbers of a macOS arm64 run: the loop closed the window the stream's one 3 ms step ended in (handler 305,
        // busy 628) before the step was reported, and the stream's own last window was 7 per mille.
        val steer = steer()
        close(busy = 628, handler = 10)
        assertEquals(StreamSide.Loop, steer.stepped(70_000L))
        close(busy = 628, handler = 305)
        close(busy = 628, handler = 305)
        assertEquals(StreamSide.Loop, steer.stepped(3_121_875L), "the 305 per mille are the stream's own, alone on its loop")
        assertEquals(emptyList(), moves)
    }

    @Test
    fun aCheapStepAfterAnIdleGapDoesNotMoveAStreamForTheBusyWindowBefore() {
        // The loop closed a busy window, then parked: it closes no window until it wakes. The stream's steps since that window
        // were under the hog bound; the gap has passed; the one cheap step after it takes them over, and the window it reads
        // is the stale one. It did nothing wrong in the gap, and the loop did nothing at all.
        val steer = steer()
        close(busy = 800, handler = StreamSteer.HOG_LOOP_PERMILLE)
        assertEquals(StreamSide.Loop, steer.stepped(StreamSteer.HOG_STREAM_NANOS - STEP))
        idleFor(3)
        assertEquals(StreamSide.Loop, steer.stepped(STEP), "the loop was idle for three windows")
        assertEquals(emptyList(), moves)
    }

    @Test
    fun aFirstLongStepReadingAWindowOtherStreamsFilledMovesAtOnceUnlessALoopGapPassedFirst() {
        // The numbers of an API 36 emulator run: the stream's first step, 3104 us, read a window of busy 720, handler 389,
        // all of it other streams' (the stream's own 0). Right after their echoes that is a hog at the first long step; a
        // stale bound of quiet before it is not.
        close(busy = 720, handler = 389)
        val hurried = steer()
        assertEquals(StreamSide.Workers, hurried.stepped(3_104_000L))
        assertEquals(listOf<MoveWhy>(MoveWhy.Hog(3_104, 720, 389, 0)), whys)

        moves.clear()
        whys.clear()
        close(busy = 720, handler = 389)
        val paced = steer()
        idleFor(2)
        assertEquals(StreamSide.Loop, paced.stepped(3_104_000L), "a window between the echoes and the step left the loop calm")
        assertEquals(emptyList(), moves)
    }

    @Test
    fun aGapUnderTheStaleBoundKeepsTheWindowBeforeIt() {
        // The control: a window a running loop closed is not read as idle when it has not yet had the time to close the next.
        val steer = steer()
        close(busy = 800, handler = StreamSteer.HOG_LOOP_PERMILLE)
        assertEquals(StreamSide.Loop, steer.stepped(StreamSteer.HOG_STREAM_NANOS - STEP))
        clock += LoopLoad.STALE_NANOS - 1
        assertEquals(StreamSide.Workers, steer.stepped(STEP))
        assertEquals(listOf(StreamSide.Workers), moves)
    }

    @Test
    fun aStreamThatHogsAfterTheGapStillMoves() {
        // The gap decays the window; it does not excuse a stream that then fills a busy one.
        val steer = steer()
        close(busy = 800, handler = StreamSteer.HOG_LOOP_PERMILLE)
        steer.stepped(MICRO)
        idleFor(3)
        close(busy = 800, handler = StreamSteer.HOG_LOOP_PERMILLE)
        var spent = 0L
        while (spent + STEP < StreamSteer.HOG_STREAM_NANOS) {
            assertEquals(StreamSide.Loop, steer.stepped(STEP))
            spent += STEP
        }
        assertEquals(StreamSide.Workers, steer.stepped(STEP))
    }

    @Test
    fun aSaturatedWindowBeforeAGapDoesNotSendTheConnectionsStreamsToTheWorkers() {
        val streams = List(3) { steer() }
        close(busy = StreamSteer.SATURATED_PERMILLE)
        idleFor(5)
        streams.forEach { assertEquals(StreamSide.Loop, it.stepped(MICRO), "the loop has been parked since the saturated window") }
        assertEquals(emptyList(), moves)
        assertEquals(0, crowd.now().outings)
    }

    @Test
    fun aHeavyStreamOnALoopWithTimeToSpareStays() {
        val steer = steer()
        repeat(20) {
            close(busy = StreamSteer.CALM_LOOP_PERMILLE - 1, handler = 500)
            repeat(100) { assertEquals(StreamSide.Loop, steer.stepped(STEP)) }
        }
    }

    @Test
    fun aHeavyStreamOnALoopWithFewHandlerStepsStays() {
        val steer = steer()
        repeat(20) {
            close(busy = 700, handler = StreamSteer.HOG_LOOP_PERMILLE - 1)
            repeat(100) { assertEquals(StreamSide.Loop, steer.stepped(STEP)) }
        }
    }

    @Test
    fun aSaturatedLoopMovesEveryStreamOfTheConnectionAtTheFirstStepOfAny() {
        val streams = List(3) { steer() }
        close(busy = StreamSteer.SATURATED_PERMILLE)
        assertEquals(StreamSide.Workers, streams[0].stepped(MICRO))
        // The others' first steps since: they go too, without a step of their own on the saturated loop counted.
        assertEquals(listOf(StreamSide.Workers, StreamSide.Workers), streams.drop(1).map { it.stepped(MICRO) })
    }

    @Test
    fun theConnectionsStreamsComeBackTogetherAndEachReturnDoublesTheWait() {
        val streams = List(3) { steer() }
        close(busy = StreamSteer.SATURATED_PERMILLE)
        streams.forEach { assertEquals(StreamSide.Workers, it.stepped(MICRO)) }
        repeat(StreamSteer.FIRST_NEED - 1) {
            close()
            streams.forEach { assertEquals(StreamSide.Workers, it.stepped(MICRO), "a stream came back alone") }
        }
        close()
        streams.forEach { assertEquals(StreamSide.Loop, it.stepped(MICRO), "the streams came back apart") }
        close(busy = StreamSteer.SATURATED_PERMILLE)
        streams.forEach { assertEquals(StreamSide.Workers, it.stepped(MICRO)) }
        repeat(StreamSteer.FIRST_NEED * 2 - 1) {
            close()
            streams.forEach { assertEquals(StreamSide.Workers, it.stepped(MICRO), "the second return did not wait twice as long") }
        }
        close()
        streams.forEach { assertEquals(StreamSide.Loop, it.stepped(MICRO)) }
    }

    @Test
    fun aStreamMovedByItsOwnLongStepsLeavesTheConnectionsOtherStreamsOnTheLoop() {
        val busy = steer()
        val quiet = steer()
        close()
        assertEquals(StreamSide.Workers, busy.longTwice())
        repeat(20) {
            close()
            assertEquals(StreamSide.Loop, quiet.stepped(MICRO), "the quiet stream followed the busy one")
            busy.stepped(MICRO)
        }
        assertEquals(StreamSide.Loop, StreamSteer.startOn(crowd, clock), "a new stream started where the busy one went")
        assertEquals(0, crowd.now().outings, "one stream's move moved the connection's streams together")
    }

    @Test
    fun eachTimeTheConnectionsStreamsLeaveTheLoopTogetherIsCountedOnce() {
        val streams = List(2) { steer() }
        assertEquals(CrowdWord.ON_THE_LOOP.side, crowd.now().side)
        repeat(3) { outing ->
            close(busy = StreamSteer.SATURATED_PERMILLE)
            repeat(3) { streams.forEach { it.stepped(MICRO) } }
            assertEquals(StreamSide.Workers, crowd.now().side)
            assertEquals(outing + 1, crowd.now().outings, "an outing is counted when the streams leave, once")
            while (crowd.now().side == StreamSide.Workers) {
                close()
                streams.forEach { it.stepped(MICRO) }
            }
            assertEquals(outing + 1, crowd.now().outings, "a return is not an outing")
        }
    }

    @Test
    fun aNewStreamStartsWhereItsConnectionsStreamsAre() {
        assertEquals(StreamSide.Loop, StreamSteer.startOn(crowd, clock))
        close(busy = StreamSteer.SATURATED_PERMILLE)
        assertEquals(StreamSide.Workers, StreamSteer.startOn(crowd, clock))
        // A loop with time to spare: the connection's streams stay off it until it has been calm long enough.
        close(busy = StreamSteer.CALM_LOOP_PERMILLE - 1, handler = 500)
        assertEquals(StreamSide.Workers, StreamSteer.startOn(crowd, clock))
    }

    @Test
    fun aNewStreamAfterAnIdleGapStartsOnTheLoopAndDoesNotMoveTheCrowd() {
        close(busy = StreamSteer.SATURATED_PERMILLE)
        close(busy = StreamSteer.SATURATED_PERMILLE)
        idleFor(5)
        assertEquals(StreamSide.Loop, StreamSteer.startOn(crowd, clock), "the saturated window the parked loop never closed is aged")
        assertEquals(0, crowd.now().outings, "a stale window moved the connection's streams")
        assertEquals(StreamSide.Loop, StreamSteer.startOn(crowd), "with no time at hand the crowd's own side is read, no window")
    }

    @Test
    fun aNewStreamWithNoTimeAtHandReadsNoWindowAndStartsWhereTheCrowdWas() {
        close(busy = StreamSteer.SATURATED_PERMILLE)
        assertEquals(StreamSide.Loop, StreamSteer.startOn(crowd), "no step has moved the crowd yet: a window read here moved nothing")
        assertEquals(0, crowd.now().outings)
        assertEquals(StreamSide.Workers, StreamSteer.startOn(crowd, clock), "a step's time reads the window")
        assertEquals(StreamSide.Workers, StreamSteer.startOn(crowd), "and the crowd stays where that step left it")
    }

    @Test
    fun aMovedStreamComesBackAfterCalmWindowsAndEachReturnDoublesTheWait() {
        val steer = steer()
        close()
        steer.longTwice()
        var windows = 0
        while (steer.stepped(MICRO) == StreamSide.Workers) {
            close()
            windows++
        }
        assertEquals(StreamSteer.FIRST_NEED + 1, windows, "the first return waits the long step's window, then FIRST_NEED calm ones")
        steer.longTwice()
        windows = 0
        while (steer.stepped(MICRO) == StreamSide.Workers) {
            close()
            windows++
        }
        assertEquals(2 * StreamSteer.FIRST_NEED + 1, windows, "the second waits twice as many calm ones")
    }

    @Test
    fun aStreamDoesNotComeBackWhileItsLoopIsBusy() {
        val steer = steer()
        close()
        steer.longTwice()
        repeat(100) {
            close(busy = StreamSteer.CALM_LOOP_PERMILLE, handler = 0)
            assertEquals(StreamSide.Workers, steer.stepped(MICRO))
        }
        repeat(100) {
            close(busy = 100, handler = StreamSteer.HOG_LOOP_PERMILLE / 2)
            assertEquals(StreamSide.Workers, steer.stepped(MICRO))
        }
    }

    @Test
    fun aLoadThatAlternatesEveryWindowMovesTheStreamOnlyLogarithmicallyOften() {
        val steer = steer()
        val windows = 100_000
        for (w in 0 until windows) {
            close()
            // Every other window has one long step; the rest are calm.
            if (w % 2 == 0) steer.longTwice() else steer.stepped(MICRO)
        }
        // Each long step finds the stream on the loop at most once per return, and returns need ever more calm windows in a
        // row, which an alternating load never gives: the stream leaves once and stays.
        assertEquals(listOf(StreamSide.Workers), moves)
    }

    @Test
    fun aLoadThatComesInBurstsMovesTheStreamAtMostTwiceADoubling() {
        val steer = steer()
        var w = 0
        // Bursts of long steps, each followed by a calm stretch longer than any wait the steer can ask for.
        repeat(40) {
            close()
            steer.longTwice()
            repeat(64) {
                close()
                steer.stepped(MICRO)
                w++
            }
        }
        // Returns wait 4, 8, 16, 32 windows, then 64 or more: a calm stretch of 64 covers the first five, not later ones.
        assertTrue(moves.size <= 2 * 5 + 1, "moves: ${moves.size}")
        assertTrue(w > 0)
    }

    private fun StreamSteer.longTwice(): StreamSide {
        stepped(StreamSteer.LONG_STEP_NANOS)
        return stepped(StreamSteer.LONG_STEP_NANOS)
    }

    @Test
    fun twoLongStepsAreReportedWithTheirTimes() {
        val steer = steer()
        close()
        steer.stepped(StreamSteer.LONG_STEP_NANOS + 3_000)
        steer.stepped(StreamSteer.LONG_STEP_NANOS + 5_000)
        assertEquals(listOf<MoveWhy>(MoveWhy.LongSteps(2, 2_003, 2_005)), whys)
    }

    @Test
    fun aHogIsReportedWithTheMeasuresItMovedOn() {
        val steer = steer()
        close(busy = 800, handler = StreamSteer.HOG_LOOP_PERMILLE)
        var spent = 0L
        while (spent < StreamSteer.HOG_STREAM_NANOS) {
            steer.stepped(STEP)
            spent += STEP
        }
        assertEquals(listOf<MoveWhy>(MoveWhy.Hog(spent / 1_000, 800, StreamSteer.HOG_LOOP_PERMILLE, 0)), whys)
    }

    @Test
    fun aSaturatedLoopMovesAStreamForTheConnection() {
        val steer = steer()
        close(busy = StreamSteer.SATURATED_PERMILLE)
        steer.stepped(MICRO)
        assertEquals(listOf<MoveWhy>(MoveWhy.Connection(StreamSteer.SATURATED_PERMILLE)), whys)
    }

    @Test
    fun aReturnIsReportedWithTheCalmWindowsItWaitedFor() {
        val steer = steer()
        close()
        steer.longTwice()
        while (steer.stepped(MICRO) == StreamSide.Workers) close()
        assertEquals(listOf(StreamSide.Workers, StreamSide.Loop), moves)
        assertEquals(MoveWhy.Return(StreamSteer.FIRST_NEED, StreamSteer.FIRST_NEED), whys.last())
    }

    @Test
    fun everyReasonRoundTripsThroughItsRecordWord() {
        listOf(
            MoveWhy.LongSteps(2, 2_003, 2_005),
            MoveWhy.Hog(312, 800, 250, 17),
            MoveWhy.Connection(900),
            MoveWhy.Return(4, 8),
        ).forEach { assertEquals(it, MoveWhy.of(it.kind, it.word)) }
    }

    private companion object {
        const val MICRO = 2_000L
        const val STEP = 20_000L
    }
}
