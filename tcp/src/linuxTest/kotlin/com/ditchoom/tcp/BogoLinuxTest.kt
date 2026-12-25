@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.bogo.BogoEnvironment
import com.ditchoom.tcp.bogo.BogoFiles
import com.ditchoom.tcp.bogo.runBogo
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.system
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BoringSSL's BoGo runner against our TLS over TCP on Linux native (the BoringSSL driver), through the shim in `tcp/bogo`. Runs only
 * when `BOGO_RUNNER` names the directory `tcp/bogo/build-runner.sh` built (the Gradle property `-Pbogo.runner` sets it for the
 * linux test tasks); every test of the pinned runner must be what `tcp/bogo/ledger-linux.txt` says (`BOGO_LEDGER`).
 */
class BogoLinuxTest {
    private fun env(name: String): String? = getenv(name)?.toKString()

    private fun readFile(path: String): ByteArray? {
        val file = fopen(path, "rb") ?: return null
        try {
            val out = ArrayList<ByteArray>()
            val chunk = ByteArray(1 shl 16)
            var total = 0
            while (true) {
                val n = chunk.usePinned { fread(it.addressOf(0), 1.toULong(), chunk.size.toULong(), file) }.toInt()
                if (n <= 0) break
                out += chunk.copyOf(n)
                total += n
            }
            val all = ByteArray(total)
            var at = 0
            for (part in out) {
                part.copyInto(all, at)
                at += part.size
            }
            return all
        } finally {
            fclose(file)
        }
    }

    @Test
    fun theRunnerFindsWhatTheLedgerSays() {
        val dir = env("BOGO_RUNNER") ?: return
        val out = env("BOGO_OUT") ?: "$dir/out-linux"
        system("mkdir -p '$out'")
        val workers = env("BOGO_WORKERS") ?: "4"
        val only = env("BOGO_ONLY")?.let { " -test '$it'" } ?: ""
        val environment =
            BogoEnvironment(
                platform = "linux",
                pin = readFile("$dir/pin")!!.decodeToString().trim(),
                engine = env("BOGO_ENGINE") ?: error("no BOGO_ENGINE"),
                files = BogoFiles { readFile(it) ?: error("cannot read $it") },
                runRunner = { port, json ->
                    setenv("BOGO_DAEMON", "127.0.0.1:$port", 1)
                    val status =
                        system(
                            "cd '$dir/resources' && '$dir/runner.test' -test.timeout 120m -shim-path '$dir/launcher' " +
                                "-resource-dir '$dir/resources' -loose-errors -allow-unimplemented -pipe -num-workers $workers " +
                                "-json-output '$json'$only > '$out/runner.log' 2>&1",
                        )
                    status
                },
                readText = { path -> readFile(path)?.decodeToString() },
                writeText = { path, text ->
                    val file = fopen(path, "wb") ?: error("cannot write $path")
                    val bytes = text.encodeToByteArray()
                    bytes.usePinned { fwrite(it.addressOf(0), 1.toULong(), bytes.size.toULong(), file) }
                    fclose(file)
                },
                resultsJson = "$out/results.json",
                ledgerPath = env("BOGO_LEDGER") ?: error("no BOGO_LEDGER"),
                proposalPath = "$out/ledger-proposal.txt",
                recordsPath = "$out/shim-records.tsv",
            )
        val verdict = runBlocking { runBogo(environment) }
        println("BOGO linux: ${verdict.counts}; ${verdict.problems.size} problems")
        assertEquals(emptyList(), verdict.problems.take(50), "BoGo against the ledger (${verdict.counts}); proposal in $out")
    }
}
