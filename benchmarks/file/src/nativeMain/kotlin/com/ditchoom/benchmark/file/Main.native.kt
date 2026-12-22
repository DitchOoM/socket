@file:OptIn(ExperimentalForeignApi::class, NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.file.c.fb_cpu
import com.ditchoom.benchmark.file.c.fb_evict
import com.ditchoom.benchmark.file.c.fb_log
import com.ditchoom.benchmark.file.c.fb_now
import com.ditchoom.benchmark.file.c.fb_open
import com.ditchoom.benchmark.file.c.fb_open_log
import com.ditchoom.benchmark.file.c.fb_positioned
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.runBlocking
import platform.posix.close
import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.time.Duration

fun main(args: Array<String>) =
    runBlocking {
        if (args.size > 1) return@runBlocking alone(args[1], args[0])
        serve(
            NativeMachine,
            listOf(CLoop, Ours(NativeMachine), Ours(NativeMachine, Caller.Default)) +
                platformContenders(NativeMachine) +
                listOf(CSocket(InKernel.SendFile), CSocket(InKernel.ThroughMemory), CopySocket(Way.AsItIs), CopySocket(Way.HandedOver)) +
                listOf(64, 256, 1024).flatMap { size -> listOf(0, 1, 3).map { StoreSocket(size shl 10, inFlight = it) } },
            args[0],
        )
    }

/** Runs the measurement [name], one that is no row of the comparison, on the files in [dir]. */
internal expect suspend fun alone(
    name: String,
    dir: String,
)

/** What only this system has. */
internal expect fun platformContenders(machine: Machine): List<Contender>

internal object NativeMachine : Machine {
    override fun nowNs(): Long = fb_now()

    override fun cpuNs(): Long = fb_cpu()

    override val unit = "objects"

    override suspend fun nextLine(): String = readln()

    override fun evict(path: String): Long = fb_evict(path)

    /** The objects the collector's sweep finds after [run] less those it kept before: the collector is held off in between. */
    override suspend fun allocated(run: suspend () -> Unit): Long {
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        try {
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = 2L shl 30
            GC.collect()
            GC.collect()
            val before = last()
            run()
            GC.collect()
            val after = last()
            check(after.epoch == before.epoch + 1) { "a collection of its own cut in" }
            return after.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount } -
                before.sweepStatistics.values.sumOf { it.keptCount }
        } finally {
            GC.minHeapBytes = least
            GC.regularGCInterval = interval
        }
    }

    private fun last(): GCInfo = GC.lastGCInfo ?: error("no collection")
}

/** Opens the files of [shape], runs [block] with their descriptors, the places and room for the times, and closes them. */
internal inline fun withFiles(
    shape: Shape,
    dir: String,
    times: Times,
    block: (fds: CPointer<IntVar>, places: CPointer<LongVar>, took: CPointer<LongVar>) -> Int,
) = memScoped {
    val fds = allocArray<IntVar>(shape.files)
    val took = allocArray<LongVar>(shape.ops)
    val each = shape.ops / shape.files
    val places = allocArray<LongVar>(each) { value = if (shape.isLog) 0 else shape.placeOf(it) }
    for (i in 0 until shape.files) {
        fds[i] = if (shape.isLog) fb_open_log("$dir/log-c") else fb_open("$dir/${fileName(shape.files, i)}")
        check(fds[i] >= 0) { "cannot open the files of $shape" }
    }
    val failed = block(fds, places, took)
    for (i in 0 until shape.files) close(fds[i])
    check(failed == 0) { "$shape: errno $failed" }
    times.addAll(shape.ops) { took[it] }
}

/** The ceiling: the row's system calls in C on this thread, nothing between them. */
internal object CLoop : Contender {
    override val name = "c-loop"

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) = withFiles(shape, dir, times) { fds, places, took ->
        if (shape.isLog) {
            fb_log(fds[0], if (shape.what == What.Gathered) 1 else 0, shape.chunk, shape.group, shape.durability.ordinal, shape.ops, took)
        } else {
            fb_positioned(fds, shape.files, if (shape.what == What.Write) 1 else 0, shape.chunk, shape.ops, places, took)
        }
    }
}

/** The descriptors of the files of [shape], open; the caller closes them. */
internal fun withOpen(
    shape: Shape,
    dir: String,
): IntArray =
    IntArray(shape.files) {
        val fd = if (shape.isLog) fb_open_log("$dir/log-c") else fb_open("$dir/${fileName(shape.files, it)}")
        check(fd >= 0) { "cannot open the files of $shape" }
        fd
    }
