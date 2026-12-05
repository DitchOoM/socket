package com.ditchoom.socket.quic.core.edge

import android.os.Debug
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertTrue

/**
 * ART's allocation counter: `Debug.startAllocCounting` switches every thread to the instrumented allocation entry points,
 * which add each object's size to its thread's count and to the process's. A round is counted twice at once: on the
 * caller's thread (exact, this caller's share) and in the whole process (the client's loop, the in-process server and
 * anything else running). Counting slows every allocation, so the time per operation comes from rounds run with it off,
 * interleaved with the counted ones. Native (malloc) memory is not counted.
 */
internal fun platformAllocationGate(): AllocationGate = ArtAllocationGate

private object ArtAllocationGate : AllocationGate {
    override suspend fun check(
        gate: CoreGate,
        rig: Rig,
    ) {
        assertCounterCounts()
        val caller = CallerThread("core-alloc-gate-caller")
        try {
            withContext(caller) { measure(gate, rig) }
        } finally {
            caller.close()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun measure(
        gate: CoreGate,
        rig: Rig,
    ) {
        repeat(WARM_ROUNDS) { repeat(rig.ops) { rig.op() } }
        val callerBytes = ArrayList<Long>(ROUNDS)
        val processBytes = ArrayList<Long>(ROUNDS)
        val nanos = ArrayList<Long>(ROUNDS)
        repeat(ROUNDS) {
            var onCaller = 0L
            var inProcess = 0L
            counting {
                repeat(rig.ops) { rig.op() }
                onCaller = Debug.getThreadAllocSize().toLong()
                inProcess = Debug.getGlobalAllocSize().toLong()
            }
            callerBytes += onCaller
            processBytes += inProcess
            val start = System.nanoTime()
            repeat(rig.ops) { rig.op() }
            nanos += System.nanoTime() - start
        }
        val pin = artPinOf(gate)
        val caller = Spread.of(callerBytes, rig.ops)
        val process = Spread.of(processBytes, rig.ops)
        val time = Spread.of(nanos, rig.ops)
        val line =
            "[allocation gate] ${gate.label}: caller $caller B/op (pin ${pin.caller}), process $process B/op " +
                "(pin ${pin.process}), $time ns/op, ${rig.ops} ops x $ROUNDS rounds"
        Log.i(TAG, line)
        println(line)
        assertTrue(caller.min <= pin.caller && process.min <= pin.process, line)
    }

    /** Runs [block] with the counter on and both counts reset; [block] reads them before it ends. */
    @Suppress("DEPRECATION")
    private inline fun counting(block: () -> Unit) {
        Debug.resetThreadAllocCount()
        Debug.resetGlobalAllocSize()
        Debug.startAllocCounting()
        try {
            block()
        } finally {
            Debug.stopAllocCounting()
        }
    }

    /** The counter is first shown to count a known allocation on this thread: a gate of 0 B means nothing otherwise. */
    @Suppress("DEPRECATION")
    private fun assertCounterCounts() {
        var kept: Any = Unit
        var counted = 0L
        counting {
            kept = arrayOfNulls<Any>(KNOWN)
            counted = Debug.getThreadAllocSize().toLong()
        }
        assertTrue(counted >= KNOWN * 4L, "an array of $KNOWN references counted $counted B ($kept)")
    }

    private const val TAG = "AllocationGate"
    private const val WARM_ROUNDS = 3
    private const val ROUNDS = 8
    private const val KNOWN = 1024
}

/**
 * The most an operation may allocate on ART, per operation: the min of the rounds is held to it. Measured on a Pixel 10a
 * (Android 17) and a Realme RMX3933 (Android 16), within 5 % of each other, so both device classes share one pin with
 * a margin above the higher. The process's count adds the client's loop and the in-process server to the caller's.
 */
private class ArtPin(
    val caller: Double,
    val process: Double,
)

private fun artPinOf(gate: CoreGate): ArtPin =
    when (gate) {
        CoreGate.OneStreamEcho -> ArtPin(caller = 860.0, process = 2_100.0)
        CoreGate.DatagramEcho -> ArtPin(caller = 640.0, process = 1_450.0)
        // The lent write's pin, which a send that joins the open chunk stays under; re-pinned when alpha04 measures it.
        CoreGate.ValueSend -> ArtPin(caller = 140.0, process = 170.0)
        // Nothing per copy; the process's pin leaves its idle threads 2 KB a round, below one object per copy.
        CoreGate.IndexedCopy -> ArtPin(caller = 0.0, process = 1.0)
    }

/**
 * A caller's thread that takes its tasks from a bounded array queue and parks by [LockSupport] when idle, so neither a
 * hand-off nor a wait allocates on it: what is counted on it is the caller's API.
 */
private class CallerThread(
    name: String,
) : CoroutineDispatcher() {
    private val queue = ArrayBlockingQueue<Runnable>(QUEUE)
    private val thread =
        Thread({
            val me = Thread.currentThread()
            while (!me.isInterrupted) {
                val task = queue.poll()
                if (task == null) {
                    LockSupport.park(this)
                } else {
                    task.run()
                }
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queue.put(block)
        LockSupport.unpark(thread)
    }

    fun close() = thread.interrupt()

    private companion object {
        const val QUEUE = 64
    }
}
