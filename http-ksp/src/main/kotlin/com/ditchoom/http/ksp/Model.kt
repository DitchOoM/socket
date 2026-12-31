package com.ditchoom.http.ksp

import com.ditchoom.api.ksp.PartRule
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
    /** The `suspend HttpResponse.() -> T` parameter a 2xx answer is lent to (the method returns `HttpResult<T>`), or null for a decoded answer. */
    val stream: KSValueParameter?,
    /** The `CallTracking` parameter that is told what the call does, or null when the method has none. */
    val track: KSValueParameter?,
    val returns: ReturnModel,
    val safe: Boolean,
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
    /** The shared rule that writes the value as text: whole numbers, text, an enum, or a value class around one. */
    val rule: PartRule,
    /** Null leaves the value out of the request. */
    val nullable: Boolean,
    /** A List, Set, Iterable or Array of scalars: one query parameter per element. */
    val repeated: Boolean,
)

/** A [Body] parameter and its codec. */
internal class BodyModel(
    val parameter: KSValueParameter,
    val codec: Codec,
)

/** What the method returns: the value type of its `Outcome` or result, decoded by [codec]. */
internal class ReturnModel(
    val type: KSType,
    val codec: Codec,
    val shape: ReturnShape = ReturnShape.Plain,
    /** `HttpResult<WithHead<T>>`: the success also holds the response's head. */
    val withHead: Boolean = false,
)

/** The wrapper the method returns its value in. */
internal sealed interface ReturnShape {
    /** `Outcome<T, Failure>`. */
    object Plain : ReturnShape

    /** `HttpResult<T>`. */
    object Result : ReturnShape

    /** `HttpResultOr<T, E>`: [cases] are the declared statuses of `E`: an object each, or a type read from the content. */
    class ResultOr(
        val error: KSType,
        val cases: List<DeclaredCase>,
    ) : ReturnShape
}

/**
 * One case of a declared error type, for [code]. An object stands for the status alone ([codec] is null, the content is ignored);
 * a class or a sealed type is read from the content with [codec], found like the codec of any other type.
 */
internal class DeclaredCase(
    val declaration: KSClassDeclaration,
    val code: Int,
    val codec: Codec?,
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
