package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer

/**
 * The one general fact of a recording file: something a layer did or saw that the closed list of session facts has no word
 * for (what a TCP socket read, a datagram that came, a network that changed). [call] holds the layer's name and its own word for the event as its
 * [CallParts.kind] (`tcp/read`: [layerName] and [event]), its numbers and its byte parts, so a layer written by somebody else fits a file without a new version of it.
 * Holds the call's copies, counted in the recorder's budget; prints only the layer's name and sizes.
 */
@ExperimentalSansIoApi
public class LayerEvent internal constructor(
    at: Where.Session,
    public val call: CallParts,
) : ReplayInput(at),
    HoldsBytes {
    /** The layer's name and its word for the event, as the call's kind: `tcp/read`. */
    public val layer: String get() = call.kind

    /** The layer that made it: the first word of its kind (`tcp` for `tcp/read`). */
    public val layerName: String get() = call.kind.substringBefore('/')

    /** What it was, in the layer's own word: the rest of its kind (`read` for `tcp/read`); the whole kind when the layer named none. */
    public val event: String get() = call.kind.substringAfter('/', call.kind)

    override val held: ByteCount get() = call.held

    override fun release(): Unit = call.release()

    override fun write(out: FactWriter) {
        out.put("layer", Shown(call.kind))
        out.put("call", Shown(call.toString()))
    }
}

/**
 * Where a layer below the session (a socket, a datagram link, a network monitor) tells its events to a recording: [Replaying.On.lane]
 * makes one for a connection of that layer. Each event is a [LayerEvent] with the layer's own name for it, numbers and one part
 * of bytes; the peer of the layer reads them back from the file and plays them. Nothing is built when the recording cannot keep it:
 * a spent budget cuts the recording there ([Recorder.refuse]) and the layer goes on. Any thread, never throws into the layer.
 */
@ExperimentalSansIoApi
public class LayerLane internal constructor(
    private val on: Replaying.On,
    private val at: Where.Session,
    /** The layer's name: the first word of each event's kind (`tcp` in `tcp/read`). */
    public val layer: String,
) {
    /** Tells [event] of this layer, with no numbers and no bytes. */
    public fun tell(event: String) {
        if (!on.recorder.admits(0)) return refused(0)
        on.keep(LayerEvent(at, builder(event).build()))
    }

    /** Tells [event] of this layer, with the number [a] and no bytes. */
    public fun tell(
        event: String,
        a: Long,
    ) {
        if (!on.recorder.admits(0)) return refused(0)
        on.keep(LayerEvent(at, builder(event).number(a).build()))
    }

    /** Tells [event] of this layer, with the numbers [a] and [b] and no bytes. */
    public fun tell(
        event: String,
        a: Long,
        b: Long,
    ) {
        if (!on.recorder.admits(0)) return refused(0)
        on.keep(LayerEvent(at, builder(event).number(a).number(b).build()))
    }

    /** Tells [event] of this layer, with the remaining bytes of [content] copied as its part (they do not move) and the number [a]. */
    public fun tell(
        event: String,
        content: ReadBuffer,
        a: Long,
    ) {
        if (!on.recorder.admits(content.remaining())) return refused(content.remaining())
        on.keep(LayerEvent(at, builder(event).number(a).content(content).build()))
    }

    private fun builder(event: String): CallBuilder = CallBuilder(on).kind("$layer/$event")

    /** The recording could keep no more: it says it was cut here, and the layer goes on. */
    private fun refused(bytes: Int) = on.recorder.refuse(on.clock.now(), bytes)
}
