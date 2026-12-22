package com.ditchoom.api.ksp

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier

/** A `@JvmInline value class` around one property: [property] of type [underlying]. */
public class ValueClass(
    public val declaration: KSClassDeclaration,
    public val property: String,
    public val underlying: KSType,
)

/**
 * The value class this type is, or null. Generated code passes such a parameter as it is and reads [ValueClass.property] where it
 * needs the value: nothing is boxed, and a nullable value class (which boxes) is never one.
 */
public fun KSType.valueClass(): ValueClass? {
    if (isMarkedNullable) return null
    val d = declaration as? KSClassDeclaration ?: return null
    if (Modifier.VALUE !in d.modifiers && Modifier.INLINE !in d.modifiers) return null
    val parameter = d.primaryConstructor?.parameters?.singleOrNull() ?: return null
    val name = parameter.name?.asString() ?: return null
    return ValueClass(d, name, parameter.type.resolve())
}
