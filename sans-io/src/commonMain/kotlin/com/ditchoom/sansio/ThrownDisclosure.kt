package com.ditchoom.sansio

/**
 * A type that puts its own typed, non-secret parts into a fact line: a host, a port, an operating system code, a TLS
 * alert, a phase, a limit. It cannot put a plain `String`, so what it names is decided by its author in the types it
 * writes ([Shown], [Sized], numbers) or left to the line's disclosure ([Foreign]). Our own exceptions and failures
 * implement it; a foreign exception does not, and prints by type.
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol's own exceptions and failures), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Described {
    /** Hands each part to [out], in the order they read. */
    public fun describe(out: FactWriter)
}

/** The most causes one thrown value prints. */
private const val MAX_CAUSES = 8

/**
 * The one place that reads an exception's message, because it is the one place that knows what the line may do with it.
 * A message can name anything (a password in a URL, a path, a token the platform echoed), so it is only ever handed on as a
 * [Foreign]: printed as text where the disclosure shows everything, as its size where it does not, and never stored.
 */
private fun messageOf(thrown: Throwable): String = thrown.message.orEmpty()

/**
 * [thrown] and the chain of its causes: each by its type, its own typed parts when it is [Described], and its message as
 * [disclosure] decides (`IllegalStateException(<34 B>)` or `IllegalStateException(boom)`), joined by ` caused by `.
 */
internal fun appendThrown(
    out: StringBuilder,
    thrown: Throwable,
    disclosure: Disclosure,
) {
    var link = thrown
    var depth = 0
    while (true) {
        appendLink(out, link, disclosure)
        val cause = link.cause ?: return
        if (cause === link || ++depth == MAX_CAUSES) return
        out.append(" caused by ")
        link = cause
    }
}

private fun appendLink(
    out: StringBuilder,
    link: Throwable,
    disclosure: Disclosure,
) {
    out.append(link::class.simpleName ?: "Throwable")
    val message = messageOf(link)
    if (link !is Described && message.isEmpty()) return
    out.append('(')
    if (link is Described) link.describe(LineWriter(out, disclosure))
    if (message.isNotEmpty()) {
        if (link is Described) out.append(", message=")
        disclosure.appendForeign(out, Foreign(message))
    }
    out.append(')')
}
