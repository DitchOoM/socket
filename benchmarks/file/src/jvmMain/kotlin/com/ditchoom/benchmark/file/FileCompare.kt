package com.ditchoom.benchmark.file

import com.ditchoom.benchmark.QuietMachine
import com.ditchoom.file.Durability
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * This library's files against the plain system calls, java.nio, Okio, Node's `fs` and Rust's tokio, interleaved, and what an operation
 * costs each: how long it takes (p50 and p99), the process's CPU for each MiB, what it allocates.
 *
 *   ./gradlew :benchmark-file:fileCompare [-PcompareArgs="<dir=…> <minutes=…> <rows=…> busy"]
 *
 * That is all of it: the task builds the contenders this machine can run and the program starts one process for each platform, which
 * lives through all rounds and does one row at a time ([serve]). `dir` is a directory on the drive to measure (the module's build
 * directory when not given); `rows` keeps the rows whose text contains it, with _ for a space. It measures only on a quiet machine ([QuietMachine]) and says
 * at the end which rounds others disturbed; `busy` measures anyway, and what it prints then ends NOT VALID.
 *
 * Every round runs each row with every contender, and the order turns with the round. A cell is the median of the rounds, with the smallest
 * and largest in brackets. A cold row's files are put out of the page cache before each run (no root needed) and a run whose pages did
 * not leave stops the program.
 */
