@file:OptIn(
    ExperimentalSansIoApi::class,
    InternalBufferApi::class,
    ExperimentalAtomicApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
)

package com.ditchoom.io

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.runCountOf
import com.ditchoom.io.chunk.ChunkMemory
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.LentBytes
import com.ditchoom.io.chunk.Packing
import com.ditchoom.io.chunk.ReceiveChunk
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.render
import com.ditchoom.sansio.Backlog
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The pump's bounds for one link. */
internal class DriveBounds(
    /** One receive chunk; what one read can fill. */
    val chunkBytes: Int,
    /** Receive chunks alive at once (read into, or held by kept slices): `chunks * chunkBytes` bounds held bytes. */
    val chunks: Int,
    /** The most bytes a machine can ask to see in one piece. */
    val maxMessageBytes: Long,
    /** Each of the two staging buffers small output is written into. */
    val stagingBytes: Int,
    /** Bodies linked by reference and not yet written; one body larger than this goes when no other waits. */
    val maxQueuedSendBytes: Long,
)

/** A machine read outside the bytes it was offered. A bug in the machine, never the link's. */
internal class ReadPastOffered(
    val position: Int,
    val head: Int,
    val tail: Int,
) : IllegalStateException()

/** A machine kept more than was left of what it was offered. */
internal class KeptPastOffered(
    val length: Int,
    val unread: Int,
) : IllegalArgumentException()

/** A machine wrote outside the room it was lent. */
internal class WrotePastRoom(
    val position: Int,
    val start: Int,
) : IllegalStateException()

/** A machine wrote after cutting [Mark.Finished]. */
internal class WroteAfterFinished : IllegalStateException()

/**
 * The sans-io contract's Spin rule, broken by `Next.Reoffer`: asked again after a re-offer that read no byte and was
 * handed no mark, with [unread] bytes unread. The violation the lane ends with. A bug in the machine.
 */
@InternalIoApi
class ReofferSpin(
    val unread: Int,
) : Spin("SansIo/Spin/ReofferSpin(unread=$unread)")

/**
 * The sans-io contract's Spin rule, broken by `Want.Hold`: held and released [rounds] times in one turn, [unread]
 * bytes still unread. The violation the lane ends with. A bug in the machine.
 */
internal class HoldSpin(
    val rounds: Int,
    val unread: Int,
) : Spin("SansIo/Spin/HoldSpin(rounds=$rounds, unread=$unread)")

/** A machine of ours broke the sans-io contract's Spin rule: the link ends as after a violation, so nothing redials it. */
@InternalIoApi
sealed class Spin(
    override val path: String,
) : End.Violated {
    override val code: WireCode get() = NoWireCode
    override val spec: SpecRef get() = SpecRef("sans-io contract, Spin")
    override val at: FrameKind get() = FrameKind.None
    override val evidence: Evidence get() = Evidence.None

    /** Our own machine's bug: the peer broke nothing. */
    override val kind: FailureKind get() = FailureKind.unexpected

    override fun toString(): String = render()

    private companion object {
        val NoWireCode = RawCode(0)
    }
}

/**
 * The pump's lane: everything that touches the session's machine, on one thread at a time and never suspending. It
 * hosts the machine as `MachineHarness` does (the kit's reference host), over a real link: the driver ([drive])
 * runs a turn for each batch of events and does the I/O the lane asks for.
 *
 * Inbound: bytes are read into pooled receive chunks. What the machine leaves unread stays where it is and is offered
 * again with the next bytes (or at once, after a flush that answers `Next.Reoffer`); when a chunk has no room left, the unread bytes move to the front of a fresh one (one
 * copy, and only of a partial unit). A unit the machine wants whole that is larger than a chunk gets a one-off chunk of
 * its size, up to [DriveBounds.maxMessageBytes]. No read is asked for while the machine holds its input, after it
 * stopped, or while every chunk is held: the peer is then held back by the link's own flow control.
 *
 * Outbound: the machine writes into one of two staging buffers; while the other is being written, it fills this one,
 * and when it is full the machine sees zero room. A linked body that fits the room is copied into it; a larger one is
 * queued by reference behind what was written, up to [DriveBounds.maxQueuedSendBytes], and goes out in the same gather.
 *
 * Allocation-free per message once warm.
 */
