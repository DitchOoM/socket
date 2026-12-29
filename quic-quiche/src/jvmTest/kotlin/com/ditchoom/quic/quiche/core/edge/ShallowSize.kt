package com.ditchoom.quic.quiche.core.edge

import java.lang.reflect.Modifier

/** The bytes one object of [type] takes, without what it refers to: with compressed references and a header of 12 bytes. */
internal fun shallowSize(type: Class<*>): Long {
    val unsafe = UNSAFE_CLASS.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val offsetOf = UNSAFE_CLASS.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java)
    var end = HEADER
    var at: Class<*>? = type
    while (at != null) {
        for (field in at.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            val offset = offsetOf.invoke(unsafe, field) as Long
            end = maxOf(end, offset + widthOf(field.type))
        }
        at = at.superclass
    }
    return (end + ALIGN - 1) / ALIGN * ALIGN
}

private fun widthOf(type: Class<*>): Long =
    when (type) {
        java.lang.Long.TYPE, java.lang.Double.TYPE -> 8
        java.lang.Integer.TYPE, java.lang.Float.TYPE -> 4
        java.lang.Short.TYPE, java.lang.Character.TYPE -> 2
        java.lang.Byte.TYPE, java.lang.Boolean.TYPE -> 1
        else -> REFERENCE
    }

private val UNSAFE_CLASS: Class<*> = Class.forName("sun.misc.Unsafe")
private const val HEADER = 12L
private const val REFERENCE = 4L
private const val ALIGN = 8L