object FileCompare {
    @JvmStatic
    fun main(args: Array<String>) {
        fun arg(name: String) = args.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
        val dir = File(arg("dir") ?: System.getProperty("compare.dir"), "file-compare-${ProcessHandle.current().pid()}")
        val minutes = (arg("minutes") ?: "8").toDouble()
        val rows = rows().filter { arg("rows").orEmpty().replace('_', ' ') in it.toString() }
        require(rows.isNotEmpty()) { "no row has that text" }
        val machine = QuietMachine()
        if ("busy" !in args) machine.requireQuiet()
        dir.mkdirs()
        val children = ArrayList<Child>()
        try {
            fill(dir)
            for ((platform, command) in commands()) children += Child(platform, command + dir.path).also { machine.watch(it.process) }
            compare(children, rows, machine, (minutes * 60e9).toLong())
        } finally {
            try {
                for (child in children) child.close()
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun rows(): List<Shape> {
        val none = Durability.InSystem
        val hot = Cache.Hot
        val cold = Cache.Cold
        return listOf(
            Shape(What.Read, 4 shl 10, 1, hot, none, 8192),
            Shape(What.Read, 64 shl 10, 1, hot, none, 2048),
            Shape(What.Read, 1 shl 20, 1, hot, none, 256),
            Shape(What.Write, 4 shl 10, 1, hot, none, 8192),
            Shape(What.Write, 64 shl 10, 1, hot, none, 1024),
            Shape(What.Write, 1 shl 20, 1, hot, none, 64),
            Shape(What.Read, 4 shl 10, 32, hot, none, 8192),
            Shape(What.Read, 64 shl 10, 32, hot, none, 2048),
            Shape(What.Write, 64 shl 10, 32, hot, none, 1024),
            Shape(What.Each, 300, 1, hot, none, 64),
            Shape(What.Gathered, 300, 1, hot, none, 512),
            Shape(What.Each, 300, 1, hot, Durability.Ordered, 32),
            Shape(What.Gathered, 300, 1, hot, Durability.Ordered, 32),
            Shape(What.Gathered, 300, 1, hot, Durability.OnDisk, 16),
            Shape(What.Lone, 300, 1, hot, none, 4096),
            Shape(What.Lone, 300, 1, hot, Durability.Ordered, 32),
            Shape(What.Lone, 300, 1, hot, Durability.OnDisk, 16),
            Shape(What.ToSocket, 4 shl 10, 1, hot, none, 2048),
            Shape(What.ToSocket, 64 shl 10, 1, hot, none, 1024),
            Shape(What.ToSocket, 1 shl 20, 1, hot, none, 256),
            Shape(What.ToSocket, 32 shl 20, 1, hot, none, 8),
            Shape(What.FromSocket, 64 shl 10, 1, hot, none, 1024),
            Shape(What.FromSocket, 32 shl 20, 1, hot, none, 8),
            Shape(What.Read, 64 shl 10, 1, cold, none, 1024),
            Shape(What.Random, 4 shl 10, 1, cold, none, 1024),
            Shape(What.Read, 64 shl 10, 32, cold, none, 2048),
            Shape(What.Random, 4 shl 10, 32, cold, none, 8192),
        )
    }

    /** The command of each platform the build found, from the `compare.child.<platform>` properties. */
    private fun commands(): Map<String, List<String>> =
        System
            .getProperties()
            .stringPropertyNames()
            .filter { it.startsWith(CHILD) }
            .sorted()
            .associate { it.removePrefix(CHILD) to System.getProperty(it).split('\n') } +
            (
                "jvm" to
                    listOf(
                        ProcessHandle
                            .current()
                            .info()
                            .command()
                            .get(),
                        "--enable-native-access=ALL-UNNAMED",
                        "-cp",
                        System.getProperty("java.class.path"),
                        JvmContenders::class.java.name,
                    )
            )

    private const val CHILD = "compare.child."

    private fun fill(dir: File) {
        for (files in listOf(1, 32)) {
            val content = ByteArray(1 shl 20) { it.toByte() }
            repeat(files) { i ->
                RandomAccessFile(File(dir, fileName(files, i)), "rw").use { file ->
                    repeat((fileBytes(files) shr 20).toInt()) { file.write(content) }
                    file.fd.sync()
                }
            }
        }
    }

    private class Cost(
        val wallNs: Double,
        val cpuNsPerMib: Double,
        val p50Ns: Double,
        val p99Ns: Double,
    )

    private class Entrant(
        val child: Child,
        val name: String,
    ) {
        val costs = ArrayList<Cost>()
        var allocated = ""
    }

    private fun compare(
        children: List<Child>,
        rows: List<Shape>,
        machine: QuietMachine,
        budgetNs: Long,
    ) {
        val entrants = rows.associateWith { row -> children.flatMap { child -> child.contenders(row).map { Entrant(child, it) } } }

        fun measure(
            row: Shape,
            entrant: Entrant,
        ) {
            if (row.cache == Cache.Cold) for (i in 0 until row.files) evict(children, "${children.first().dir}/${fileName(row.files, i)}")
            entrant.costs += entrant.child.run(entrant.name, row)
        }
        // Warm-up: every row with everyone, twice, thrown away; then what one run allocates, which no other program disturbs.
        for ((row, all) in entrants) {
            for (entrant in all) {
                repeat(2) { measure(row, entrant) }
                entrant.costs.clear()
                entrant.allocated = entrant.child.count(entrant.name, row)
            }
        }
        val others = ArrayList<Double>()
        val start = System.nanoTime()
        while (others.size < 3 || System.nanoTime() - start < budgetNs) {
            machine.mark()
            for ((row, all) in entrants) {
                val turn = others.size % all.size
                for (entrant in all.drop(turn) + all.take(turn)) measure(row, entrant)
            }
            others += machine.othersSinceMark()
        }
        report(entrants, others, machine)
    }

    private fun evict(
        children: List<Child>,
        path: String,
    ) {
        val native = children.firstOrNull { it.platform == "native" } ?: error("only the native contenders' process can empty the cache")
        val left = native.ask("evict $path").substringAfter(' ').toLong()
        check(left == 0L) { "$left pages of $path stayed in the cache" }
    }

    private fun report(
        entrants: Map<Shape, List<Entrant>>,
        others: List<Double>,
        machine: QuietMachine,
    ) {
        println("${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${others.size} rounds, median [min..max]")
        for ((row, all) in entrants) {
            println("\n$row (${row.bytesPerOp} B an operation)")
            println("  %-22s %28s %12s %12s %26s %s".format("", "p50 us", "p99 us", "MiB/s", "CPU us/MiB", "allocated/op"))
            for (e in all) {
                val mib = row.bytesPerOp.toDouble() * row.ops / (1 shl 20)
                println(
                    "  %-22s %28s %12s %12s %26s %s".format(
                        "${e.child.platform} ${e.name}",
                        spread(e.costs.map { it.p50Ns / 1000 }),
                        "%.1f".format(median(e.costs.map { it.p99Ns / 1000 })),
                        "%.0f".format(median(e.costs.map { mib / (it.wallNs / 1e9) })),
                        spread(e.costs.map { it.cpuNsPerMib / 1000 }),
                        e.allocated,
                    ),
                )
            }
        }
        println("\ncores other programs used, by round: ${others.joinToString(" ") { "%.1f".format(it) }}")
        val disturbed = others.count { it > machine.quietCores }
        println(if (disturbed == 0) "VALID: quiet in every round" else "NOT VALID: $disturbed of ${others.size} rounds were disturbed")
    }

    private fun median(values: List<Double>): Double {
        val v = values.sorted()
        return (v[(v.size - 1) / 2] + v[v.size / 2]) / 2
    }

    private fun spread(values: List<Double>): String = "%.1f [%.1f..%.1f]".format(median(values), values.min(), values.max())

    /** The process of one platform's contenders. */
    private class Child(
        val platform: String,
        command: List<String>,
    ) : AutoCloseable {
        val dir = command.last()
        val process: Process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val answers = process.inputReader()
        private val asks = process.outputWriter()

        init {
            check(answers.readLine() == "READY") { "$platform did not start" }
        }

        fun ask(line: String): String {
            asks.write("$line\n")
            asks.flush()
            return answers.readLine() ?: error("$platform ended during: $line")
        }

        fun contenders(row: Shape): List<String> = ask("list $row").split(' ').drop(1)

        fun run(
            contender: String,
            row: Shape,
        ): Cost {
            val part = ask("run $contender $row").split(' ').drop(1).map { it.toDouble() }
            return Cost(part[0], part[1] / (row.bytesPerOp.toDouble() * row.ops / (1 shl 20)), part[2], part[3])
        }

        fun count(
            contender: String,
            row: Shape,
        ): String {
            val part = ask("count $contender $row").split(' ')
            return if (part[2] == "unknown") "-" else "%.1f %s".format(part[1].toDouble() / row.ops, part[2])
        }

        /** Ends the process: it is told, its input is closed (Node lives as long as that is open), and one that stays all the same is stopped. */
        override fun close() {
            try {
                asks.use { it.write("end\n") }
            } catch (_: IOException) {
                // It is gone already.
            }
            if (!process.waitFor(ENDS_WITHIN_S, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        }

        private companion object {
            const val ENDS_WITHIN_S = 10L
        }
    }
}
