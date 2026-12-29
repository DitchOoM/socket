@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Begins
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.loop.Published
import com.ditchoom.io.startOwed
import com.ditchoom.io.within
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.conn.Qlog
import com.ditchoom.quic.quiche.core.conn.isGathered
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.MemoryNotAddressable
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.quic.quiche.syncQlogFiles
import com.ditchoom.quic.trace.RecordingWrites
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the process records off its connections' threads: one queue for each [RecordingWrites.Gathered] there is by value, however many
 * captures say it, and the qlogs quiche writes on a thread of its own. The end of the process hands on first what there is
 * ([ProcessEndHook]).
 */
@Published
internal object LiveTraces {
    /** The queues that hold memory. */
    val queues = MutableStateFlow<List<Live>>(emptyList())
    private val qlogs = AtomicInt(0)
    private val qlogFiles = SharedSync { syncQlogFiles() }
    private val end = ProcessEndHook { handOnAll(clocks = Clocks.System) }
    private val watched = AtomicBoolean(false)

    /** [queue] is where [writes] gathers, on [clocks]: a connection on a virtual clock never waits for one on the system's. */
    class Live(
        val writes: RecordingWrites.Gathered,
        val clocks: Clocks,
        val queue: TraceDeliveryQueue,
    )

    /** A part in the memory of [writes]: the one there is, or one made now. */
    fun partIn(
        writes: RecordingWrites.Gathered,
        clocks: Clocks,
    ): TraceMemory.Made<TraceMemory> {
        while (true) {
            val now = queues.value
            for (live in now) {
                if (live.writes != writes || live.clocks !== clocks) continue
                if (live.queue.hold()) return TraceMemory.Made.Ok(TraceMemory.Part(live))
            }
            val bytes =
                when (val made = writes.bufferFactory.nativeBytes(writes.memory.toIntOrThrow())) {
                    is MadeMemory.Made -> made.bytes
                    is MadeMemory.Failed -> return TraceMemory.Made.Refused(QuicRefusal.CaptureMemory(writes.memory, whyNot(made.failure)))
                }
            val mine = Live(writes, clocks, TraceDeliveryQueue(Dispatchers.IO, clocks, bytes, calls = sinkCalls, over = ::ended))
            if (queues.compareAndSet(now, now + mine)) {
                watchTheEnd()
                return TraceMemory.Made.Ok(TraceMemory.Part(mine))
            }
            bytes.free()
        }
    }

    private fun whyNot(failure: Throwable): QuicRefusal.CaptureMemory.Why =
        when (failure) {
            is MemoryNotAddressable -> QuicRefusal.CaptureMemory.Why.NotNative
            else -> QuicRefusal.CaptureMemory.Why.FactoryThrew(failure)
        }

    private fun ended(queue: TraceDeliveryQueue) {
        queues.update { live -> live.filter { it.queue !== queue } }
    }

    /** Suspends until the memory of [writes] went back to its factory. */
    suspend fun memoryBack(writes: RecordingWrites.Gathered) {
        queues.first { all -> all.none { it.writes == writes } }
    }

    /** quiche writes a connection's qlog on its own thread, until [qlogEnded]. */
    fun qlogStarted() {
        qlogs.addAndFetch(1).let { }
        watchTheEnd()
    }

    fun qlogEnded() {
        qlogs.addAndFetch(-1).let { }
    }

    /** Begins [handOn] beside the caller; [freed] is completed however it ends. Never throws. */
    fun startHandingOn(
        capture: TraceCapture,
        qlog: Qlog,
        freed: Freed,
    ) {
        recordingEnds.startOwed(begins = Begins.Always, work = { handOn(capture, qlog, clocks = Clocks.System) }) { freed.complete() }
    }

    /**
     * What the ended connection of [capture] and [qlog] recorded is in its sink and in its file, [files], or [RecorderSink.FLUSH_BOUND]
     * passed: one limit for both.
     */
    suspend fun handOn(
        capture: TraceCapture,
        qlog: Qlog,
        files: SharedSync = qlogFiles,
        clocks: Clocks,
    ) {
        val limit =
            when (capture) {
                TraceCapture.Off -> clocks
                is TraceCapture.On -> capture.memory.clocksOr(clocks)
            }
        try {
            limit.monotonic.within(RecorderSink.FLUSH_BOUND, elapsed = {}) {
                coroutineScope {
                    if (capture is TraceCapture.On) launch { capture.recorder.flush() }
                    if (qlog.isGathered()) files.sync()
                }
            }
        } finally {
            if (qlog.isGathered()) qlogEnded()
        }
    }