@OptIn(InternalIoApi::class)
internal class DriverLane(
    private val machine: Machine,
    private val link: ByteLink,
    private val pool: ReceiveChunkPool,
    private val memory: ChunkMemory,
    private val bounds: DriveBounds,
    /** Wakes the lane: what a release of a slice kept with a credit calls. Any thread. */
    private val wake: LaneWake,
) {
    /** The session behind [machine] when it is one a pump drives: told when a pass of this lane begins. */
    private val driven: Driven? = machine as? Driven

    // ── how the link ended, once it has ────────────────────────────────────────────────────────────────────────────
    var phase: LanePhase = LanePhase.Open
        private set

    /** Meaningful once [phase] is not [LanePhase.Open]. */
    lateinit var end: End
        private set

    /** The code the machine aborted with; meaningful once [phase] is [LanePhase.Aborted]. */
    var abortCode: EndCode = EndCode.None
        private set

    /** The time the machine last asked to be called at, or [NEVER]. */
    private var machineWakeAt: Long = NEVER

    /** The time the lane next needs a turn at: the machine's, or the idle trim's, whichever is sooner; [NEVER] for none. */
    val wakeAt: Long get() = minOf(machineWakeAt, trimAt)

    /** When the idle trim looks at the connection next, or [NEVER]: armed once chunk memory is idle, moved on by a fire that came early. */
    private var trimAt: Long = NEVER

    /** When bytes last arrived: how long the connection has been idle is measured from here. */
    private var lastReadAt: Long = 0L

    // ── inbound ────────────────────────────────────────────────────────────────────────────────────────────────────
    private var rx: ReceiveChunk? = null
    private var viewsLoose = false
    private lateinit var rxView: PlatformBuffer
    private lateinit var rxReadView: PlatformBuffer

    // Sized to the chunks that exist (a few), grown by [roomForView] as the pool creates more: a pool of a hundred chunks costs nothing idle.
    private var laneViews = arrayOfNulls<PlatformBuffer>(minOf(pool.slots, FIRST_VIEWS))
    private var readViews = arrayOfNulls<PlatformBuffer>(minOf(pool.slots, FIRST_VIEWS))
    private var viewOwners = arrayOfNulls<ReceiveChunk>(minOf(pool.slots, FIRST_VIEWS))

    private fun roomForView(i: Int) {
        if (i < laneViews.size) return
        val size = minOf(pool.slots, maxOf(i + 1, laneViews.size * 2))
        laneViews = laneViews.copyOf(size)
        readViews = readViews.copyOf(size)
        viewOwners = viewOwners.copyOf(size)
    }

    private var head = 0
    private var tail = 0
    private var fresh = 0

    /** The chunk a lazy link let go of last, filled up to [partTail]; meaningful while that is not 0. The lane does not hold it. */
    private lateinit var part: ReceiveChunk
    private var partTail = 0
    private var want: Want = Want.More
    private var holding = Holding.Offering

    // Whether the last flush wrote anything (staged bytes or a linked body).
    private var flushWrote = false
    private var input = Input.Open

    // Bytes read or kept plus marks handed over, ever: what a re-offer must move to be progress.
    private var progress = 0L

    // [progress] when the last flush answered `Next.Reoffer`, until the flush after it; else [NO_REOFFER].
    private var reofferedAt = NO_REOFFER
    private var reading = Io.Idle

    /** Where the read now granted writes. Valid while a read is granted. */
    val readInto: WriteBuffer get() = rxReadView

    /** Whether the link takes its buffer only once bytes are there: a waiting read then holds no chunk. */
    private val lazyReads = link.readsWithoutBuffer

    /**
     * Who may touch the lane's chunk memory while a lazy read waits: the read once its bytes are there ([TAKING]), or the idle trim
     * ([TRIMMING]). [WAITING] from the grant until one of them takes it. The lane tries the trim only by compare-and-set, so it
     * never trims under a read that is taking its chunk; a read that meets the trim waits for the end of it (a few frees).
     */
    private val gate = AtomicInt(WAITING)

    /**
     * The room a granted read takes its buffer from. Runs on the reading coroutine while the lane holds no chunk (its bytes all
     * consumed): the read in flight is then the only user of the chunk it takes, after winning the [gate] over the idle trim.
     */
    val room: ReadRoom =
        object : ReadRoom {
            override fun take(): WriteBuffer {
                if (rx == null) {
                    enterTake()
                    if (!readOnInPart()) adopt(acquire() ?: throw ReadGrantedWithNoChunk())
                }
                rxReadView.setLimit(rxReadView.capacity)
                rxReadView.position(tail)
                return rxReadView
            }
        }

    private fun enterTake() {
        while (!gate.compareAndSet(WAITING, TAKING)) {
            if (gate.load() != TRIMMING) throw ReadTookTwice()
        }
    }

    /** Gives the idle chunk memory back when the connection has read nothing for [IdleMemory.KEPT_NANOS]. */
    private fun idleTrim(now: Nanos) {
        if (trimAt <= now.raw) {
            val idleUntil = lastReadAt + IdleMemory.KEPT_NANOS
            if (now.raw < idleUntil) {
                // Fired early: the connection read since it was armed. Only the rest of the wait is armed, not one timer a message.
                trimAt = idleUntil
            } else {
                trimAt = NEVER
                trimIdleMemory()
            }
        }
        if (trimAt == NEVER && lazyReads && rx == null && pool.resident > 0 && pool.allHome) {
            trimAt = lastReadAt + IdleMemory.KEPT_NANOS
        }
    }

    private fun trimIdleMemory() {
        if (rx != null || !pool.allHome) return
        if (reading == Io.Busy) {
            // The read in flight may be taking its chunk right now: it wins, and the trim waits for the next idle period.
            if (!gate.compareAndSet(WAITING, TRIMMING)) return
            giveBackChunkMemory()
            gate.store(WAITING)
        } else {
            giveBackChunkMemory()
        }
    }

    private fun giveBackChunkMemory() {
        // Every chunk is home: its memory goes back to the factory, and the views of it with it.
        for (i in laneViews.indices) {
            laneViews[i]?.freeNativeMemory()
            laneViews[i] = null
            readViews[i]?.freeNativeMemory()
            readViews[i] = null
            viewOwners[i] = null
        }
        pool.trim()
    }

    /** Reports of the read in flight; posted to the lane as [READ]. */
    val reads: ReadResult = ReadResult()

    // ── outbound ───────────────────────────────────────────────────────────────────────────────────────────────────
    private var fill: Staging = Staging(memory, bounds.stagingBytes)
    private var spare: Staging = Staging(memory, bounds.stagingBytes)
    private var flight: Staging = spare
    private var batch = ArrayList<ReadBuffer>()
    private var inFlight = ArrayList<ReadBuffer>()

    // The views taken of a linked body's runs, one for each run of a body with several (a view is re-pointed by the next
    // one on the same link): each holds a share of a pooled run, and goes back when the write that carried it is done.
    private var batchViews = ArrayList<ReadBuffer>()
    private var flightViews = ArrayList<ReadBuffer>()
    private var linkedQueued = 0L
    private var linkedInFlight = 0L

    // The handles of the segments linked into [batch] and into the write in flight: closed once that write is done, or
    // when the lane is released. Raw handles, so a link boxes nothing.
    private var linkedHandles = Handles()
    private var flightHandles = Handles()
    private var writing = Io.Idle
    private var ours = Ours.Open

    /** The segments of the write now granted, in order. Valid while it is. */
    val writeSegments: List<ReadBuffer> get() = inFlight

    /** Whether the write now granted is our end ([ByteLink.finish]) rather than [writeSegments]. */
    val writeIsFinish: Boolean get() = writing == Io.Finishing

    /** Reports of the write in flight; posted to the lane as [WRITTEN]. */
    val writes: WriteResult = WriteResult()

    // How many bytes the machine has written in all, and how many of them the link had taken when that was last told.
    private var written = 0L
    private var takenTold = 0L

    /** Bytes the link has taken in all: the writing coroutine adds each [Portion] as it is over, then posts [TOOK] or [WRITTEN]. */
    @Volatile
    private var taken = 0L

    /** The writing coroutine, the one that writes [taken]: [portion] is over. */
    fun took(portion: Portion) {
        val before = taken
        taken = before + portion.size
    }

    private fun tellTaken() {
        val now = taken
        if (now == takenTold) return
        takenTold = now
        driven?.moves?.left(written, now)
    }

    // What the machine reads: [rxView], with slices of it lent for the call that takes them. One for the lane's life.
    private val lent = LentBytes(Leases.stripe())

    // Made when a flow's first piece is kept (HTTP and tunnels): a connection that keeps none never pays for it. The lane only.
    private lateinit var packingMade: Packing

    private fun packing(): Packing {
        if (!::packingMade.isInitialized) packingMade = Packing(pool, wake)
        return packingMade
    }

    private val inlet =
        object : Inlet {
            override val bytes: ReadBuffer get() = lent

            override fun keep(length: Int): ByteSegments {
                val at = keepAt(length)
                return rx!!.keep(at, length).also { rxView.position(at + length) }
            }

            override fun keep(
                length: Int,
                credit: Credit,
            ): ByteSegments {
                val at = keepAt(length)
                return rx!!.keep(at, length, credit, wake).also { rxView.position(at + length) }
            }

            override fun keep(
                length: Int,
                credit: Credit,
                backlog: Backlog,
            ): ByteSegments {
                val at = keepAt(length)
                if (length == 0 || packing().leaves(length, backlog) || !packing().hasRoom(length, backlog)) {
                    return rx!!.keepUnread(at, length, credit, wake, backlog).also { rxView.position(at + length) }
                }
                val piece = packing().pack(rxView, at, length, credit, backlog)
                rxView.position(at + piece.size.inWholeBytes.toInt())
                return piece
            }

            override fun gather(
                length: Int,
                backlog: Backlog,
            ): Int {
                val at = keepAt(length)
                if (!packing().gathers(length, backlog)) return 0
                val taken = packing().gather(rxView, at, length, backlog)
                rxView.position(at + taken)
                return taken
            }

            override fun keepForReader(length: Int): ByteSegments {
                val at = keepAt(length)
                return rx!!.keepUnread(at, length).also { rxView.position(at + length) }
            }

            private fun keepAt(length: Int): Int {
                val at = rxView.position()
                val unread = rxView.limit() - at
                if (length < 0 || length > unread) throw KeptPastOffered(length, unread)
                return at
            }
        }

    private val outlet =
        object : Outlet {
            override val readsStarved: Boolean get() = starved

            override fun buffer(): WriteBuffer {
                if (ours != Ours.Open) throw WroteAfterFinished()
                return fill.buffer
            }

            override fun cut(mark: Mark) {
                if (ours != Ours.Open) throw WroteAfterFinished()
                if (mark == Mark.Finished) ours = Ours.FinishOwed
            }

            override fun link(
                body: ByteSegments,
                mark: Mark,
            ): Put {
                if (ours != Ours.Open) throw WroteAfterFinished()
                val size = body.size.inWholeBytes
                if (size <= fill.room()) {
                    val buffer = fill.buffer
                    body.forEachRunInPlace { buffer.write(it) }
                    body.close()
                } else {
                    val waiting = linkedQueued + linkedInFlight
                    // A body larger than the whole bound goes alone: refused, it would never go.
                    if (waiting > 0L && waiting + size > bounds.maxQueuedSendBytes) return Put.Full
                    fill.cutInto(batch)
                    // A view of a run is re-pointed by the next one on the same link: two runs of one link need a view each.
                    val shared = body.runCountOf() > 1
                    var alone: ReadBuffer = ReadBuffer.EMPTY_BUFFER
                    body.forEachRunInPlace {
                        if (shared) {
                            val view = it.slice()
                            batchViews.add(view)
                            batch.add(view)
                        } else {
                            batch.add(it)
                            alone = it
                        }
                    }
                    linkedHandles.add(handleOf(body), alone)
                    linkedQueued += size
                }
                cut(mark)
                return Put.Taken
            }
        }

    /** Which write is, or was last, in flight. It may wrap: what is compared with it was asked during one of the last few. */
    var writeNumber = 0
        private set

    /**
     * The owner of [lent] wants it back and does not wait for the peer. What waits here goes out from a copy, and is let go of; whether the
     * write in flight has any of it too, which is for whoever has that write to say ([letGoInFlight]).
     */
    fun letGo(lent: ReadBuffer): Boolean {
        if (linkedHandles.has(lent)) {
            for (i in batch.indices) {
                val bytes = batch[i]
                if (!bytes.isThe(lent)) continue
                val copy = memory.allocate(bytes.remaining())
                copy.write(bytes)
                copy.resetForRead()
                batch[i] = copy
                batchViews.add(copy)
            }
            linkedHandles.close(lent)
        }
        return writing == Io.Busy && flightHandles.has(lent)
    }

    /** Nothing reads [lent] for the write [number] any more; one that is over let go of it by itself. */
    fun letGoInFlight(
        lent: ReadBuffer,
        number: Int,
    ) {
        if (writing == Io.Busy && writeNumber == number) flightHandles.close(lent)
    }

    // ── turns ──────────────────────────────────────────────────────────────────────────────────────────────────────

    /** The link is up and the session [Machine] was told: its first flush. */
    fun start(now: Nanos) {
        driven?.passBegan()
        lastReadAt = now.raw
        hostTurn(now)
        letGoOfEmptyChunk()
        idleTrim(now)
    }

    /** One turn for the events in [bits] (see [READ] and its siblings). */
    fun turn(
        bits: Int,
        now: Nanos,
    ) {
        driven?.passBegan()
        // A chunk came back: the flush of this turn sees reads that can go on, whatever the next ask finds.
        if (bits and RECYCLED != 0) starved = false
        if (phase == LanePhase.Open && bits and (TOOK or WRITTEN) != 0) tellTaken()
        // Neither says anything to the machine.
        if (bits and (TOOK or LET_GO).inv() == 0) return
        if (bits and READ != 0) readDone(now)
        if (bits and WRITTEN != 0) writeDone(now)
        if (phase != LanePhase.Open) return
        hostTurn(now)
        letGoOfEmptyChunk()
        idleTrim(now)
    }

    /** A lazy link's chunk goes back once every byte of it is consumed, so the next wait holds none; its memory stays with the pool. */
    private fun letGoOfEmptyChunk() {
        val current = rx ?: return
        if (!lazyReads || reading != Io.Idle || tail != head || phase != LanePhase.Open) return
        // A one-off chunk is as large as what it was made for.
        if (!viewsLoose && rxView.capacity - tail >= maxOf(1, rxView.capacity / WORTH_READING_INTO)) {
            part = current
            partTail = tail
        }
        current.release()
        rx = null
        head = 0
        tail = 0
    }

    /**
     * The next read goes on in the chunk that was let go of last while a kept slice holds that anyway and it has room, so many small reads
     * that are kept pin no more memory than a large one. False when it went back, or is full.
     */
    private fun readOnInPart(): Boolean {
        val at = partTail
        partTail = 0
        if (at == 0 || !part.retainIfHeld()) return false
        rx = part
        setViews(part, pooled = true)
        head = at
        tail = at
        return true
    }

    /**
     * Asks for the next read when one is due: answers [Grant.Go] with [readInto] ready, [Grant.Starved] when every
     * chunk is held or as many pieces are unread as may be (a release posts [RECYCLED]), or [Grant.No]. May end the link with an overrun.
     */
    fun grantRead(now: Nanos): Grant {
        val grant = grantReadNow(now)
        val starvedNow = grant == Grant.Starved
        if (starvedNow != starved) {
            starved = starvedNow
            // The machine is told by a flush at once: a wait of its own for the peer's bytes stops here, not at its next wake.
            if (starvedNow) wake.wake()
        }
        return grant
    }

    /** Whether the last ask for a read found every receive chunk held, or too many pieces unread: nothing the peer sends can arrive. The machine sees it at [Outlet.readsStarved]. */
    private var starved = false

    private fun grantReadNow(now: Nanos): Grant {
        if (phase != LanePhase.Open || reading != Io.Idle) return Grant.No
        // Stopped: read on, dropping what comes, to see the peer finish.
        val atLeast =
            when (input) {
                Input.Open -> {
                    if (inputHeld()) return Grant.No
                    if (!pool.takesPieces()) return Grant.Starved
                    want.fold({ 1 }, { it.toIntClamped() }, { 1 }, { 1 })
                }
                Input.Stopped -> 1
                else -> return Grant.No
            }
        val current = rx
        if (current == null) {
            if (lazyReads) {
                if (!pool.canLend()) return Grant.Starved
                gate.store(WAITING)
                reading = Io.Busy
                return Grant.Go
            }
            adopt(acquire() ?: return Grant.Starved)
        } else if (tail == rxView.capacity || head + atLeast > rxView.capacity) {
            val unread = tail - head
            val needed = maxOf(atLeast, unread + 1).toLong()
            if (needed > bounds.maxMessageBytes) {
                endWith(End.Overrun(Limit.MessageBytes, bounds.maxMessageBytes), now)
                return Grant.No
            }
            val next =
                if (needed <= bounds.chunkBytes) {
                    acquire() ?: return Grant.Starved
                } else {
                    oversize(maxOf(needed, minOf(unread * 2L, bounds.maxMessageBytes)).toInt())
                }
            relocate(current, next, pooled = needed <= bounds.chunkBytes)
        }
        rxReadView.setLimit(rxReadView.capacity)
        rxReadView.position(tail)
        reading = Io.Busy
        return Grant.Go
    }

    /** Asks for the next write: [Grant.Go] with [writeSegments] (or [writeIsFinish]) ready, or [Grant.No]. */
    fun grantWrite(): Grant {
        if (phase != LanePhase.Open || writing != Io.Idle) return Grant.No
        if (fill.pending() || batch.isNotEmpty()) {
            fill.cutInto(batch)
            val list = inFlight
            inFlight = batch
            batch = list
            val views = flightViews
            flightViews = batchViews
            batchViews = views
            linkedInFlight = linkedQueued
            linkedQueued = 0
            val handles = flightHandles
            flightHandles = linkedHandles
            linkedHandles = handles
            flight = fill
            fill = spare
            spare = flight
            fill.reset()
            writing = Io.Busy
            writeNumber++
            return Grant.Go
        }
        if (ours == Ours.FinishOwed) {
            ours = Ours.Finishing
            writing = Io.Finishing
            return Grant.Go
        }
        return Grant.No
    }

    /** Releases what the lane holds. Called once, after the link closed and every read and write returned. */
    fun release() {
        rx?.release()
        rx = null
        freeAll(flightViews)
        freeAll(batchViews)
        // Every view of a chunk's or a staging buffer's memory holds a share of its run: they go back before the memory does.
        for (i in laneViews.indices) {
            laneViews[i]?.freeNativeMemory()
            laneViews[i] = null
            readViews[i]?.freeNativeMemory()
            readViews[i] = null
        }
        freeLooseViews()
        fill.free()
        spare.free()
        flightHandles.closeAll()
        linkedHandles.closeAll()
    }

    /** The bits the driver passes to [turn]. */
    companion object {
        const val READ = 1
        const val WRITTEN = 2
        const val WAKE = 4
        const val TIMER = 8
        const val RECYCLED = 16

        /** The link took a portion of the write in flight and more of it is on its way. */
        const val TOOK = 32

        /** Somebody wants lent memory back ([letGo]), or the write in flight let go of some. */
        const val LET_GO = 64
        const val NEVER = Long.MAX_VALUE
        private const val FIRST_VIEWS = 4

        /** A chunk is read on into while at least this part of it is free: what kept slices pin is at most 16/15 of what was read. */
        private const val WORTH_READING_INTO = 16
        private const val WAITING = 0
        private const val TAKING = 1
        private const val TRIMMING = 2
    }

    // ── the host's turn, as MachineHarness runs it ─────────────────────────────────────────────────────────────────

    private fun hostTurn(now: Nanos) {
        var rounds = 0
        // An event reached the lane (a write done, a wake, the machine's own deadline): what the machine holds is offered again, once.
        if (holding == Holding.Parked) holding = Holding.Offering
        while (phase == LanePhase.Open) {
            val before = progress
            offer(now)
            if (phase != LanePhase.Open) return
            flushOnce(now)
            val released = holding == Holding.Released
            if (released) holding = Holding.Offering
            // A re-offer always gets its offer and the flush after it; the progress rule bounds a chain of them.
            if (reofferedAt != NO_REOFFER) continue
            if (!released || !(tail > head || input == Input.PeerFinished)) return
            // A hold that no flush could relieve (nothing read, nothing written) while output is waiting on the link: the outlet is full, and
            // only a finished write gives room back. Reading stays held (the peer is pushed back) and the lane waits for that write, any
            // other event, or the machine's own deadline, with no spin. With the outlet empty there is room, so the hold is the machine's bug.
            if (before == progress && !flushWrote && outputWaitsOnLink()) {
                holding = Holding.Parked
                return
            }
            // A machine that holds and releases forever with bytes unread breaks the Spin rule, as the kit's harness says.
            if (++rounds > MAX_ROUNDS) return spun(HoldSpin(MAX_ROUNDS, tail - head), now)
        }
    }

    private fun offer(now: Nanos) {
        while (phase == LanePhase.Open && holding == Holding.Offering) {
            val unread = tail - head
            val markPending = input == Input.PeerFinished
            if (unread == 0 && !markPending) return
            if (input == Input.Stopped || input == Input.StoppedPeerDone) return
            val wanted = want.fold({ fresh > 0 || reofferedAt != NO_REOFFER }, { unread >= it.toIntClamped() }, { true }, { false })
            if (!wanted && !markPending) return
            if (rx == null) {
                // Nothing was ever read: the peer finished at once. Offer the mark on an empty view.
                adopt(acquire() ?: return)
            }
            rxView.setLimit(tail)
            rxView.position(head)
            fresh = 0
            val mark = if (markPending) Mark.Finished else Mark.None
            lent.point(rxView)
            val answer =
                try {
                    machine.onBytes(inlet, mark, now)
                } finally {
                    lent.end()
                }
            val at = rxView.position()
            if (at < head || at > tail) throw ReadPastOffered(at, head, tail)
            val consumed = at - head
            head = at
            if (consumed > 0 || markPending) progress++
            if (markPending) input = Input.FinishOffered
            want = answer
            answer.fold({ }, { }, { holding = Holding.Held }, { code -> stopReading(code) })
            val left = tail - head
            val again = answer.fold({ false }, { it <= left.bytes }, { false }, { false })
            // Asked again for bytes it was just shown and took none of: wait for more rather than spin.
            if (!again || consumed == 0) return
        }
    }

    private fun stopReading(code: EndCode) {
        input = Input.Stopped
        head = tail
        link.stop(code)
    }

    // Reading waits while the machine holds its input, whether a flush is yet to release it or the lane waits for an event.
    private fun inputHeld(): Boolean = holding == Holding.Held || holding == Holding.Parked

    private fun outputWaitsOnLink(): Boolean = writing != Io.Idle || fill.pending() || batch.isNotEmpty()

    private fun flushOnce(now: Nanos) {
        val start = fill.position()
        val queued = linkedQueued
        val follows = reofferedAt
        reofferedAt = NO_REOFFER
        val next = machine.onFlush(outlet, now)
        if (fill.position() < start) throw WrotePastRoom(fill.position(), start)
        val wrote = fill.position() - start + linkedQueued - queued
        flushWrote = wrote > 0L
        if (flushWrote) {
            written += wrote
            driven?.moves?.left(written, takenTold)
        }
        if (holding == Holding.Held) holding = Holding.Released
        next.fold(
            { machineWakeAt = NEVER },
            { machineWakeAt = it.raw },
            {
                machineWakeAt = NEVER
                // Asked again after a re-offer that moved nothing: the Spin rule, as the kit's harness says.
                if (follows == progress) spun(ReofferSpin(tail - head), now) else reofferedAt = progress
            },
            { code ->
                abortCode = code
                endWith(End.WeReset(code), now, LanePhase.Aborted)
            },
        )
        if (phase == LanePhase.Open) bothFinished(now)
    }

    /** The machine broke the Spin rule: end the lane with a violation naming it, and reset the link. */
    private fun spun(
        rule: Spin,
        now: Nanos,
    ) = endWith(rule, now, LanePhase.Aborted)

    private fun bothFinished(now: Nanos) {
        if ((input == Input.FinishOffered || input == Input.StoppedPeerDone) && ours == Ours.Finished) {
            endWith(End.PeerFinished, now)
        }
    }

    private fun endWith(
        how: End,
        now: Nanos,
        phase: LanePhase = LanePhase.Ended,
    ) {
        if (this.phase != LanePhase.Open) return
        this.phase = phase
        end = how
        machine.onEnd(how, now)
    }

    /** The link ended on its own with [how] (cancelled, or an end the driver found): ends the machine once. */
    fun linkEnded(
        how: End,
        now: Nanos,
    ) = endWith(how, now)

    // ── reads and writes done ──────────────────────────────────────────────────────────────────────────────────────

    private fun readDone(now: Nanos) {
        reading = Io.Idle
        when (reads.kind) {
            Outcome.Bytes -> {
                val n = reads.count
                if (input == Input.Stopped) {
                    head = tail
                } else {
                    tail += n
                    fresh += n
                    lastReadAt = now.raw
                    driven?.moves?.arrived()
                }
            }
            Outcome.Finished ->
                input =
                    when (input) {
                        Input.Open -> Input.PeerFinished
                        Input.Stopped -> Input.StoppedPeerDone
                        else -> input
                    }
            Outcome.Ended -> endWith(reads.end, now)
        }
    }

    private fun writeDone(now: Nanos) {
        val was = writing
        writing = Io.Idle
        when (writes.kind) {
            Outcome.Ended -> {
                endWith(writes.end, now)
                return
            }
            else -> Unit
        }
        if (was == Io.Finishing) {
            ours = Ours.Finished
            bothFinished(now)
        } else {
            inFlight.clear()
            // The staging just written is empty now. With nothing waiting to go out, one is kept (it is reused by the next
            // message with no allocation) and the other given back; the second is taken again only when a flush overlaps a write.
            if (!fill.pending() && batch.isEmpty()) {
                if (!fill.isHeld) {
                    val kept = spare
                    spare = fill
                    fill = kept
                }
                spare.free()
            }
            freeAll(flightViews)
            linkedInFlight = 0
            flightHandles.closeAll()
            flight.reset()
        }
    }

    // ── receive chunks ─────────────────────────────────────────────────────────────────────────────────────────────

    private fun acquire(): ReceiveChunk? = pool.acquire({ it }, { null }, { null })

    /** A one-off chunk of [size] bytes, freed when its last holder lets go. */
    private fun oversize(size: Int): ReceiveChunk {
        val once = ReceiveChunkPool(size, 1, memory)
        val chunk = once.acquire({ it }, { throw IllegalStateException() }, { throw IllegalStateException() })
        once.close()
        return chunk
    }

    /** Takes [chunk] (from the pool) as the current one, empty. */
    private fun adopt(chunk: ReceiveChunk) {
        rx = chunk
        setViews(chunk, pooled = true)
        head = 0
        tail = 0
    }

    /** Moves the unread bytes of [from] to the front of [to] and lets go of [from]. */
    private fun relocate(
        from: ReceiveChunk,
        to: ReceiveChunk,
        pooled: Boolean,
    ) {
        val unread = tail - head
        rxView.setLimit(tail)
        rxView.position(head)
        val target = to.buffer
        target.position(0)
        target.setLimit(target.capacity)
        target.write(rxView)
        rx = to
        setViews(to, pooled)
        head = 0
        tail = unread
        from.release()
    }

    /** Points the lane's and the reader's views at [chunk]; a pooled chunk's views are made once and reused. */
    private fun setViews(
        chunk: ReceiveChunk,
        pooled: Boolean,
    ) {
        freeLooseViews()
        val i = chunk.index
        if (pooled) roomForView(i)
        if (pooled && viewOwners[i] === chunk) {
            rxView = laneViews[i]!!
            rxReadView = readViews[i]!!
            return
        }
        rxView = wholeView(chunk.buffer)
        rxReadView = wholeView(chunk.buffer)
        viewsLoose = !pooled
        if (pooled) {
            // Views of another chunk of this index (none today: the pool makes one chunk for each) go back before they are lost.
            laneViews[i]?.freeNativeMemory()
            readViews[i]?.freeNativeMemory()
            laneViews[i] = rxView
            readViews[i] = rxReadView
            viewOwners[i] = chunk
        }
    }

    /** The views of a chunk that is not the pool's (one-off) are made for it alone: they go back when the lane moves off it. */
    private fun freeLooseViews() {
        if (!viewsLoose) return
        viewsLoose = false
        rxView.freeNativeMemory()
        rxReadView.freeNativeMemory()
    }

    // An index loop: this runs once a write, and an iterator is an allocation each time.
    private fun freeAll(views: ArrayList<ReadBuffer>) {
        if (views.isEmpty()) return
        for (i in views.indices) views[i].freeIfNeeded()
        views.clear()
    }

    /** What a staging buffer holds: nothing until something is written, then the memory taken from the factory. */
    private sealed interface StagingMemory {
        data object Nothing : StagingMemory

        class Taken(
            val buffer: PlatformBuffer,
        ) : StagingMemory
    }

    /** A staging buffer and the segments of it already cut into a batch. */
    private class Staging(
        private val memory: ChunkMemory,
        private val size: Int,
    ) {
        private var held: StagingMemory = StagingMemory.Nothing
        private val views = ArrayList<PlatformBuffer>()
        private var used = 0

        /** Where the bytes not yet cut into a batch start. */
        private var cutAt = 0

        /** The memory, taken from the factory when first written to and given back by [free]. */
        val buffer: PlatformBuffer
            get() =
                when (val now = held) {
                    is StagingMemory.Taken -> now.buffer
                    StagingMemory.Nothing -> memory.allocate(size).also { held = StagingMemory.Taken(it) }
                }

        val isHeld: Boolean get() = held is StagingMemory.Taken

        /** Where the next byte is written; nothing is taken for asking. */
        fun position(): Int =
            when (val now = held) {
                is StagingMemory.Taken -> now.buffer.position()
                StagingMemory.Nothing -> 0
            }

        fun pending(): Boolean = position() > cutAt

        /** How many bytes fit: all of it while nothing is taken yet, so asking takes nothing. */
        fun room(): Int =
            when (val now = held) {
                is StagingMemory.Taken -> now.buffer.remaining()
                StagingMemory.Nothing -> size
            }

        /** Adds the bytes written since the last cut to [batch] as one segment. */
        fun cutInto(batch: MutableList<ReadBuffer>) {
            val end = position()
            if (end == cutAt) return
            val whole = buffer
            if (used == views.size) views.add(wholeView(whole))
            val view = views[used++]
            view.setLimit(end)
            view.position(cutAt)
            batch.add(view)
            cutAt = end
        }

        /** Gives back the share of the buffer's run each view holds, and the memory with them. */
        fun free() {
            // An index loop: this runs when the lane goes idle, and an iterator is an allocation each time.
            for (i in views.indices) views[i].freeNativeMemory()
            views.clear()
            used = 0
            cutAt = 0
            when (val now = held) {
                is StagingMemory.Taken -> memory.free(now.buffer)
                StagingMemory.Nothing -> Unit
            }
            held = StagingMemory.Nothing
        }

        fun reset() {
            used = 0
            cutAt = 0
            when (val now = held) {
                is StagingMemory.Taken -> {
                    now.buffer.position(0)
                    now.buffer.setLimit(now.buffer.capacity)
                }
                StagingMemory.Nothing -> Unit
            }
        }
    }

    /** What a read reported. Written by the reading coroutine, read by the lane after [READ] is posted. */
    class ReadResult : LinkReads {
        var kind: Outcome = Outcome.Bytes
        var count = 0
        lateinit var end: End

        override fun bytes(count: Int) {
            this.count = count
            kind = Outcome.Bytes
        }

        override fun finished() {
            kind = Outcome.Finished
        }

        override fun ended(end: End) {
            this.end = end
            kind = Outcome.Ended
        }
    }

    /** What a write reported. Written by the writing coroutine, read by the lane after [WRITTEN] is posted. */
    class WriteResult : LinkWrites {
        var kind: Outcome = Outcome.Bytes
        lateinit var end: End

        val isEnded: Boolean get() = kind == Outcome.Ended

        override fun written() {
            kind = Outcome.Bytes
        }

        override fun ended(end: End) {
            this.end = end
            kind = Outcome.Ended
        }
    }

    enum class Outcome { Bytes, Finished, Ended }

    enum class Grant { Go, Starved, No }

    private enum class Holding { Offering, Held, Released, Parked }

    /** The peer's direction: open; finished with the mark not yet offered; offered; stopped by us; stopped and finished. */
    private enum class Input { Open, PeerFinished, FinishOffered, Stopped, StoppedPeerDone }

    private enum class Ours { Open, FinishOwed, Finishing, Finished }

    private enum class Io { Idle, Busy, Finishing }
}

