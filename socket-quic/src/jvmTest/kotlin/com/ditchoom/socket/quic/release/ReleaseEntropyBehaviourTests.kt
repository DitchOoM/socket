package com.ditchoom.socket.quic.release

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The library this run ships draws nothing twice: two fresh processes each make two connections behind a Retry,
 * and every connection id, stateless-reset token, Retry token, TLS client random, handshake secret and first
 * Initial is its own, across the processes and within each. A generator seeded the same way in every process, or
 * one whose state a connection resets, repeats a value here.
 *
 * Each process is [EntropyProbe], on this JVM's classpath and natives. PATH_CHALLENGE data is not among the
 * values: quiche's qlog leaves it out, and it is drawn by the `rand_bytes` that draws `client-first-dcid`.
 */
class ReleaseEntropyBehaviourTests {
    @Test
    fun noValueAHandshakeDrawsRepeatsAcrossTwoProcessesOrTwoConnections() {
        val connections = probe() + probe()
        assertEquals(2 * EntropyProbe.CONNECTIONS, connections.size, "connections probed")
        for (kind in EntropyProbe.KINDS) {
            val perConnection = connections.map { values -> values.filter { it.kind == kind }.map { it.hex } }
            perConnection.forEachIndexed { n, values -> assertTrue(values.isNotEmpty(), "connection $n reported no $kind") }
            val all = perConnection.flatten()
            assertTrue(all.all { it.length >= MIN_HEX }, "a $kind shorter than ${MIN_HEX / 2} bytes: $all")
            assertEquals(all.size, all.toSet().size, "a $kind repeated among $all")
        }
    }

    private class Drawn(
        val kind: String,
        val hex: String,
    )

    /** One fresh process's connections, each as the values it reported. */
    private fun probe(): List<List<Drawn>> {
        val options =
            ManagementFactory.getRuntimeMXBean().inputArguments.filter {
                it.startsWith("--enable-native-access") || it.startsWith("--add-opens")
            }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(java) + options + listOf("-cp", System.getProperty("java.class.path"), EntropyProbe::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        if (!process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the probe did not exit within $PROBE_SECONDS s:\n${output.takeLast(TAIL).joinToString("\n")}")
        }
        val begin = output.indexOf(EntropyProbe.BEGIN)
        val end = output.indexOf(EntropyProbe.END)
        if (process.exitValue() != 0 || begin < 0 || end < begin) {
            fail("the probe exited ${process.exitValue()} without a report:\n${output.takeLast(TAIL).joinToString("\n")}")
        }
        val connections = ArrayList<ArrayList<Drawn>>()
        for (line in output.subList(begin + 1, end)) {
            val (kind, value) = line.split(' ', limit = 2)
            if (kind == "connection") connections += ArrayList<Drawn>() else connections.last() += Drawn(kind, value)
        }
        return connections
    }

    private companion object {
        const val PROBE_SECONDS = 120L
        const val TAIL = 40

        /** Every value here is at least 8 bytes on the wire. */
        const val MIN_HEX = 16
    }
}
