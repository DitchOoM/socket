package com.ditchoom.websocket

/**
 * One case's two verdicts as the fuzzingserver wrote them: what the data was echoed as ([behavior]) and how the close went
 * ([behaviorClose]). The suite's own words: OK, NON-STRICT and INFORMATIONAL are the three it counts as a pass; FAILED,
 * WRONG CODE, UNCLEAN, FAILED BY CLIENT, UNIMPLEMENTED and anything it may add are not.
 */
internal class AutobahnVerdict(
    val id: String,
    val behavior: String,
    val behaviorClose: String,
) {
    val passes get() = behavior in PASSING && behaviorClose in PASSING

    fun line() = "case $id: behavior=$behavior behaviorClose=$behaviorClose"

    companion object {
        val PASSING = setOf("OK", "NON-STRICT", "INFORMATIONAL")

        /** Counts per behavior and per close behavior. */
        fun table(all: List<AutobahnVerdict>): String =
            buildString {
                appendLine("Autobahn verdicts over ${all.size} cases")
                appendLine(
                    "  behavior:      " +
                        all
                            .groupingBy { it.behavior }
                            .eachCount()
                            .entries
                            .sortedBy { it.key }
                            .joinToString { "${it.key}=${it.value}" },
                )
                appendLine(
                    "  behaviorClose: " +
                        all
                            .groupingBy { it.behaviorClose }
                            .eachCount()
                            .entries
                            .sortedBy { it.key }
                            .joinToString { "${it.key}=${it.value}" },
                )
            }
    }
}

/**
 * A case this client is not judged on, with why. The case must still not pass: a listed case that passes is red, so the line
 * goes away the day the client implements what the case tests. [reason] is the written reason, never empty.
 */
internal class Excluded(
    val id: String,
    val reason: String,
) {
    init {
        require(reason.isNotBlank()) { "excluded case $id has no reason" }
    }
}

/** What a run is judged as: red for each line of [problems], green when it has none. */
internal class AutobahnJudgement(
    val problems: List<String>,
    val excludedAsExpected: List<String>,
)

/**
 * Judges a run of the whole client suite. A pure function of what the fuzzingserver recorded, so a test feeds it text.
 *
 * Red when: the suite has not [expectedCases] cases (the pinned image changed, or the harness is not the one pinned); the
 * report holds a different number of cases than the suite lists (a harness that did not run the cases cannot look green); a
 * case is neither OK, NON-STRICT nor INFORMATIONAL (named, with both verdicts) and is not excluded; an excluded case passes
 * (the exclusion is stale); an exclusion names a case the suite does not have.
 */
internal fun judge(
    verdicts: List<AutobahnVerdict>,
    suiteCases: Int,
    expectedCases: Int,
    excluded: List<Excluded>,
): AutobahnJudgement {
    val problems = mutableListOf<String>()
    if (suiteCases != expectedCases) problems += "the fuzzingserver lists $suiteCases cases, not the $expectedCases of the pinned image"
    if (verdicts.size != suiteCases) problems += "the report holds ${verdicts.size} cases, the suite lists $suiteCases"
    val byId = verdicts.associateBy { it.id }
    if (byId.size != verdicts.size) problems += "the report names a case twice"
    val excludedIds = excluded.map { it.id }.toSet()
    if (excludedIds.size != excluded.size) problems += "a case is excluded twice"
    val asExpected = mutableListOf<String>()
    for (e in excluded) {
        val v = byId[e.id]
        when {
            v == null -> problems += "excluded case ${e.id} is not in the report (${e.reason})"
            v.passes -> problems += "excluded case ${e.id} passes (${v.line()}): remove its exclusion (was: ${e.reason})"
            else -> asExpected += "${v.line()} excluded: ${e.reason}"
        }
    }
    for (v in verdicts) if (!v.passes && v.id !in excludedIds) problems += v.line()
    return AutobahnJudgement(problems, asExpected)
}

/**
 * The cross-check of the in-process port against the real suite: [ported] is what each ported row comes to (`OK`, `NON-STRICT`,
 * `INFORMATIONAL` or `FAILED`, by case id), [verdicts] what the fuzzingserver said of the same case. Red for a case the suite has and
 * the port has not, a ported case the suite does not have, and a case the two judge differently. A real verdict is `FAILED` when
 * either of its two verdicts is not one the suite counts as a pass; `OK` and `NON-STRICT` are the same verdict here, because which of
 * the two a case earns depends on how soon the client's close lands (the suite's own words: both pass).
 */
