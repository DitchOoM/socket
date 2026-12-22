package com.ditchoom.benchmark

import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit

/**
 * SCRATCH FOR THE IDLE-BANK SIZING (alpha12): how many idle read buffers each loop's bank may keep (`SCRATCH_BANK_BITS`, read in
 * `IdleReadBank.forLoop`, which carries the same marker) against the cost of stream-per-request and bulk traffic at 1, 8, 64 and 256
 * connections. One command:
 *
 *   ./gradlew :benchmark-jvm:quicBankCompare [-PbankArgs="<rounds=3> <bits=0,3,5,8> <connections=1,8,64,256> <warm-up s=2> <measured s=5>"]
 *
 * It measures only on a quiet machine ([QuietMachine], refuses above 10% foreign load, exit 75) and ends with VALID or NOT VALID. Each round
 * runs every size in a JVM of its own ([QuicMultiConnectionLoad]'s stream-per-request and bulk phases), the order rotating with the round;
 * its lines are printed under the size and round, for the rows to be read side by side. Numbers taken on a busy machine are provisional.
 * `bits` is the base-2 logarithm of the slots a loop's bank is asked for; the process budget (256 in all) still applies.
 */
fun main(args: Array<String>) {
    val rounds = args.getOrElse(0) { "3" }.toInt()
    val sizes = args.getOrElse(1) { "0,3,5,8" }.split(',').map { it.toInt() }
    val connections = args.getOrElse(2) { "1,8,64,256" }
    val warm = args.getOrElse(3) { "2" }
    val measured = args.getOrElse(4) { "5" }
    val machine = QuietMachine()
    machine.requireQuiet()
    val others = ArrayList<Double>()
    repeat(rounds) { round ->
        val order = sizes.drop(round % sizes.size) + sizes.take(round % sizes.size)
        machine.mark()
        for (bits in order) {
            println("== bits=$bits (${1 shl bits} slots a loop) round ${round + 1}")
            run(bits, connections, warm, measured, machine).forEach { println(it) }
        }
        others.add(machine.othersSinceMark())
    }
    println("cores other programs used, by round: ${others.joinToString(" ") { "%.1f".format(it) }}")
    val disturbed = others.count { it > machine.quietCores }
    println(if (disturbed == 0) "VALID: quiet in every round" else "NOT VALID: $disturbed of ${others.size} rounds were disturbed")
}

private fun run(
    bits: Int,
    connections: String,
    warm: String,
    measured: String,
    machine: QuietMachine,
): List<String> {
    val java = System.getProperty("java.home") + "/bin/java"
    val forwarded = ManagementFactory.getRuntimeMXBean().inputArguments
    val command =
        listOf(java) + forwarded +
            listOf(
                "-cp",
                System.getProperty("java.class.path"),
                "com.ditchoom.benchmark.QuicMultiConnectionLoadKt",
                connections,
                warm,
                measured,
                "spr,bulk",
            )
    val builder = ProcessBuilder(command).redirectErrorStream(true)
    builder.environment()["SCRATCH_BANK_BITS"] = bits.toString()
    val process = builder.start()
    machine.watch(process)
    val out = process.inputStream.bufferedReader().readLines()
    check(process.waitFor(30, TimeUnit.MINUTES) && process.exitValue() == 0) { "the bits=$bits run failed:\n${out.joinToString("\n")}" }
    return out.filter { it.startsWith("SPR ") || it.startsWith("BULK ") }
}
