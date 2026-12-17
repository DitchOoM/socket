package com.ditchoom.trace

import com.ditchoom.transport.trace.HandOffTag
import com.ditchoom.transport.trace.TraceEvent

/** A recording to read hand-offs from: a connection's trace or a loop's, named by [label]. */
data class Recording(
    val label: String,
    val events: List<TraceEvent>,
)

/**
 * How long each datagram the recordings saw waited between its connection's write and the socket taking it, slowest
 * first, with the refusals it met on the way. A datagram is known by its tag, so its refusal in one recording (a
 * caller's) and its hand-off in another (the loop's) join. A hand-off with no tag ([HandOffTag.Unknown]) names no
 * datagram, so it is never joined to another: each is a datagram of its own, printed as `tag unknown`. A gap as long as the delay its peer saw says it was held on
 * this side, waiting for a full socket; a short one says the socket took it and the delay came after.
 */
object HandOffReport {
    fun of(
        recordings: List<Recording>,
        limit: Int = DEFAULT_LIMIT,
    ): String {
        val byTag = LinkedHashMap<HandOffTag.Known, MutableList<Attempt>>()
        val untagged = ArrayList<Attempt>()
        for (recording in recordings) {
            for (event in recording.events) {
                if (event !is TraceEvent.HandOff) continue
                val attempt = Attempt(recording.label, event)
                when (val tag = event.tag) {
                    is HandOffTag.Known -> byTag.getOrPut(tag) { ArrayList() } += attempt
                    is HandOffTag.Unknown -> untagged += attempt
                }
            }
        }
        if (byTag.isEmpty() && untagged.isEmpty()) return "hand-offs: none recorded\n"
        val datagrams =
            byTag.values.map { attempts -> Datagram(attempts.sortedBy { it.event.heldFor }) } +
                untagged.map { Datagram(listOf(it)) }
        val slowest = datagrams.sortedByDescending { it.last.event.heldFor }
        val refused = datagrams.count { it.refusals.isNotEmpty() }
        return buildString {
            append("hand-offs: ").append(datagrams.size).append(" datagrams, ").append(refused)
            append(" refused before the socket took them, longest write→hand-off ")
            val longest =
                slowest
                    .first()
                    .last.event.heldFor
            append(longest).append('\n')
            for (datagram in slowest.take(limit)) append(datagram.line()).append('\n')
        }
    }

    private class Attempt(
        val label: String,
        val event: TraceEvent.HandOff,
    )

    private class Datagram(
        attempts: List<Attempt>,
    ) {
        val last = attempts.last()
        val refusals = attempts.dropLast(1)

        fun line(): String =
            buildString {
                val e = last.event
                append("${e.len.inWholeBytes} B tag ${e.tag} written→hand-off ${e.heldFor} ${e.outcome} [${last.label}]")
                if (refusals.isNotEmpty()) {
                    append(", refused ").append(refusals.size).append("× before: ")
                    append(refusals.joinToString { "${it.event.outcome} at ${it.event.heldFor} [${it.label}]" })
                }
            }
    }

    private const val DEFAULT_LIMIT = 20
}
