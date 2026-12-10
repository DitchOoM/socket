package com.ditchoom.quic.quiche.allocation

import android.os.Debug
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertTrue

/** What [countOnArt] counted, per operation. */
internal class ArtCount(
    /** Bytes the caller's thread allocated: exact, this caller's share. */
    val caller: Spread,
    /** Bytes the whole process allocated: the caller, a client's loop, an in-process server and anything else running. */
    val process: Spread,
    /** Time per operation, from rounds run with the counter off. */
    val nanos: Spread,
    val rounds: Int,
)

/**
 * ART's allocation counter: `Debug.startAllocCounting` switches every thread to the instrumented allocation entry points,
 * which add each object's size to its thread's count and to the process's. A round is counted twice at once: on the
 * caller's thread and in the whole process. Counting slows every allocation, so the time per operation comes from rounds
 * run with it off, interleaved with the counted ones. Native (malloc) memory is not counted. [rig] runs on a thread of
 * its own whose hand-offs and waits allocate nothing, so what is counted on it is the rig's.
 */
internal suspend fun countOnArt(rig: Rig): ArtCount {
    assertCounterCounts()
    val caller = CallerThread("alloc-gate-caller")
    try {
        return withContext(caller) { measure(rig) }
    } finally {
        caller.close()
    }
}

@Suppress("DEPRECATION")
private suspend fun measure(rig: Rig): ArtCount {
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
    return ArtCount(Spread.of(callerBytes, rig.ops), Spread.of(processBytes, rig.ops), Spread.of(nanos, rig.ops), ROUNDS)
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

/**
 * A caller's thread that takes its tasks from a bounded array queue and parks by [LockSupport] when idle, so neither a
 * hand-off nor a wait allocates on it.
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

private const val WARM_ROUNDS = 3
private const val ROUNDS = 8
private const val KNOWN = 1024
