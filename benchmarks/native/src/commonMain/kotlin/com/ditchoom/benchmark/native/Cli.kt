package com.ditchoom.benchmark.native

/**
 * knbench [--list | --list-wire] [--bench name[,name...]|all] [--cert-dir dir] [--warmup-ms 3000] [--iterations 5]
 *         [--iteration-ms 1000] [--no-alloc] [--host H --port P]
 *         knbench --serve --cert-dir dir [--bind host] --port P
 *
 * Prints one line a benchmark: `KNB-JSON {...}`. Each benchmark runs in the one process, one after the other; the A/B script
 * starts a process for each so that the heap and the collector start fresh. The loopback benchmarks (`--list`) are in-process
 * pairs. The wire benchmarks (`--list-wire`, names start with `wire`) talk to a `--serve` process on another machine: QUIC on
 * `--port`, a plain UDP echo on `--port` + 1. Same binary, same code, on the JVM and on Kotlin/Native.
 */
internal suspend fun runCli(
    args: Array<String>,
    platform: Platform,
) {
    val options = parse(args)
    if ("--list" in args) {
        names().forEach(::println)
        return
    }
    if ("--list-wire" in args) {
        WIRE.map { it().name }.forEach(::println)
        return
    }
    if (platform.isDebug) println("# WARNING: debug binary: numbers are not comparable; link a release executable")
    val certDir = options["cert-dir"] ?: error("--cert-dir <dir with cert.crt and cert.key> is required (quic/testcerts)")
    if ("--serve" in args) {
        serveWire(certDir, options["bind"], options["port"]?.toInt() ?: error("--port is required"))
        return
    }
    val config = Config(certDir, options["host"], options["port"]?.toInt() ?: 0)
    val wanted = (options["bench"] ?: "all").split(',')
    val chosen = (ALL + WIRE).map { it() }.filter { if ("all" in wanted) it !is WireBench else it.name in wanted }
    check(chosen.isNotEmpty()) { "no benchmark named $wanted; --list and --list-wire name them" }
    check(chosen.none { it is WireBench } || config.host != null) { "a wire benchmark needs --host and --port" }
    for (bench in chosen) {
        val line =
            runBench(
                bench,
                config,
                platform,
                warmupMillis = options["warmup-ms"]?.toLong() ?: 3_000,
                iterations = options["iterations"]?.toInt() ?: 5,
                iterationMillis = options["iteration-ms"]?.toLong() ?: 1_000,
                allocation = "--no-alloc" !in args,
            )
        println("KNB-JSON $line")
    }
}

private val FLAGS = setOf("--list", "--list-wire", "--no-alloc", "--serve")

private fun parse(args: Array<String>): Map<String, String> {
    val out = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--") && a !in FLAGS) {
            out[a.removePrefix("--")] = args.getOrNull(i + 1) ?: error("$a needs a value")
            i++
        }
        i++
    }
    return out
}
