package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

/**
 * The fields whose values a recording never holds. [Default] is `Authorization`, `Proxy-Authorization`, `Cookie` and `Set-Cookie`; an app
 * adds its own with [with]:
 *
 * ```kotlin
 * @OptIn(RecordsRealBytes::class)
 * fun recorded(recorder: Recorder<FromStart>): HttpSettings =
 *     HttpSettings.Default.withReplay(recorder, secretFields = SecretFields.Default.with(FieldName("x-api-key")))
 * ```
 *
 * A placeholder of the same length stands for the value, in the calls, in what was sent and in what arrived. Its length can be seen, and
 * over HTTP/2 also how long it is in Huffman code, and whether two values were the same. Targets and content are recorded as they are: a
 * token in a query or a body is not hidden by this.
 */
@ExperimentalHttpApi
public class SecretFields private constructor(
    private val names: Set<String>,
) {
    /**
     * These and [name].
     *
     * @throws FieldNotHideable when a connection reads [name] itself (`Host`, `Content-Length`, `Connection` and the like): with a
     *   placeholder there it could not be replayed.
     */
    public fun with(name: FieldName): SecretFields {
        if (name.text.lowercase() in READ_BY_CONNECTIONS) throw FieldNotHideable(name)
        return SecretFields(names + name.text.lowercase())
    }

    internal fun has(name: String): Boolean = name.lowercase() in names

    /** Whether the octets of [b] at `[from, to)` are one of the names, in any case. */
    internal fun has(
        b: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean {
        for (name in names) {
            if (name.length != to - from) continue
            if (name.indices.all { Syntax.lower(b[from + it].toInt() and 0xFF) == name[it].code }) return true
        }
        return false
    }

    override fun toString(): String = "SecretFields(${names.joinToString()})"

    public companion object {
        /** `Authorization`, `Proxy-Authorization`, `Cookie` and `Set-Cookie`. */
        public val Default: SecretFields = SecretFields(setOf("authorization", "proxy-authorization", "cookie", "set-cookie"))

        private val READ_BY_CONNECTIONS =
            setOf(
                "host",
                "content-length",
                "transfer-encoding",
                "connection",
                "proxy-connection",
                "keep-alive",
                "upgrade",
                "te",
                "trailer",
                "expect",
            )
    }
}

/** [SecretFields.with] was given [name], which the connection itself reads. */
@ExperimentalHttpApi
public class FieldNotHideable(
    public val name: FieldName,
) : IllegalArgumentException() {
    override fun toString(): String = "FieldNotHideable(${name.text}: a connection reads it itself, so a recording keeps its value)"
}

/** What stands for the secret fields of one connection in its recording: [Off] nothing, the connection is not recorded. Lane only. */
@ExperimentalHttpApi
public sealed class FieldHiding {
    /** Nothing is hidden. */
    public object Off : FieldHiding()

    /** Hides [fields]. [shown] is what a call says, and what a replay therefore sends. */
    public sealed class On(
        private val fields: SecretFields,
        /** Where the trailers of a call are copied to be shown. */
        internal val memory: BufferFactory,
    ) : FieldHiding() {
        public fun hides(name: String): Boolean = fields.has(name)

        /** Whether the name at `[from, to)` of [b] is hidden, in any case. */
        public fun hides(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): Boolean = fields.has(b, from, to)

        /** What stands for the octets of [value] at `[from, to)`, as long, in ASCII. */
        public abstract fun shown(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String

        /** As [shown], for a value that a call to come sends: what stands for it is remembered. */
        internal abstract fun promised(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String
    }

    /** For HTTP/1.1, which sends a value as it is: as many `x`. */
    public class Plain(
        fields: SecretFields,
        memory: BufferFactory,
    ) : On(fields, memory) {
        override fun shown(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String = "x".repeat(to - from)

        override fun promised(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String = shown(value, from, to)
    }

    /**
     * For HTTP/2: HPACK writes a value in Huffman code when that is shorter, and one it wrote before as an index of its table. So what
     * stands for a value takes as many octets in both forms, is the same for the same value, and another for another.
     */
    public class Compressed(
        fields: SecretFields,
        memory: BufferFactory,
    ) : On(fields, memory) {
        // Grows with the recording: each value is in a call the recording holds, and a recorder that is full takes no more calls.
        private val given = HashMap<String, String>()

        override fun shown(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String = given[textOf(value, from, to)] ?: HuffmanStandIn.of(value, from, to, 0)

        override fun promised(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String = given.getOrPut(textOf(value, from, to)) { HuffmanStandIn.of(value, from, to, given.size + 1) }

        private fun textOf(
            value: ReadBuffer,
            from: Int,
            to: Int,
        ): String = latin1Of(value, from, to)
    }
}

/** What a call's value says in its recording: the value, or what stands for it. */
@OptIn(ExperimentalSansIoApi::class)
internal fun FieldHiding.describe(
    into: CallBuilder,
    fields: Fields,
    index: Int,
) {
    val name = fields.name(index).text
    val value = fields.value(index)
    into.text(name).text(
        if (this is FieldHiding.On && hides(name)) promised(value, value.position(), value.limit()) else value.readText(value.remaining()),
    )
}

/** Gives [read] the [fields] as a recording has them: themselves when none is hidden, else a copy that is given back after. */
internal inline fun FieldHiding.shown(
    fields: Fields,
    read: (Fields) -> Unit,
) {
    if (this !is FieldHiding.On || (0 until fields.size).none { hides(fields.name(it).text) }) return read(fields)
    val copy = FieldList(memory)
    try {
        for (i in 0 until fields.size) {
            val value = fields.value(i)
            if (hides(fields.name(i).text)) {
                copy.add(fields.name(i), promised(value, value.position(), value.limit()))
            } else {
                copy.addBinary(fields.name(i), value)
            }
        }
        read(copy)
    } finally {
        copy.release()
    }
}
