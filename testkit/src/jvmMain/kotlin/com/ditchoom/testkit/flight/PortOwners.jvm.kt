package com.ditchoom.testkit.flight

import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * `lsof` for each port: every socket of this user's processes bound to it, on any address, with the process's command line. A
 * machine without `lsof` says so; a process of another user is not shown by it.
 */
internal actual fun udpPortOwners(ports: Set<Int>): String =
    ports.sorted().joinToString("\n") { port ->
        val listing =
            try {
                val process =
                    ProcessBuilder("lsof", "-nP", "-iUDP:$port")
                        .redirectErrorStream(true)
                        .start()
                if (!process.waitFor(LSOF_BOUND_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    "lsof ran past $LSOF_BOUND_SECONDS s"
                } else {
                    val printed =
                        process.inputStream
                            .bufferedReader()
                            .readText()
                            .trim()
                    printed.ifEmpty { "no socket of this user holds it" }
                }
            } catch (failed: IOException) {
                "lsof is not available: $failed"
            }
        "udp port $port, held by:\n" + listing.lines().joinToString("\n") { "  $it" } + commandsOf(listing)
    }

/** The command line of each pid `lsof` printed, so a Gradle worker is named by its worker number. */
private fun commandsOf(listing: String): String =
    listing
        .lines()
        .drop(1)
        .mapNotNull {
            it
                .trim()
                .split(Regex("\\s+"))
                .getOrNull(1)
                ?.toLongOrNull()
        }.distinct()
        .joinToString("") { pid ->
            val line = ProcessHandle.of(pid).flatMap { it.info().commandLine() }.orElse("(gone)")
            "\n  pid $pid: ${line.take(COMMAND_SHOWN)}"
        }

private const val LSOF_BOUND_SECONDS = 5L
private const val COMMAND_SHOWN = 200