internal fun compareWithPort(
    verdicts: List<AutobahnVerdict>,
    ported: Map<String, String>,
): List<String> {
    fun label(v: String) = if (v == "NON-STRICT") "OK" else v
    val problems = mutableListOf<String>()
    val real = verdicts.associateBy { it.id }
    for (v in verdicts) {
        val port = ported[v.id]
        val seen = if (v.passes) label(if (v.behaviorClose == "INFORMATIONAL") "INFORMATIONAL" else v.behavior) else "FAILED"
        when {
            port == null -> problems += "case ${v.id} is in the suite and not in the port"
            label(port) != seen -> problems += "case ${v.id}: the suite says ${v.line()}, the port says $port"
        }
    }
    for (id in ported.keys) if (id !in real) problems += "case $id is in the port and not in the suite"
    return problems
}

/** What the fuzzingserver's `clients/index.json` holds for one agent: its cases' verdicts, or nothing recorded. */
internal sealed interface AutobahnIndex {
    class Read(
        val verdicts: List<AutobahnVerdict>,
    ) : AutobahnIndex

    class NoCases(
        val agent: String,
    ) : AutobahnIndex
}

/** The verdicts [agent] has in [indexJson], in case order (1.1.1, 1.1.2, ..., 2.1, ...). A pure function of the text. */
internal fun readAutobahnIndex(
    indexJson: String,
    agent: String,
): AutobahnIndex {
    val cases = (JsonValue.parse(indexJson) as? Map<*, *>)?.get(agent) as? Map<*, *> ?: return AutobahnIndex.NoCases(agent)
    if (cases.isEmpty()) return AutobahnIndex.NoCases(agent)
    val verdicts =
        cases
            .map { (id, v) ->
                val r = v as Map<*, *>
                AutobahnVerdict(id as String, r["behavior"] as String, r["behaviorClose"] as String)
            }.sortedWith(
                compareBy({ it.id.substringBefore('.').toInt() }, { it.id.split('.')[1].toInt() }, {
                    it.id
                        .split('.')
                        .getOrNull(2)
                        ?.toInt()
                        ?: 0
                }),
            )
    return AutobahnIndex.Read(verdicts)
}

/** The smallest JSON reader that reads the report index: objects, arrays, strings, numbers, true/false/null. */
internal class JsonValue private constructor(
    private val s: String,
) {
    private var i = 0

    private fun ws() {
        while (i < s.length && s[i].isWhitespace()) i++
    }

    private fun value(): Any? {
        ws()
        return when (val c = s[i]) {
            '{' -> {
                i++
                val m = LinkedHashMap<String, Any?>()
                ws()
                if (s[i] == '}') {
                    i++
                } else {
                    do {
                        ws()
                        val k = str()
                        ws()
                        i++ // ':'
                        m[k] = value()
                        ws()
                    } while (s[i++] == ',')
                }
                m
            }

            '[' -> {
                i++
                val l = ArrayList<Any?>()
                ws()
                if (s[i] == ']') {
                    i++
                } else {
                    do {
                        l += value()
                        ws()
                    } while (s[i++] == ',')
                }
                l
            }

            '"' -> {
                str()
            }

            else -> {
                val start = i
                while (i < s.length && s[i] !in ",}] \n\r\t") i++
                s.substring(start, i).also { check(it.isNotEmpty()) { "unexpected '$c' at $start" } }
            }
        }
    }

    private fun str(): String {
        i++ // opening quote
        val b = StringBuilder()
        while (s[i] != '"') {
            if (s[i] == '\\') {
                i++
                when (s[i]) {
                    'n' -> {
                        b.append('\n')
                    }

                    't' -> {
                        b.append('\t')
                    }

                    'r' -> {
                        b.append('\r')
                    }

                    'u' -> {
                        b.append(s.substring(i + 1, i + 5).toInt(16).toChar())
                        i += 4
                    }

                    else -> {
                        b.append(s[i])
                    }
                }
            } else {
                b.append(s[i])
            }
            i++
        }
        i++
        return b.toString()
    }

    companion object {
        fun parse(text: String): Any? = JsonValue(text).value()
    }
}
