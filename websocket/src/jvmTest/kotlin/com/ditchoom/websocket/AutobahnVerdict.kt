package com.ditchoom.websocket

/** One case's two verdicts as the fuzzingserver wrote them: what the data was echoed as, and how the close went. */
internal class AutobahnVerdict(
    val id: String,
    val behavior: String,
    val behaviorClose: String,
) {
    private val all get() = listOf(behavior, behaviorClose)
    val fails get() = all.any { it !in PASSING && it != UNIMPLEMENTED }
    val unimplemented get() = !fails && all.any { it == UNIMPLEMENTED }

    fun line() = "case $id: behavior=$behavior behaviorClose=$behaviorClose"

    companion object {
        const val UNIMPLEMENTED = "UNIMPLEMENTED"
        val PASSING = setOf("OK", "NON-STRICT", "INFORMATIONAL")

        /** Counts per behavior, per close behavior, and the unimplemented cases with why they are not failures. */
        fun table(all: List<AutobahnVerdict>): String =
            buildString {
                appendLine("Autobahn verdicts over ${all.size} cases")
                appendLine("  behavior:      " + all.groupingBy { it.behavior }.eachCount().toSortedMap())
                appendLine("  behaviorClose: " + all.groupingBy { it.behaviorClose }.eachCount().toSortedMap())
                all.filter { it.unimplemented }.forEach {
                    appendLine(
                        "  ${it.line()} (the fuzzingserver says this client does not implement the feature the case tests; not a failure)",
                    )
                }
                all.filter { it.fails }.forEach { appendLine("  FAILED ${it.line()}") }
            }
    }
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
