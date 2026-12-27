@file:OptIn(ExperimentalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.benchmark.app

import android.os.ParcelFileDescriptor
import android.os.Process
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.file.AppendScope
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.ReadScope
import com.ditchoom.file.System
import com.ditchoom.file.append
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import dalvik.annotation.optimization.FastNative
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.CoroutineContext

/** The calls of `filenow.c`, there when `file-compare.sh` built it. */
internal object FileNow {
    val isThere: Boolean = runCatching { java.lang.System.loadLibrary("filenow") }.isSuccess

    @JvmStatic external fun read(
        fd: Int,
        into: Long,
        count: Int,
        at: Long,
    ): Int

    @JvmStatic @FastNative
    external fun readFast(
        fd: Int,
        into: Long,
        count: Int,
        at: Long,
    ): Int

    @JvmStatic external fun write(
        fd: Int,
        from: Long,
        count: Int,
        at: Long,
    ): Int

    @JvmStatic external fun addressOf(buffer: ByteBuffer): Long

    @JvmStatic external fun cpu(): Int

    @JvmStatic external fun evict(
        fd: Int,
        at: Long,
        count: Long,
    ): Int
}

/** One way to do an operation: [once] does it, whatever thread it needs. */
private class Way(
    val name: String,
    val once: suspend (Int) -> Unit,
)

internal class FileWays(
    private val dir: File,
    private val shared: File,
    private val plan: Plan,
) {
    private val fixed8 = pool(8, "eight").asCoroutineDispatcher()
    private val fixed1 = pool(1, "one").asCoroutineDispatcher()
    private val urgent1 = pool(1, "urgent", Process.THREAD_PRIORITY_URGENT_DISPLAY).asCoroutineDispatcher()
    private val limitedIo = Dispatchers.IO.limitedParallelism(8)
    private val fork =
        ForkJoinPool(
            8,
            { ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(it) },
            null,
            true,
        ).asCoroutineDispatcher()
    private val awake50 = Awake(50_000)
    private val awake200 = Awake(200_000)

    suspend fun run(say: (String) -> Unit) =
        when (plan.kind) {
            "first" -> first(say)
            "sizes" -> sizes(say)
            "busy" -> {
                val over = java.util.concurrent.CountDownLatch(1)
                val held = CoroutineScope(SupervisorJob())
                repeat(64) { held.launch(Dispatchers.IO) { over.await() } }
                try {
                    ways(say)
                } finally {
                    over.countDown()
                }
            }
            else -> ways(say)
        }

    /** One open, read and close, the first of the process, and nine more. */
    private suspend fun first(say: (String) -> Unit) {
        val file = File(dir, "first.bin").apply { writeBytes(ByteArray(PAGE)) }
        val buffer = BufferFactory.Default.allocate(PAGE.bytes)
        val times =
            List(10) {
                val start = java.lang.System.nanoTime()
                buffer.resetForWrite()
                FileSystem.System.read(path(file)) { read(FilePosition.Start, buffer) }.fold({ check(it.count == PAGE) }, { error("$it") })
                java.lang.System.nanoTime() - start
            }
        say("ONCE ${times.joinToString(" ")}")
    }

    /** Reads of a cached file in several sizes, on the caller's thread and through the library. */
    private suspend fun sizes(say: (String) -> Unit) {
        val file = File(dir, "sizes.bin").apply { writeBytes(ByteArray(FILE_BYTES * 4)) }
        probe(say)
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()
        FileSystem.System
            .read(path(file)) {
                for (size in listOf(4, 16, 64, 128, 256, 1024)) {
                    val count = size * 1024
                    val bytes = ByteBuffer.allocateDirect(count)
                    val into = FileNow.addressOf(bytes)
                    val buffer = BufferFactory.Default.allocate(count.bytes)

                    fun at(op: Int) = (op % (FILE_BYTES * 4 / count)).toLong() * count
                    val ways =
                        listOf(
                            Way("nowait$size") { check(FileNow.read(fd, into, count, at(it)) == count) },
                            Way("ours$size") { op ->
                                buffer.resetForWrite()
                                read(FilePosition.endOf(at(op).bytes), buffer).fold({ check(it.count == count) }, { error("$it") })
                            },
                        )
                    measure(ways, "size", say)
                    buffer.freeIfNeeded()
                }
                Outcome.Ok
            }.fold({ }, { error("$it") })
    }

    private suspend fun ways(say: (String) -> Unit) {
        val file = File(dir, "read.bin").apply { writeBytes(ByteArray(FILE_BYTES)) }
        val log = File(dir, "append.log")
        val fs = FileSystem.System
        file.readBytes()
        if (FileNow.isThere) probe(say)
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            FileChannel.open(log.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { out ->
                val done =
                    fs.read(path(file)) {
                        val source = this
                        fs.append(path(File(dir, "ours.log"))) {
                            if (plan.kind != "append") measure(reads(channel, file, source), "read4k", say)
                            measure(appends(out, this), "append300", say)
                            Outcome.Ok
                        }
                    }
                done.fold({ }, { error("$it") })
            }
        }
    }

    private suspend fun measure(
        ways: List<Way>,
        kind: String,
        say: (String) -> Unit,
    ) {
        val chosen = ways.filter { plan.only.isEmpty() || it.name in plan.only.split(',') }
        // A round first that nobody counts but for how it began: the code is as it was installed then.
        for (way in chosen) {
            val first =
                List(plan.ops) {
                    val start = java.lang.System.nanoTime()
                    way.once(it)
                    java.lang.System.nanoTime() - start
                }
            say("FIRST $kind ${way.name} first=${first[0]} medianOfTwenty=${first.take(20).sorted()[10]}")
        }
        toLane.clear()
        there.clear()
        back.clear()
        val times = LongArray(plan.ops)
        for (round in 0 until plan.rounds) {
            for (i in chosen.indices) {
                val way = chosen[(i + round) % chosen.size]
                for (op in 0 until plan.ops) {
                    if (plan.pause > 0) delay(plan.pause)
                    val start = java.lang.System.nanoTime()
                    way.once(op)
                    times[op] = java.lang.System.nanoTime() - start
                }
                times.sort()
                say("ROW $kind ${way.name} $round ${times[plan.ops / 2]} ${times[plan.ops * 9 / 10]} ${times[plan.ops * 99 / 100]}")
                if (toLane.isNotEmpty()) {
                    say("PARTS $kind ${way.name} to=${median(toLane)} there=${median(there)} back=${median(back)}")
                    toLane.clear()
                    there.clear()
                    back.clear()
                }
            }
        }
    }

    // The way to a lane like the library's and back, in its three parts.
    private val toLane = ArrayList<Long>()
    private val there = ArrayList<Long>()
    private val back = ArrayList<Long>()

    private fun median(of: ArrayList<Long>): Long = if (of.isEmpty()) -1 else of.sorted()[of.size / 2]

    private suspend inline fun parts(
        lane: CoroutineDispatcher,
        crossinline op: () -> Unit,
    ) {
        var began = 0L
        var ended = 0L
        val asked = java.lang.System.nanoTime()
        withContext(lane) {
            began = java.lang.System.nanoTime()
            op()
            ended = java.lang.System.nanoTime()
        }
        val resumed = java.lang.System.nanoTime()
        toLane += began - asked
        there += ended - began
        back += resumed - ended
    }

    private fun reads(
        channel: FileChannel,
        file: File,
        source: ReadScope,
    ): List<Way> {
        val bytes = ByteBuffer.allocateDirect(PAGE)
        val buffer = BufferFactory.Default.allocate(PAGE.bytes)

        fun at(op: Int): Long = (op % (FILE_BYTES / PAGE)).toLong() * PAGE

        fun plain(op: Int) {
            bytes.clear()
            check(channel.read(bytes, at(op)) == PAGE)
        }
        val ways =
            mutableListOf(
                Way("channel") { plain(it) },
                Way("io") { op -> withContext(Dispatchers.IO) { plain(op) } },
                Way("ours") { op ->
                    buffer.resetForWrite()
                    source.read(FilePosition.endOf(at(op).bytes), buffer).fold({ check(it.count == PAGE) }, { error("$it") })
                },
                Way("oursLent") { op ->
                    source.read(FilePosition.endOf(at(op).bytes), PAGE.bytes) { skip() }.fold({ }, { error("$it") })
                },
                Way("hop8") { withContext(fixed8) { } },
                Way("lane8") { op -> parts(fixed8) { plain(op) } },
                Way("lane1") { op -> parts(fixed1) { plain(op) } },
                Way("urgent1") { op -> withContext(urgent1) { plain(op) } },
                Way("limitedIo") { op -> parts(limitedIo) { plain(op) } },
                Way("fork") { op -> parts(fork) { plain(op) } },
                Way("awake50") { op -> withContext(awake50) { plain(op) } },
                // Sixteen reads for one way there and back: the time is that of all sixteen.
                Way("sixteen") { op -> withContext(fixed8) { for (i in 0 until 16) plain(op + i) } },
                Way("awake200") { op -> withContext(awake200) { plain(op) } },
            )
        if (FileNow.isThere) {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()
            val into = FileNow.addressOf(bytes)
            ways += Way("nowait") { check(FileNow.read(fd, into, PAGE, at(it)) == PAGE) }
            ways += Way("nowaitFast") { check(FileNow.readFast(fd, into, PAGE, at(it)) == PAGE) }
        }
        return ways
    }

    private fun appends(
        out: FileChannel,
        ours: AppendScope,
    ): List<Way> {
        val bytes = ByteBuffer.allocateDirect(RECORD)
        val record = BufferFactory.Default.allocate(RECORD.bytes)
        repeat(RECORD) { record.writeByte(7) }
        record.resetForRead()

        fun plain() {
            bytes.clear()
            check(out.write(bytes) == RECORD)
        }
        return listOf(
            Way("channel") { plain() },
            Way("io") { withContext(Dispatchers.IO) { plain() } },
            Way("ours") {
                record.position(0)
                ours.append(record).fold({ }, { error("$it") })
            },
            Way("lane8") { parts(fixed8) { plain() } },
            Way("lane1") { parts(fixed1) { plain() } },
            Way("urgent1") { withContext(urgent1) { plain() } },
            Way("limitedIo") { parts(limitedIo) { plain() } },
            Way("fork") { parts(fork) { plain() } },
            Way("awake50") { withContext(awake50) { plain() } },
            Way("awake200") { withContext(awake200) { plain() } },
        )
    }

    /** What the kernel, the volume and the filter an app runs under say to a call that does not wait. */
    private fun probe(say: (String) -> Unit) {
        for ((where, folder) in listOf("own" to dir, "shared" to shared)) {
            val file = File(folder, "probe.bin").apply { writeBytes(ByteArray(PAGE * 4)) }
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).detachFd()
            val bytes = ByteBuffer.allocateDirect(PAGE)
            val address = FileNow.addressOf(bytes)
            say(
                "PROBE $where cachedRead=${FileNow.read(fd, address, PAGE, 0)} pastEnd=${FileNow.read(fd, address, PAGE, 1L shl 30)} " +
                    "write=${FileNow.write(fd, address, PAGE, 0)} extend=${FileNow.write(fd, address, PAGE, 4L * PAGE)}",
            )
            // Half of 512 KiB in memory: what a read of all of it says.
            val half = File(folder, "half.bin").apply { writeBytes(ByteArray(512 * 1024)) }
            val halfFd = ParcelFileDescriptor.open(half, ParcelFileDescriptor.MODE_READ_WRITE).detachFd()
            val large = ByteBuffer.allocateDirect(512 * 1024)
            val evicted = FileNow.evict(halfFd, 256L * 1024, 256L * 1024)
            val into = FileNow.addressOf(large)
            say(
                "PROBE $where half: evict=$evicted all=${FileNow.read(halfFd, into, 512 * 1024, 0)} " +
                    "rest=${FileNow.read(halfFd, into, PAGE, 384L * 1024)} again=${FileNow.read(halfFd, into, PAGE, 384L * 1024)}",
            )
            ParcelFileDescriptor.adoptFd(halfFd).close()
            ParcelFileDescriptor.adoptFd(fd).close()
        }
    }

    private fun path(file: File): FilePath = FilePath.of(file.path).fold({ it }, { error("$it") })

    private companion object {
        const val PAGE = 4096
        const val RECORD = 300
        const val FILE_BYTES = 1024 * 1024
    }
}

