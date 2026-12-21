package com.ditchoom.http.h2.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.CaptureVerdict

/** An HTTP/2 server engine as the contract drives it: bytes in, the frames it wrote out, in order. */
public interface H2ServerEngine {
    /** The frames the engine wrote when it was handed the hello (its own SETTINGS and the ACK of the client's, among them). */
    public val hello: List<FrameSeen>

    /** Hands the engine the client's [bytes] and answers the frames it wrote because of them, in order; empty when it wrote none. */
    public fun offer(bytes: ReadBuffer): List<FrameSeen>
}

/**
 * What every HTTP/2 server engine does, from the real h2spec's own run: each case of [H2SpecFixtures] is played at the engine in the
 * tool's own phases, the next one sent when the engine has written the frame the tool waited for ([FramePacer]), and the engine
 * must have written that frame (the same type on the same stream: a GOAWAY, a RST_STREAM, a response HEADERS, the ACK of a SETTINGS,
 * a PONG). The fixtures hold the reaction of a server the tool passed, so an engine that reacts differently, or not at all, fails the case
 * it is wrong about and no other. Two cases the tool failed (RFC 7540's priority tree, which RFC 9113 retired) are not asked.
 *
 * h2spec v2.6.0 has no client mode: it is a server tester only. So there is no client-side half of this contract and none can be
 * captured with it; the client engines are held by the tables in `:http2`.
 */
public abstract class Http2ServerMachineContract {
    /** A new engine for one connection, handed [hello] (the tool's preface, SETTINGS and ACK, as it sent them). */
    protected abstract fun engine(hello: ReadBuffer): H2ServerEngine

    /** The cases the contract asks: the ones the tool passed. */
    public val cases: List<H2Fixture> get() = H2SpecFixtures.all.filter { it.verdict == CaptureVerdict.Passed }

    /** Every case this engine is wrong about, one line each, naming the case and what it did not write; empty when it is right about all. */
    public fun failures(): List<String> = cases.flatMap { failuresOf(it) }

    /** The ways this engine is wrong about [fixture]. */
    public fun failuresOf(fixture: H2Fixture): List<String> {
        val out = ArrayList<String>()
        for ((index, c) in fixture.connections.withIndex()) {
            val engine = engine(c.hello())
            val pacer = FramePacer(c)
            engine.hello.forEach { pacer.offer(it) }
            var phase = 0
            while (true) {
                val next = pacer.release()
                if (next !is FramePacer.Released.Send) break
                phase++
                engine.offer(next.phase.bytes()).forEach { pacer.offer(it) }
            }
            if (!pacer.satisfied) {
                val waited =
                    c.phases
                        .getOrNull(phase - 1)
                        ?.awaits
                        ?.firstOrNull()
                out += "${fixture.id.source} connection ${index + 1}: after phase $phase the engine did not write " +
                    (if (waited == null) "what the tool waited for" else "frame type ${waited.type} on stream ${waited.stream}")
            }
        }
        return out
    }
}
