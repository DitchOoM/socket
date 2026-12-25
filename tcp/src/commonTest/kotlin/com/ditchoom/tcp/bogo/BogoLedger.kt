package com.ditchoom.tcp.bogo

/**
 * The ledger of one BoGo run: every test of the pinned runner has one answer here, and a run that differs fails.
 *
 * ```
 * boringssl 44b3df6f...                    the BoringSSL commit whose runner and shim contract this was drawn against
 * engine <name and version>                 the TLS library the run was drawn on: another version of it may answer some LIBRARY rows otherwise
 * PASS <test>                              ran and passed
 * LIBRARY <test> | <who> | <why>           ran and failed, and the rule is the TLS library's own (JDK, BoringSSL), not ours
 * FAULT <test> | <kind> | <what>           ran and failed, and the stack around the library did it: ours to fix
 * NA <test> | <typed reason> | <why>        ran and failed because the test asks for what our API does not offer (TLS 1.0/1.1): not applicable
 * SKIP <flag> | <count> | <why>            [count] tests asked for <flag>, which no option of ours honours: exit 89, not applicable
 * ```
 *
 * A test not listed, a PASS that fails, a LIBRARY or FAULT that passes (an unexpected green: the row is stale) and a SKIP count
 * that moved all fail [verify]. [UNTRIAGED] is what [propose] writes for a new failure: it fails [verify] until somebody classifies it.
 */
internal object BogoLedger {
    const val UNTRIAGED = "UNTRIAGED"

    class Entry(
        val verdict: String,
        val test: String,
        val who: String,
        val why: String,
    )

    class Parsed(
        val pin: String?,
        val engine: String?,
        val entries: Map<String, Entry>,
        val skips: Map<String, Int>,
        val skipWhy: Map<String, String>,
    )

    fun parse(text: String): Parsed {
        var pin: String? = null
        var engine: String? = null
        val entries = LinkedHashMap<String, Entry>()
        val skips = LinkedHashMap<String, Int>()
        val skipWhy = LinkedHashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val space = line.indexOf(' ')
            val head = line.substring(0, space)
            val rest = line.substring(space + 1).split(" | ").map { it.trim() }
            when (head) {
                "boringssl" -> pin = rest[0]
                "engine" -> engine = rest[0]
                "PASS" -> entries[rest[0]] = Entry("PASS", rest[0], "", "")
                "LIBRARY", "FAULT", "NA" -> entries[rest[0]] = Entry(head, rest[0], rest.getOrElse(1) { "" }, rest.getOrElse(2) { "" })
                "SKIP" -> {
                    skips[rest[0]] = rest[1].toInt()
                    skipWhy[rest[0]] = rest.getOrElse(2) { "" }
                }
                else -> error("ledger line not understood: $raw")
            }
        }
        return Parsed(pin, engine, entries, skips, skipWhy)
    }

    /** Runner JSON (`-json-output`) to test name -> PASS | FAIL | SKIP. */
    fun results(json: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in RESULT.findAll(json)) out[m.groupValues[1]] = m.groupValues[2]
        return out
    }

    private val RESULT = Regex("\"([^\"]+)\":\\s*\\{\\s*\"actual\":\\s*\"(\\w+)\"")

    /** The flag an unimplemented answer named, by test: `unimplemented flag -x` (the first line the daemon recorded). */
    fun skippedBy(records: List<ShimRecord>): Map<String, String> =
        records.filter { it.exit == BogoFlags.SHIM_UNIMPLEMENTED }.associate { it.test to it.said.removePrefix("unimplemented flag ") }

    class Verdict(
        val problems: List<String>,
        val counts: String,
    )

    fun verify(
        ledger: Parsed,
        pin: String,
        engine: String,
        results: Map<String, String>,
        skippedBy: Map<String, String>,
    ): Verdict {
        val problems = ArrayList<String>()
        if (ledger.pin != pin) problems += "ledger is pinned to ${ledger.pin}, the runner is built from $pin"
        val skipCounts = skippedBy.values.groupingBy { it }.eachCount()
        for ((test, actual) in results) {
            val entry = ledger.entries[test]
            when {
                actual == "SKIP" -> {
                    if (entry != null) problems += "$test: skipped now, the ledger has ${entry.verdict}"
                    if (test !in skippedBy) problems += "$test: skipped by the runner, but the shim never answered 89 for it"
                }
                entry == null -> problems += "$test: ran and ${actual}ed, not in the ledger (a new test, or one that used to be skipped)"
                entry.verdict == "PASS" && actual != "PASS" -> problems += "$test: NEW RED (the ledger says PASS)"
                entry.verdict != "PASS" && actual == "PASS" ->
                    problems +=
                        "$test: UNEXPECTED GREEN (the ledger says ${entry.verdict}: ${entry.why})"
                entry.who == UNTRIAGED -> problems += "$test: failed and nobody has said whose it is"
            }
        }
        for (test in ledger.entries.keys) {
            if (test !in
                results
            ) {
                problems += "$test: in the ledger, not in the runner (the pinned list moved)"
            }
        }
        for ((flag, count) in skipCounts) {
            val pinned = ledger.skips[flag]
            if (pinned ==
                null
            ) {
                problems += "SKIP $flag: $count tests, not in the ledger"
            } else if (pinned !=
                count
            ) {
                problems += "SKIP $flag: $count tests, the ledger says $pinned"
            }
        }
        for (flag in ledger.skips.keys) if (flag !in skipCounts) problems += "SKIP $flag: no test asks for it any more"
        if (problems.isNotEmpty() && ledger.engine != engine) {
            problems.add(
                0,
                "the ledger was drawn on ${ledger.engine}, this run is on $engine: draw it again there before looking for a fault of ours",
            )
        }
        val tally = results.values.groupingBy { it }.eachCount()
        return Verdict(problems, "tests=${results.size} pass=${tally["PASS"] ?: 0} fail=${tally["FAIL"] ?: 0} skip=${tally["SKIP"] ?: 0}")
    }

    /** A ledger for this run, keeping the old classes of failures that are still failing; new failures are [UNTRIAGED]. */
    fun propose(
        old: Parsed?,
        pin: String,
        engine: String,
        results: Map<String, String>,
        skippedBy: Map<String, String>,
        whyBy: (String) -> String,
    ): String =
        buildString {
            appendLine(
                "# BoGo ledger. See BogoLedger.kt for the format; regenerate with -Pbogo.propose, classify every UNTRIAGED line by hand.",
            )
            appendLine("boringssl $pin")
            appendLine("engine $engine")
            for ((flag, count) in skippedBy.values
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedBy { it.key }
                .map { it.key to it.value }) {
                appendLine("SKIP $flag | $count | ${old?.skipWhy?.get(flag) ?: whyBy(flag)}")
            }
            for ((test, actual) in results.entries.sortedBy { it.key }.map { it.key to it.value }) {
                when (actual) {
                    "PASS" -> appendLine("PASS $test")
                    "FAIL" -> {
                        val before = old?.entries?.get(test)?.takeIf { it.verdict != "PASS" }
                        appendLine("${before?.verdict ?: "FAULT"} $test | ${before?.who ?: UNTRIAGED} | ${before?.why ?: ""}")
                    }
                }
            }
        }
}