/** A pool as the library's lane has it: [threads] threads that take turns, a bounded queue. */
private fun pool(
    threads: Int,
    name: String,
    priority: Int = Process.THREAD_PRIORITY_DEFAULT,
): ThreadPoolExecutor {
    val factory =
        ThreadFactory { work ->
            Thread({
                if (priority != Process.THREAD_PRIORITY_DEFAULT) Process.setThreadPriority(priority)
                work.run()
            }, name).apply { isDaemon = true }
        }
    return ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, ArrayBlockingQueue(256), factory)
}

/** One thread that looks for more work for [nanos] after its last before it sleeps. */
private class Awake(
    private val nanos: Long,
) : CoroutineDispatcher() {
    private val queue = ConcurrentLinkedQueue<Runnable>()

    @Volatile private var isAsleep = false
    private val worker = Thread(::work, "awake").apply { isDaemon = true }.also { it.start() }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queue.add(block)
        if (isAsleep) LockSupport.unpark(worker)
    }

    private fun work() {
        while (true) {
            var until = java.lang.System.nanoTime() + nanos
            while (java.lang.System.nanoTime() < until) {
                val next = queue.poll() ?: continue
                next.run()
                until = java.lang.System.nanoTime() + nanos
            }
            isAsleep = true
            if (queue.isEmpty()) LockSupport.park()
            isAsleep = false
        }
    }
}