/** Where a lane is: open, ended by the link or the machine, or aborted by the machine (the link is reset). */
internal enum class LanePhase { Open, Ended, Aborted }

private const val MAX_ROUNDS = 10_000

private const val NO_REOFFER = -1L

/** A view over all of [buffer], sharing its memory. */
internal fun wholeView(buffer: PlatformBuffer): PlatformBuffer {
    val position = buffer.position()
    val limit = buffer.limit()
    buffer.position(0)
    buffer.setLimit(buffer.capacity)
    val view = buffer.slice()
    buffer.setLimit(limit)
    buffer.position(position)
    return view
}

/** Raw [ByteSegments] handles the lane owns until their write is done. Grows to the most linked in one write; never shrinks. */
@OptIn(InternalBufferApi::class)
private class Handles {
    private var handles = LongArray(4)

    /** The one buffer each handle is a run of; none for one of several runs, which nobody lends. As long as [handles] from the first on. */
    private var buffers = NoBuffers
    private var count = 0

    fun add(
        handle: Long,
        buffer: ReadBuffer,
    ) {
        if (count == handles.size) handles = handles.copyOf(count * 2)
        if (count == buffers.size) buffers = Array(handles.size) { if (it < count) buffers[it] else ReadBuffer.EMPTY_BUFFER }
        buffers[count] = buffer
        handles[count++] = handle
    }

    fun has(lent: ReadBuffer): Boolean {
        for (i in 0 until count) if (buffers[i].isThe(lent)) return true
        return false
    }

    /** Closes what is a run of [lent]. */
    fun close(lent: ReadBuffer) {
        var kept = 0
        for (i in 0 until count) {
            if (buffers[i].isThe(lent)) {
                byteSegmentsOf(handles[i]).close()
            } else {
                handles[kept] = handles[i]
                buffers[kept++] = buffers[i]
            }
        }
        buffers.fill(ReadBuffer.EMPTY_BUFFER, kept, count)
        count = kept
    }

    fun closeAll() {
        for (i in 0 until count) byteSegmentsOf(handles[i]).close()
        buffers.fill(ReadBuffer.EMPTY_BUFFER, 0, count)
        count = 0
    }

    private companion object {
        val NoBuffers = emptyArray<ReadBuffer>()
    }
}

/** A read was granted for a lazy link with no chunk to lend: the lane checks the pool first, so this is its own bug. */
internal class ReadGrantedWithNoChunk : IllegalStateException()

/** A read asked its room for its buffer twice: the room is for one take a read. */
internal class ReadTookTwice : IllegalStateException()
