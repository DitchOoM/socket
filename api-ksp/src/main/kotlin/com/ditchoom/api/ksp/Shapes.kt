package com.ditchoom.api.ksp

import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeReference
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier

/** The five shapes a call has, whatever the protocol (gRPC's closed set). A front end says which one its annotation is. */
public enum class CallShape(
    /** Whether the method takes a block that sends, receives, or both. */
    public val takesBlock: Boolean,
) {
    /** A message goes and nothing comes back but a receipt. */
    OneWay(false),

    /** A question and one answer. */
    Unary(false),

    /** One question, many answers, read inside a block. */
    ServerStream(true),

    /** Many messages sent from a block, one answer. */
    ClientStream(true),

    /** Messages both ways inside a block. */
    TwoWay(true),
}

/** How a method is called: it suspends until the end, or it returns a handle at once. */
public enum class CallForm {
    /** `suspend fun`: waits for the end. */
    Suspending,

    /** `fun ...: SomeHandle`: returns at once; the caller watches the handle. */
    Handle,
}

/** The block of a streaming method: `suspend Receiver.() -> R`. */
public class BlockParameter(
    public val parameter: KSValueParameter,
    /** `Receiver` of the block: what the block reads and sends with. */
    public val receiver: KSType,
    /** `R`, the block's result. */
    public val result: KSType,
)

/** What a method is, as far as every protocol agrees: its shape, its form and, for a stream, its block. */
public class CallSignature(
    public val declaration: KSFunctionDeclaration,
    public val shape: CallShape,
    public val form: CallForm,
    public val block: BlockParameter?,
)

/**
 * Checks a method against the [shape] the front end's annotation says it is and reports what is wrong at the method or the
 * parameter: a shape with a block must take `suspend Receiver.() -> R` as its last parameter, a shape without one must not, a
 * suspending method cannot also return a handle form. Answers null when something was reported. [blockHint] is the front end's own
 * words for the receiver, for the message (`suspend Incoming<Reading>.() -> R`).
 */
public fun signatureOf(
    fn: KSFunctionDeclaration,
    shape: CallShape,
    diagnostics: Diagnostics,
    blockHint: String,
): CallSignature? {
    val name = fn.simpleName.asString()
    val form = if (Modifier.SUSPEND in fn.modifiers) CallForm.Suspending else CallForm.Handle
    val last = fn.parameters.lastOrNull()
    val lastType = last?.type?.resolve()
    val isBlock = lastType != null && lastType.isFunctionType && lastType.isSuspendFunctionType && (last.type.hasReceiverMarker() || lastType.hasReceiver())
    if (shape.takesBlock && !isBlock) {
        diagnostics.error("$name must take a block as its last parameter: $blockHint", last ?: fn)
        return null
    }
    if (!shape.takesBlock && isBlock && last != null) {
        diagnostics.error("$name is a $shape call: it takes no block (${last.name?.asString()} is a function)", last)
        return null
    }
    if (shape.takesBlock && form == CallForm.Handle) {
        diagnostics.error("$name takes a block, so it must be a suspend function: the block runs inside the call", fn)
        return null
    }
    val block =
        if (last != null && lastType != null && isBlock) {
            val args = lastType.arguments.mapNotNull { it.type?.resolve() }
            BlockParameter(last, args.first(), args.last())
        } else {
            null
        }
    return CallSignature(fn, shape, form, block)
}

// KSP puts the marker on the written type (the reference) or on the resolved type, depending on the analysis; either says it has a receiver.
private fun KSTypeReference.hasReceiverMarker(): Boolean =
    annotations.any { a ->
        a.annotationType
            .resolve()
            .declaration.qualifiedName
            ?.asString() == "kotlin.ExtensionFunctionType"
    }

// `suspend Receiver.() -> R` is a Function1<Receiver, R> that is suspend and has @ExtensionFunctionType.
private fun KSType.hasReceiver(): Boolean =
    annotations.any { a ->
        a.annotationType
            .resolve()
            .declaration.qualifiedName
            ?.asString() == "kotlin.ExtensionFunctionType"
    }
