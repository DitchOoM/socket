package com.ditchoom.io.chunk

import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Value
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a write path counts so a change to it can be judged by numbers, not by reading: how many writes were asked, how
 * many operating-system operations (`writev`, `sendmsg`, `nw_connection_send`, a Node `uncork`) carried them, how many
 * bytes those named and how many were copied on the way. Deterministic counts, never time.
 *
 * Off by default, and then every call is an empty method on a shared object: no allocation, no atomic. [WriteCounting]
 * turns the shared per-engine tallies on; a test or a benchmark may also pass its own [CountingTally] to a writer.
 * Called from whichever thread owns the write queue, so an implementation must be thread safe.
 */
@InternalIoApi
interface WriteTally {
    /** A caller asked to write [buffers] buffers in one call. */
    fun writeCall(buffers: Int)

    /** One operating-system operation named [buffers] buffers of [bytes] bytes in all (it may take fewer). */
    fun osCall(
        buffers: Int,
        bytes: Long,
    )

    /** [bytes] bytes were copied to hand a gather to the platform (a copy the platform's send needs, not one a caller made). */
    fun copied(bytes: Long)

    /** A gather the caller asked as one left as several writes: it passed the platform's vector limit, or the link cannot gather it. */
    fun split()

    /** A write took fewer bytes than the gather asked: the rest went in a further operation. */
    fun shortWrite()

    @InternalIoApi
    object Off : WriteTally {
        override fun writeCall(buffers: Int) = Unit

        override fun osCall(
            buffers: Int,
            bytes: Long,
        ) = Unit

        override fun copied(bytes: Long) = Unit

        override fun split() = Unit

        override fun shortWrite() = Unit
    }
}

/** What a [CountingTally] counted, at one moment. */
@InternalIoApi
@Value
class TallySnapshot(
    val writeCalls: Long,
    /** Buffers the callers handed over, summed over their calls. */
    val buffersWritten: Long,
    val osCalls: Long,
    /** Buffers the operating-system operations named, summed: with [osCalls] it is the vectors per operation. */
    val osBuffers: Long,
    val osBytes: Long,
    val bytesCopied: Long,
    val gathersSplit: Long,
    val shortWrites: Long,
) {
    /** One JSON object, the shape CI collects. */
    fun toJson(): String =
        "{\"writeCalls\":$writeCalls,\"buffersWritten\":$buffersWritten,\"osCalls\":$osCalls,\"osBuffers\":$osBuffers," +
            "\"osBytes\":$osBytes,\"bytesCopied\":$bytesCopied,\"gathersSplit\":$gathersSplit,\"shortWrites\":$shortWrites}"
}

/** A [WriteTally] that counts, with one atomic per count. */
@OptIn(ExperimentalAtomicApi::class)
internal class CountingTally : WriteTally {
    private val calls = AtomicLong(0)
    private val buffers = AtomicLong(0)
    private val ops = AtomicLong(0)
    private val opBuffers = AtomicLong(0)
    private val opBytes = AtomicLong(0)
    private val copies = AtomicLong(0)
    private val splits = AtomicLong(0)
    private val shorts = AtomicLong(0)

    override fun writeCall(buffers: Int) {
        calls.addAndFetch(1).let { }
        this.buffers.addAndFetch(buffers.toLong()).let { }
    }

    override fun osCall(
        buffers: Int,
        bytes: Long,
    ) {
        ops.addAndFetch(1).let { }
        opBuffers.addAndFetch(buffers.toLong()).let { }
        opBytes.addAndFetch(bytes).let { }
    }

    override fun copied(bytes: Long) {
        copies.addAndFetch(bytes).let { }
    }

    override fun split() {
        splits.addAndFetch(1).let { }
    }

    override fun shortWrite() {
        shorts.addAndFetch(1).let { }
    }

    fun snapshot() =
        TallySnapshot(
            calls.load(),
            buffers.load(),
            ops.load(),
            opBuffers.load(),
            opBytes.load(),
            copies.load(),
            splits.load(),
            shorts.load(),
        )
}

/**
 * The shared per-engine tallies CI and the benchmarks collect: off until [enable], then each engine's writers count into
 * the one tally named for it (`jvm-seat`, `linux-uring`, `apple-nw`, `node`). A writer built while off keeps counting
 * nothing, so turn it on before connections are made.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
object WriteCounting {
    private val engines = AtomicReference<List<Pair<String, CountingTally>>>(emptyList())
    private val on = AtomicReference(false)

    fun enable() {
        on.store(true)
    }

    fun disable() {
        on.store(false)
    }

    /** The tally the [engine]'s writers count into: [WriteTally.Off] while counting is off. */
    fun tally(engine: String): WriteTally {
        if (!on.load()) return WriteTally.Off
        while (true) {
            val known = engines.load()
            known.firstOrNull { it.first == engine }?.let { return it.second }
            val made = CountingTally()
            if (engines.compareAndSet(known, known + (engine to made))) return made
        }
    }

    /** What every engine counted so far. */
    fun snapshots(): Map<String, TallySnapshot> = engines.load().associate { (name, tally) -> name to tally.snapshot() }

    /** [snapshots] as one JSON object keyed by engine. */
    fun toJson(): String = snapshots().entries.joinToString(",", "{", "}") { (name, s) -> "\"$name\":${s.toJson()}" }
}
