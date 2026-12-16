package com.ditchoom.sansio

import com.ditchoom.buffer.bytes

/**
 * What a session's trace keeps ([Sessions.Everything]): the notable [SessionObserved] facts and the trace-only ones below.
 * Each layer adds one sealed parent of its own.
 */
@ExperimentalSansIoApi
public sealed interface SessionTraced : Traced

/** The layer of a session's facts: `TransportConfig.withTrace(Sessions.Everything, recorder)`. */
@ExperimentalSansIoApi
public object Sessions {
    /** Every fact of every session run on the config: its states, its links joined, bytes in, turns of output. */
    public val Everything: TraceOf<SessionTraced> = traceOf()
}

/** [bytes] arrived for the session's machine, ending at [mark]. Their content is never in a fact. */
@ExperimentalSansIoApi
public class BytesIn internal constructor(
    override val at: Where.Session,
    public val bytes: Int,
    public val mark: Mark,
) : TraceFact(),
    SessionTraced {
    override fun write(out: FactWriter) {
        out.put("bytes", bytes.bytes)
        out.put("mark", Shown(mark.toString()))
    }
}

/** The machine was asked to write what it owes, and answered [next]. */
@ExperimentalSansIoApi
public class Flushed internal constructor(
    override val at: Where.Session,
    public val next: Next,
) : TraceFact(),
    SessionTraced {
    override fun write(out: FactWriter): Unit = out.put("next", Shown(next.toString()))
}
