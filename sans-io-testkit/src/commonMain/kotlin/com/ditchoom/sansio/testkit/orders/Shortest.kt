package com.ditchoom.sansio.testkit.orders

/** Names events in the order they come: each as soon as it can, and while it cannot, what comes by itself. */
private class Following(
    private val names: List<String>,
) : Picks {
    var taken = 0
        private set

    override fun pick(
        at: Int,
        enabled: List<Candidate>,
    ): String {
        if (taken < names.size && enabled.any { it.name == names[taken] }) return names[taken++]
        val byItself = enabled.firstOrNull { it.kind == EventKind.Comes && (it.name != THE_CLOSING || taken == names.size) }
        return when {
            byItself != null -> byItself.name
            taken < names.size -> Picks.IMPOSSIBLE
            else -> NOTHING_MORE
        }
    }
}

internal fun followOrder(
    events: List<String>,
    walker: Walker,
) {
    val picks = Following(events)
    val walk = walker.walk(picks)
    when (val stopped = walk.stopped) {
        is Stopped.Broken -> throw OrderBroken(stopped.rule, events, "${stopped.why.message}\n${told(walk, events)}", stopped.why)
        Stopped.NotPossible ->
            throw IllegalArgumentException("\"${events[picks.taken]}\" cannot come here. What came:\n${told(walk, events)}")
        else -> Unit
    }
}

internal fun brokenBy(
    found: Search.Found.Fault,
    walker: Walker,
    run: OrdersRun,
): OrderBroken {
    val rule = found.broken.rule
    val whole = found.walk.steps.map { it.name }
    var walk = found.walk
    var broken = found.broken
    var short = whole

    /** Whether [names] break the same rule. */
    fun breaks(names: List<String>): Boolean {
        val picks = Following(names)
        val tried = walker.walk(picks)
        val stopped = tried.stopped
        if (stopped !is Stopped.Broken) return false
        if (stopped.rule != rule || picks.taken < names.size) return false
        walk = tried
        broken = stopped
        short = names
        return true
    }
    // The same order goes the same way: if not, that is the fault, and there is nothing to shorten.
    if (breaks(whole)) {
        var size = whole.size / 2
        while (size > 0) {
            var at = short.size - size
            while (at >= 0) {
                breaks(short.subList(0, at) + short.subList(at + size, short.size)).let { }
                at = minOf(at - size, short.size - size)
            }
            size /= 2
        }
        // One leaving may let another go.
        var before = -1
        while (before != short.size) {
            before = short.size
            for (at in short.indices.reversed()) if (at < short.size) breaks(short.filterIndexed { i, _ -> i != at }).let { }
        }
    }
    val drawn = if (found.from == Search.Origin.Sampled) " It was drawn from the seed." else ""
    val paste = if (short.isEmpty()) "theOrder {" else short.joinToString(",\n", "theOrder(\n", ",\n) {") { "    \"${escaped(it)}\"" }
    val message =
        "${broken.why.message}\n" +
            "The shortest order that breaks it (no named event can be left out; found with ${whole.size} events):\n${told(walk, short)}\n" +
            "As a test:\n$paste\n    // the same world\n}\n" +
            "Until then: $run.$drawn"
    return OrderBroken(rule, short, message, broken.why)
}

private fun escaped(name: String): String = name.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")

/** The order in words, with what was noted under each event; those that had to be named have a mark. */
private fun told(
    walk: Walk,
    named: List<String>,
): String {
    val text = StringBuilder()

    fun notes(of: Int) {
        for ((step, line) in walk.log) if (step == of) text.append("\n       ").append(line)
    }
    notes(-1)
    var next = 0
    for ((i, step) in walk.steps.withIndex()) {
        val mark = if (next < named.size && named[next] == step.name) ">".also { next++ } else " "
        text.append("\n $mark ${i + 1}. ${step.name}")
        notes(i)
    }
    return text.toString().removePrefix("\n")
}
