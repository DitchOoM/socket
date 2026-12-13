package com.ditchoom.http.h1

import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.Step

/** What a head parser answered for a stream of bytes: the one outcome the same bytes must give at every cut. */
internal sealed interface ParseOutcome {
    /** The head was read: [rendered] is [render] of it and how many bytes it took. */
    data class Head(
        val rendered: String,
    ) : ParseOutcome

    /** The head broke the rule named [rule] (an [H1Violation]'s last path segment). */
    data class Refused(
        val rule: String,
    ) : ParseOutcome

    /** The head passed the bound [which] at [bound]. */
    data class Overrun(
        val which: String,
        val bound: String,
    ) : ParseOutcome

    /** The bytes ran out inside the head. */
    data object More : ParseOutcome
}

internal fun parseOutcomeOf(rendered: String): ParseOutcome {
    val text = rendered.removeSuffix(" @cut")
    return when {
        text == "MORE" -> ParseOutcome.More
        text.startsWith("FAIL ") -> ParseOutcome.Refused(text.removePrefix("FAIL "))
        text.startsWith("OVER ") -> text.removePrefix("OVER ").split(" ").let { ParseOutcome.Overrun(it[0], it[1]) }
        else -> ParseOutcome.Head(text)
    }
}

/** [steps] offered to one request parser as [feedRequest] offers a stream cut at the steps' ends. */
internal fun requestOutcome(
    steps: List<Step>,
    limits: HeadLimits = HeadLimits.Default,
): ParseOutcome = parseOutcomeOf(feedRequest(bytes(textOf(steps)), cutsBefore(steps), limits))

/** [steps] offered to one response parser, the request that was sent being [request]. */
internal fun responseOutcome(
    steps: List<Step>,
    request: Method = Method.Get,
    limits: HeadLimits = HeadLimits.Default,
): ParseOutcome = parseOutcomeOf(feedResponse(bytes(textOf(steps)), cutsBefore(steps), request, limits))

/** The cuts inside the text: the end of every step but the last. */
internal fun cutsBefore(steps: List<Step>): IntArray = cutsOf(steps).dropLast(1).toIntArray()
