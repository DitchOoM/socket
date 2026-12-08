package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/** Metadata by index over borrowed bytes (headers, trailers, gRPC `-bin` values), valid until the call that handed it returns. */
@ExperimentalSansIoApi
public interface Fields {
    public val size: Int

    public fun name(index: Int): FieldName

    public fun value(index: Int): ReadBuffer

    public companion object {
        /** No fields. */
        public val Empty: Fields =
            object : Fields {
                override val size: Int get() = 0

                override fun name(index: Int): FieldName = throw FieldIndexOutOfRange(index, 0)

                override fun value(index: Int): ReadBuffer = throw FieldIndexOutOfRange(index, 0)

                override fun toString(): String = "Fields.Empty"
            }
    }
}

/** Adds fields, text or binary. */
@ExperimentalSansIoApi
public interface FieldsWriter {
    public fun add(
        name: FieldName,
        value: CharSequence,
    )

    public fun addBinary(
        name: FieldName,
        value: ReadBuffer,
    )
}

/** A field's name, as the protocol spells it. */
@ExperimentalSansIoApi
@JvmInline
public value class FieldName(
    public val text: String,
)

/** [Fields.name] or [Fields.value] was asked for [index] of fields that hold [size]. */
@ExperimentalSansIoApi
public class FieldIndexOutOfRange(
    public val index: Int,
    public val size: Int,
) : IndexOutOfBoundsException()
