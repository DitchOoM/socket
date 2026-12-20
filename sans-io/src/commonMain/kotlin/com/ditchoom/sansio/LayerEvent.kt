package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount

/**
 * The one general fact of a recording file: something a layer did or saw that the closed list of session facts has no word
 * for (what a TCP socket read, a datagram that came, a network that changed). [call] holds the layer's name as its
 * [CallParts.kind], its numbers and its byte parts, so a layer written by somebody else fits a file without a new version of it.
 * Holds the call's copies, counted in the recorder's budget; prints only the layer's name and sizes.
 */
@ExperimentalSansIoApi
public class LayerEvent internal constructor(
    at: Where.Session,
    public val call: CallParts,
) : ReplayInput(at),
    HoldsBytes {
    /** The layer that made it. */
    public val layer: String get() = call.kind

    override val held: ByteCount get() = call.held

    override fun release(): Unit = call.release()

    override fun write(out: FactWriter) {
        out.put("layer", Shown(call.kind))
        out.put("call", Shown(call.toString()))
    }
}
