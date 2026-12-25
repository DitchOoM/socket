package com.ditchoom.tcp.bogo

import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext

/** Where a BoGo run reads and writes: what the platform's entry (JVM, Linux native) hands to [runBogo]. */
internal class BogoEnvironment(
    val platform: String,
    val pin: String,
    /** The TLS library under our code, with its version: [BogoLedger]'s `engine` line. */
    val engine: String,
    val files: BogoFiles,
    /** Starts the runner (its `-shim-path` is the launcher) with `BOGO_DAEMON=127.0.0.1:<port>` set, waits, answers its exit code. */
    val runRunner: (daemonPort: Int, jsonOutput: String) -> Int,
    val readText: (String) -> String?,
    val writeText: (path: String, text: String) -> Unit,
    val resultsJson: String,
    val ledgerPath: String,
    val proposalPath: String,
    val recordsPath: String,
)

/** The outcome of one run: the problems against the ledger, and the counts. Empty problems = the run is what the ledger says. */
@OptIn(InternalSocketApi::class)
internal suspend fun CoroutineScope.runBogo(env: BogoEnvironment): BogoLedger.Verdict {
    val daemon = BogoDaemon(BogoShim(env.files))
    val (port, serving) = daemon.start(this)
    val exit =
        try {
            withContext(Dispatchers.Default) { env.runRunner(port, env.resultsJson) }
        } finally {
            serving.cancelAndJoin()
        }
    val records = daemon.records()
    env.writeText(env.recordsPath, records.joinToString("\n") { "${it.test}\t${it.exit}\t${it.said}" })
    val json = env.readText(env.resultsJson) ?: error("the runner (exit $exit) wrote no results to ${env.resultsJson}")
    val results = BogoLedger.results(json)
    val skippedBy = BogoLedger.skippedBy(records)
    val old = env.readText(env.ledgerPath)?.let(BogoLedger::parse)
    env.writeText(
        env.proposalPath,
        BogoLedger.propose(old, env.pin, env.engine, results, skippedBy) { flag -> "no option of ours: $flag" },
    )
    val verdict =
        if (old == null) {
            BogoLedger.Verdict(listOf("no ledger at ${env.ledgerPath}; a proposal is at ${env.proposalPath}"), "tests=${results.size}")
        } else {
            BogoLedger.verify(old, env.pin, env.engine, results, skippedBy)
        }
    return verdict
}
