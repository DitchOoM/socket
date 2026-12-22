package com.ditchoom.http.ksp

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter

/** One annotated interface, checked: what the generator needs and nothing it must look up again. */
internal class ApiModel(
    val declaration: KSClassDeclaration,
    val methods: List<MethodModel>,
)

/** One method of an API. */
internal class MethodModel(
    val declaration: KSFunctionDeclaration,
    /** The request method token (`GET`, `OPTIONS`). */
    val method: String,
    /** The target, as literal runs and `{name}` holes in order. */
    val template: List<TemplatePart>,
    val parameters: List<ParameterModel>,
    val body: BodyModel?,
    /** The `FlowCollector<ReadBuffer>` parameter the response's content streams to, or null for a decoded answer. */
    val stream: KSValueParameter?,
    val returns: ReturnModel,
    val replay: Replay,
    val staticFields: List<Pair<String, String>>,
)

internal sealed interface TemplatePart {
    class Literal(
        val text: String,
    ) : TemplatePart

    class Hole(
        val name: String,
    ) : TemplatePart
}

/** Whether the call may be sent again after a lost answer. */
internal enum class Replay { Safe, Unsafe }

/** How many values a parameter writes: a null leaves it out of the request, a List, Set, Iterable or Array writes one query parameter per element. */
internal enum class Shape { One, OptionalOne, Many, OptionalMany }

/** How a value reaches the request. */
internal enum class Place { Path, RawPath, Query, Header }

/** How a value is written as text. */
internal enum class Scalar {
    /** A `CharSequence`, written as is. */
    Text,

    /** A whole number, written in decimal without a string. */
    Integer,

    /** Anything else `toString()` writes: Boolean, Double, Float, Char. */
    Other,

    /** An enum, by its `name`. */
    Enum,
}

internal class ParameterModel(
    val parameter: KSValueParameter,
    val place: Place,
    /** The path hole, query parameter or field name. */
    val name: String,
    val scalar: Scalar,
    val shape: Shape,
)

/** A [Body] parameter and its codec. */
internal class BodyModel(
    val parameter: KSValueParameter,
    val codec: Codec,
)

/** What the method returns: the value type of its `Outcome`, decoded by [codec]. */
internal class ReturnModel(
    val type: KSType,
    val codec: Codec,
)

/** A codec chosen when the API is processed, never at run time. */
internal sealed interface Codec {
    /** `ReadBuffer`: raw bytes, copied once into a buffer the caller owns. */
    object Bytes : Codec

    /** `String`: UTF-8 text. */
    object Text : Codec

    /** `Unit`: the content is read and dropped. */
    object Discard : Codec

    /** A kotlinx-serialization type, as JSON through `:http-json`. */
    class Json(
        val type: KSType,
    ) : Codec
}
