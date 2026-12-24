@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Mark

/**
 * What a machine under test reported, in one canonical text, so two runs can be compared whatever the split of their
 * input. A test wires its machine's event sink to it: payload pieces through [piece] (a message is the pieces up to one
 * ending at [Mark.EndOfMessage], so how the bytes were split does not show), other events through [event], and the end
 * the machine reported through [ended].
 */
public class EventLog {
    private val text = StringBuilder()
    private val message = StringBuilder()
    private val ends = ArrayList<Failure>()

    /** One event other than a payload, named by the test. */
    public fun event(name: String) {
        text.append(name).append(';')
    }

    /** A payload piece read in place: [bytes] from position to limit (consumed). [mark] `EndOfMessage` ends the message. */
    public fun piece(
        bytes: ReadBuffer,
        mark: Mark,
    ) {
        while (bytes.hasRemaining()) {
            val b = bytes.readByte().toInt() and 0xff
            message.append(HEX[b ushr 4]).append(HEX[b and 0xf])
        }
        if (mark == Mark.EndOfMessage) {
            text.append("message(").append(message).append(");")
            message.clear()
        }
    }

    /** A payload piece kept zero-copy: read like [piece], then released, as a consumer does when it is done. */
    public fun piece(
        kept: ByteSegments,
        mark: Mark,
    ) {
        kept.forEachRunInPlace { piece(it, Mark.None) }
        piece(ReadBuffer.EMPTY_BUFFER, mark)
        kept.close()
    }

    /** The end the machine reported. */
    public fun ended(end: Failure) {
        ends.add(end)
        text.append("end(").append(end).append(");")
    }

    /** How many ends were reported. */
    public val endCount: Int get() = ends.size

    /** The last end reported. Throws when none was. */
    public val lastEnd: Failure get() = ends.last()

    /** Everything reported so far, a message still open shown as `partial(…)`. */
    public fun transcript(): String = if (message.isEmpty()) text.toString() else "${text}partial($message);"

    private companion object {
        val HEX = "0123456789abcdef".toCharArray()
    }
}