    /** Everything recorded so far by anyone is handed on, or [LAST_WAIT] passed: one wait for all, however many there are. */
    suspend fun handOnAll(clocks: Clocks) {
        if (!recording()) return
        clocks.monotonic.within(LAST_WAIT, elapsed = {}) {
            coroutineScope {
                for (live in queues.value) launch { live.queue.drained() }
                if (qlogs.load() > 0) qlogFiles.sync()
            }
        }
    }

    private fun recording(): Boolean = queues.value.isNotEmpty() || qlogs.load() > 0

    /** The hook is set with the first recording and stays: a process has one place for it, and whoever takes its own out may take another's. */
    private fun watchTheEnd() {
        if (!watched.exchange(true)) end.set()
    }

    /** What the end of a process waits, in all. */
    val LAST_WAIT: Duration = 2.seconds
}

/**
 * Where the application's sinks are called: on 64 threads of the process at most, whatever the number of connections, captures and sinks, for a
 * peer must not decide how many there are. While 64 sinks are stuck the others are not called: they lose their oldest events once the room is
 * taken and are told, a close waits its limit, and the connections go on.
 *
 * On the JVM and Android these are threads beside the 64 of `Dispatchers.IO`. On Kotlin/Native every view takes from one pool of 2,048 for the
 * process: an application that takes all of them for itself leaves none for this one, nor for any other here.
 */
private val sinkCalls = CallTurns(64, Begins.Always, TRACE_THREAD)

/** The process's callers of a close that have no dispatcher of their own. */
internal val closeCallers = CloseCallers(64)

/**
 * Where the ends of recordings are waited for. A view of its own, whose threads are no other's: no code of the application runs here and nothing
 * blocks, so a limit starts and passes though sinks, factories and the application hold every thread of `Dispatchers.IO`.
 */
internal val recordingEnds = scopeOfItsOwn("quic-core/recording-end")

/** One coroutine at a time, on a thread that nothing else runs on. */
private fun scopeOfItsOwn(name: String) = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob() + CoroutineName(name))

/** [work], which calls the application's code when its turn comes, and then [end]; or [neverCame] alone: [place] was cancelled first. */
internal class Turn(
    val work: suspend () -> Unit,
    val end: () -> Unit,
    val neverCame: () -> Unit = end,
) {
    val place = Job()
}

/**
 * Calls of the application's code, [most] at once and the others in their order. One that waits needs no thread, so none can be refused to it: it
 * is woken by the call that ends, which starts it, and whoever cancels it tells it so.
 */
internal class CallTurns(
    most: Int,
    private val begins: Begins,
    name: String,
    calls: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(most),
) {
    private val calling = CoroutineScope(calls + SupervisorJob() + CoroutineName(name))
    private val waiting = CoroutineScope(Dispatchers.Unconfined + SupervisorJob() + CoroutineName(name))

    /** The turns nobody has. One that comes to a call as it is cancelled goes to the next. */
    private val free: Channel<Unit> = Channel(most) { giveBack() }

    init {
        repeat(most) { giveBack() }
    }

    private fun giveBack() {
        free.trySend(Unit)
    }

    /** Starts [call] in its turn, at once where one is free. Never throws. */
    fun start(call: Turn) {
        if (free.tryReceive().isSuccess) return begin(call)
        waiting.startOwed(call.place, Begins.WhileActive, work = {
            free.receive()
            begin(call)
        }) { how -> if (how !is WorkEnd.Returned) call.neverCame() }
    }

    private fun begin(call: Turn) {
        calling.startOwed(begins = begins, work = { call.work() }) { how ->
            if (how is WorkEnd.NeverRan) call.neverCame() else call.end()
            giveBack()
        }
    }
}

/**
 * [blocking], which blocks its thread, for any number of callers at once: one runs at a time, off the callers' threads, and serves everyone
 * who asked before it began.
 */
internal class SharedSync(
    private val blocking: () -> Unit,
) {
    private val asked = AtomicLong(0)
    private val served = MutableStateFlow(0L)
    private val running = AtomicBoolean(false)

    /** One thread of its own at most, as one runs at a time. */
    private val scope = scopeOfItsOwn("quic-core/qlog-sync")

    /** Suspends until a [sync] that began after this call is over. */
    suspend fun sync() {
        val mine = asked.addAndFetch(1)
        start()
        served.first { it >= mine }
    }

    private fun start() {
        if (!running.compareAndSet(expectedValue = false, newValue = true)) return
        scope.startOwed(
            begins = Begins.Always,
            work = {
                val upTo = asked.load()
                try {
                    blocking()
                } finally {
                    served.value = upTo
                }
            },
        ) {
            running.store(false)
            if (asked.load() > served.value) start()
        }
    }
}
