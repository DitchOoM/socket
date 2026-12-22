package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount

/**
 * The layer of a session's facts: `TransportConfig.observe(Sessions.Info, logger)` tells its states, `Sessions.Debug` also each
 * turn's bytes in and output taken.
 */
@ExperimentalSansIoApi
public object Sessions : Layer<SessionObserved>("Sessions", { it is SessionObserved })

/** [bytes] arrived for the session's machine on [link], ending at [mark]. Their content is never in a fact. A [Level.Debug] fact. */
@ExperimentalSansIoApi
public class BytesIn internal constructor(
    override val at: Where.Session,
    /** Which of the session's links they came on. */
    public val link: LinkNumber,
    public val bytes: ByteCount,
    public val mark: Mark,
) : Fact(),
    SessionObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("bytes", bytes)
        out.put("mark", Shown(mark.toString()))
    }
}

/** The machine was asked to write what it owes on [link], and answered [next]. A [Level.Debug] fact. */
@ExperimentalSansIoApi
public class Flushed internal constructor(
    override val at: Where.Session,
    /** Which of the session's links it writes to. */
    public val link: LinkNumber,
    public val next: Next,
) : Fact(),
    SessionObserved {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("next", Shown(next.toString()))
    }
}
