package com.ditchoom.tcp

import com.ditchoom.tcp.bogo.BogoEnvironment
import com.ditchoom.tcp.bogo.BogoFiles
import com.ditchoom.tcp.bogo.runBogo
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BoringSSL's BoGo runner against our TLS over TCP on the JVM (SSLEngine driver), through the shim in `tcp/bogo`. Runs only from
 * `./gradlew :tcp:bogoJvmTest -Pbogo.runner=<dir of tcp/bogo/build-runner.sh>`; any other task finds no runner and does nothing.
 * Every test of the pinned runner must be what `tcp/bogo/ledger-jvm.txt` says.
 */
class BogoJvmTest {
    @Test
    fun theRunnerFindsWhatTheLedgerSays() {
        val dir = System.getProperty("bogo.runner")?.let(::File) ?: return
        val out = File(System.getProperty("bogo.out") ?: dir.resolve("out-jvm").path).apply { mkdirs() }
        val ledger = System.getProperty("bogo.ledger") ?: error("no -Pbogo.ledger")
        val env =
            BogoEnvironment(
                platform = "jvm",
                pin = dir.resolve("pin").readText().trim(),
                engine = "JDK ${Runtime.version().version().joinToString(".")}",
                files = BogoFiles { File(it).readBytes() },
                runRunner = { port, json ->
                    val log = out.resolve("runner.log")
                    ProcessBuilder(
                        dir.resolve("runner.test").path,
                        "-test.timeout",
                        "120m",
                        "-shim-path",
                        dir.resolve("launcher").path,
                        "-resource-dir",
                        dir.resolve("resources").path,
                        "-loose-errors",
                        "-allow-unimplemented",
                        "-pipe",
                        "-num-workers",
                        (System.getProperty("bogo.workers") ?: "4"),
                        "-json-output",
                        json,
                    ).apply {
                        // -Pbogo.only='SendEmptyRecords-Pass;Basic-*' runs those tests only (the runner's -test), and so no ledger check holds.
                        System.getProperty("bogo.only")?.let { command() += listOf("-test", it) }
                    }.directory(dir.resolve("resources"))
                        .redirectErrorStream(true)
                        .redirectOutput(log)
                        .apply { environment()["BOGO_DAEMON"] = "127.0.0.1:$port" }
                        .start()
                        .let { p ->
                            if (!p.waitFor(110, TimeUnit.MINUTES)) {
                                p.destroyForcibly()
                                -1
                            } else {
                                p.exitValue()
                            }
                        }
                },
                readText = { path -> File(path).takeIf { it.exists() }?.readText() },
                writeText = { path, text -> File(path).writeText(text) },
                resultsJson = out.resolve("results.json").path,
                ledgerPath = ledger,
                proposalPath = out.resolve("ledger-proposal.txt").path,
                recordsPath = out.resolve("shim-records.tsv").path,
            )
        val verdict = runBlocking { runBogo(env) }
        println("BOGO jvm: ${verdict.counts}; ${verdict.problems.size} problems")
        assertEquals(emptyList(), verdict.problems.take(50), "BoGo against the ledger (${verdict.counts}); proposal in $out")
    }
}
