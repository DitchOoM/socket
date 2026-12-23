package com.ditchoom.benchmark.file

/** One way to do a row's operations. */
internal interface Contender {
    val name: String

    fun does(shape: Shape): Boolean = !shape.isSocket

    /** Runs all of [shape]'s operations on the files in [dir] and adds how long each took to [times]. */
    suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    )
}

/** How long each operation of a row took. One thread adds at a time. */
internal class Times(
    ops: Int,
) {
    private val all = LongArray(ops)
    private var count = 0

    fun add(ns: Long) {
        all[count++] = ns
    }

    /** Takes over the first [ops] of what [of] answers. */
    inline fun addAll(
        ops: Int,
        of: (Int) -> Long,
    ) {
        for (i in 0 until ops) add(of(i))
    }

    fun at(share: Double): Long {
        all.sort(0, count)
        return all[minOf((count * share).toInt(), count - 1)]
    }
}

/** What the harness needs of a platform. */
internal interface Machine {
    fun nowNs(): Long

    /** CPU time of this process, user and system, all threads. */
    fun cpuNs(): Long

    /** What [run] allocated on all threads, in [unit]s. */
    suspend fun allocated(run: suspend () -> Unit): Long

    val unit: String

    suspend fun nextLine(): String

    /** Puts the pages of the file at [path] out of the system's cache; answers how many stayed. */
    fun evict(path: String): Long = error("not here")
}

/**
 * Answers the comparison's driver, line by line, until it says `end`:
 * - `list <shape>`: `LIST <contender>...`, the ones that do the shape;
 * - `run <contender> <shape>`: `DONE <wall ns> <cpu ns> <p50 ns> <p99 ns>`;
 * - `count <contender> <shape>`: `COUNT <allocated> <unit>`;
 * - `evict <path>`: `EVICTED <pages left>`.
 */
internal suspend fun serve(
    machine: Machine,
    contenders: List<Contender>,
    dir: String,
) {
    require(contenders.distinctBy { it.name }.size == contenders.size) { "two contenders share a name, and only the first would ever run" }
    println("READY")
    while (true) {
        val line = machine.nextLine()
        val command = line.substringBefore(' ')
        val rest = line.substringAfter(' ', "")
        when (command) {
            "end" -> return
            "evict" -> println("EVICTED ${machine.evict(rest)}")
            "list" -> println((listOf("LIST") + contenders.filter { it.does(Shape.parse(rest)) }.map { it.name }).joinToString(" "))
            "run", "count" -> {
                val contender = contenders.first { it.name == rest.substringBefore(' ') }
                val shape = Shape.parse(rest.substringAfter(' '))
                val times = Times(shape.ops)
                if (command == "count") {
                    println("COUNT ${machine.allocated { contender.run(shape, dir, times) }} ${machine.unit}")
                } else {
                    val cpu = machine.cpuNs()
                    val start = machine.nowNs()
                    contender.run(shape, dir, times)
                    val wall = machine.nowNs() - start
                    println("DONE $wall ${machine.cpuNs() - cpu} ${times.at(0.5)} ${times.at(0.99)}")
                }
            }
            else -> error("not a command: $line")
        }
    }
}
