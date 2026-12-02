package com.ditchoom.socket.tools.heap

import java.io.File
import kotlin.system.exitProcess

/**
 * `<flight dir> <class source>...`: writes `<method>.suspended.txt` beside every `.hprof` under the flight directory. A
 * class source is the test APK or a dex (its debug metadata read as dex) or a jar or class directory. Exits 1 when a
 * dump could not be read, 2 without a flight directory.
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("usage: hprof-suspended <flight dir> <apk | dex | jar | class dir>...")
        exitProcess(2)
    }
    val outcomes = analyzeHeaps(File(args[0]), sitesOf(args.drop(1).map(::File)))
    for (outcome in outcomes) {
        when (outcome) {
            is Analyzed.Written -> println("${outcome.hprof}: ${outcome.suspended}")
            is Analyzed.Failed -> System.err.println("${outcome.hprof}: could not be read: ${outcome.cause}")
        }
    }
    exitProcess(if (outcomes.any { it is Analyzed.Failed }) 1 else 0)
}
