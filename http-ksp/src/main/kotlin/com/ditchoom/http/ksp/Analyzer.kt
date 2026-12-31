package com.ditchoom.http.ksp

import com.ditchoom.api.ksp.BuiltInCodecs
import com.ditchoom.api.ksp.CodecLookup
import com.ditchoom.api.ksp.CodecLookupResult
import com.ditchoom.api.ksp.CodecRef
import com.ditchoom.api.ksp.Diagnostics
import com.ditchoom.api.ksp.PartLookup
import com.ditchoom.api.ksp.PartPolicy
import com.ditchoom.api.ksp.PartRule
import com.ditchoom.api.ksp.partRuleOf
import com.google.devtools.ksp.isAbstract
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier

/** The only annotation package the processor reads. */
private const val API_PACKAGE = "com.ditchoom.http.api"

private const val HTTP_RESPONSE = "com.ditchoom.http.client.HttpResponse"

private const val CALL_TRACKING = "com.ditchoom.http.client.CallTracking"

private val methodAnnotations = listOf("Get", "Post", "Put", "Delete", "Patch", "Head", "Options")

/** Every HTTP method annotation's qualified name, what the processor looks symbols up by. */
internal val methodAnnotationNames: List<String> = methodAnnotations.map { "$API_PACKAGE.$it" }

/** The parameter annotations that place a value in the request. */
private val parameterAnnotations = setOf("Path", "Query", "Header")

/** A request field the connection writes itself. */
private val reservedFields = setOf("host", "content-length", "transfer-encoding", "connection", "keep-alive")

/** The path and a query value are escaped by the exchange, so text may hold any character; a Boolean or Double is written as text. */
private val httpParts = PartPolicy(separatorsInText = true, displayScalars = true)

private const val TCHARS = "!#$%&'*+-.^_`|~"

internal fun isToken(text: String): Boolean = text.isNotEmpty() && text.all { it.isLetterOrDigit() && it.code < 0x80 || it in TCHARS }

/** Octets a request target may hold literally (RFC 3986, no `#`, no whitespace). */
private fun isTargetLiteral(c: Char): Boolean = c.code in 0x21..0x7E && c !in "\"<>\\^`{|}#"

/**
 * Reads one interface into an [ApiModel], reporting every problem at the declaration it is about. Answers null when
 * there was any: nothing is generated for an interface the processor refused.
 */
internal class Analyzer(
    private val resolver: Resolver,
    private val logger: KSPLogger,
    private val diagnostics: Diagnostics,
) {
    private var failed = false
    private lateinit var iface: KSClassDeclaration
    private val readBuffer = resolver.getClassDeclarationByName(resolver.getKSNameFromString("com.ditchoom.buffer.ReadBuffer"))

    /** Whether a type of the interface does not resolve yet (another processor's output): process it next round. */
    fun needsAnotherRound(api: KSClassDeclaration): Boolean =
        api.getAllFunctions().any { fn ->
            fn.returnType?.resolve()?.isError == true || fn.parameters.any { it.type.resolve().isError }
        }

    fun analyze(api: KSClassDeclaration): ApiModel? {
        failed = false
        iface = api
        if (api.classKind != ClassKind.INTERFACE) {
            error(
                "HTTP method annotations belong on the functions of an interface; ${api.simpleName.asString()} is a ${api.classKind}",
                api,
            )
            return null
        }
        if (api.typeParameters.isNotEmpty()) error("a generated API interface cannot have type parameters", api)
        if (api.parentDeclaration != null) error("a generated API interface must be top level", api)
        val methods = mutableListOf<MethodModel>()
        for (fn in api.getAllFunctions()) {
            val name = fn.simpleName.asString()
            if (name == "equals" || name == "hashCode" || name == "toString") continue
            if (!fn.isAbstract) continue
            method(fn)?.let(methods::add)
        }
        api.getAllProperties().filter { it.isAbstract() }.forEach {
            error("an API interface has methods only; ${it.simpleName.asString()} is a property", it)
        }
        return if (failed) null else ApiModel(api, methods)
    }

    private fun method(fn: KSFunctionDeclaration): MethodModel? {
        val found = fn.annotations.filter { it.isMethodAnnotation() }.toList()
        if (found.isEmpty()) {
            error(
                "${fn.simpleName.asString()} has no HTTP method annotation (@Get, @Post, …): every abstract function of an API is a call",
                fn,
            )
            return null
        }
        if (found.size > 1) {
            error("${fn.simpleName.asString()} has ${found.size} HTTP method annotations; it needs exactly one", fn)
            return null
        }
        val annotation = found.single()
        val short = annotation.shortName.asString()
        if (Modifier.SUSPEND !in fn.modifiers) {
            error("${fn.simpleName.asString()} must be a suspend function (a call suspends until its answer)", fn)
            return null
        }
        val lentReader = fn.parameters.firstOrNull { isLentReader(it) }
        if (fn.typeParameters.isNotEmpty() && (lentReader == null || fn.typeParameters.size > 1)) {
            error(
                "${fn.simpleName.asString()} cannot have type parameters: its codec is chosen when the API is processed " +
                    "(the one exception is the T of a `suspend HttpResponse.() -> T` reader)",
                fn,
            )
        }
        val path = annotation.string("path")
        // The wire token is the registered method's upper-case name: `Get` is GET.
        val token = short.uppercase()
        val template = template(path, fn) ?: return null
        val parameters = mutableListOf<ParameterModel>()
        var body: BodyModel? = null
        var stream: KSValueParameter? = null
        var track: KSValueParameter? = null
        for (p in fn.parameters) {
            val placed = parameter(p)
            when {
                placed == null && isLentReader(p) -> {
                    if (stream !=
                        null
                    ) {
                        error("only one `suspend HttpResponse.() -> T` reader per method: the content is read by one block", p)
                    }
                    stream = p
                }
                placed == null && isTracking(p) -> {
                    if (track != null) error("only one CallTracking per method: one value has all three callbacks", p)
                    if (p.type.resolve().isMarkedNullable) {
                        error("a CallTracking cannot be null: `${p.name?.asString()}: CallTracking = CallTracking.Default` tells nobody", p)
                    }
                    track = p
                }
                placed == null && isFlowCollector(p) ->
                    error(
                        "a FlowCollector content handler is gone: take `read: suspend HttpResponse.() -> T` and return HttpResult<T>; " +
                            "the block reads the content in place (body.readEach { })",
                        p,
                    )
                placed == null && isBody(p) -> {
                    if (body != null) error("only one @Body per method", p)
                    val codec = codec(p.type.resolve(), p, encoding = true, param = p) ?: continue
                    body = BodyModel(p, codec)
                }
                placed != null -> parameters.add(placed)
                else ->
                    error(
                        "${p.name?.asString()} has no @Path, @Query, @Header or @Body (and is no `suspend HttpResponse.() -> T` reader and no CallTracking)",
                        p,
                    )
            }
        }
        if (body != null && (token == "GET" || token == "HEAD")) error("a $token request has no body", fn)
        checkHoles(template, parameters, fn)
        val returns = if (stream != null) lentReturn(fn, stream) ?: return null else returnOf(fn) ?: return null
        if (token == "HEAD" &&
            returns.codec !is Codec.Discard
        ) {
            error("a HEAD response has no content: return Outcome<Unit, Failure>, HttpResult<Unit> or HttpResultOr<Unit, E>", fn)
        }
        if (stream != null && token == "HEAD") error("a HEAD response has no content to read", stream)
        val safe =
            replayOf(fn) ?: (body == null && (token == "GET" || token == "HEAD" || token == "OPTIONS"))
        val fields = staticFields(fn)
        return MethodModel(fn, token, template, parameters, body, stream, track, returns, safe, fields)
    }

    /** One of our HTTP method annotations, by package and name; another library's `@GET` is not one. */
    private fun KSAnnotation.isMethodAnnotation(): Boolean {
        val short = shortName.asString()
        return packageName() == API_PACKAGE && short in methodAnnotations
    }

    private fun template(
        path: String,
        at: KSNode,
    ): List<TemplatePart>? {
        val text = if (path.startsWith("/")) path else "/$path"
        if (path.startsWith("http:") || path.startsWith("https:") || path.startsWith("//")) {
            error("\"$path\": a path is relative to the client's origin; an absolute URL is a different Http", at)
            return null
        }
        val parts = mutableListOf<TemplatePart>()
        var i = 0
        val literal = StringBuilder()
        while (i < text.length) {
            val c = text[i]
            if (c == '{') {
                val close = text.indexOf('}', i)
                val name = if (close < 0) "" else text.substring(i + 1, close)
                if (close < 0 || name.isEmpty() || !name.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                    error("\"$path\": a hole is {name}, a name of letters, digits, '_' or '-'", at)
                    return null
                }
                if (text.indexOf('?').let { it in 0 until i }) {
                    error("\"$path\": a {hole} in the query part; use @Query", at)
                    return null
                }
                if (literal.isNotEmpty()) parts.add(TemplatePart.Literal(literal.toString()))
                literal.setLength(0)
                parts.add(TemplatePart.Hole(name))
                i = close + 1
                continue
            }
            if (!isTargetLiteral(c)) {
                error("\"$path\": '$c' at $i cannot appear in a request target; percent-encode it", at)
                return null
            }
            if (c == '%' && (i + 2 >= text.length || !text[i + 1].isHex() || !text[i + 2].isHex())) {
                error("\"$path\": '%' at $i does not start a percent-encoded octet", at)
                return null
            }
            literal.append(c)
            i++
        }
        if (literal.isNotEmpty()) parts.add(TemplatePart.Literal(literal.toString()))
        return parts
    }

    private fun checkHoles(
        template: List<TemplatePart>,
        parameters: List<ParameterModel>,
        at: KSNode,
    ) {
        val holes = template.filterIsInstance<TemplatePart.Hole>().map { it.name }
        holes
            .groupBy { it }
            .filter { it.value.size > 1 }
            .keys
            .forEach { error("{$it} appears more than once in the path", at) }
        val paths = parameters.filter { it.place == Place.Path || it.place == Place.RawPath }
        for (p in paths) if (p.name !in holes) error("@Path(\"${p.name}\") has no {${p.name}} in the path", p.parameter)
        for (h in holes) {
            val n = paths.count { it.name == h }
            if (n == 0) error("{$h} in the path has no @Path parameter", at)
            if (n > 1) error("{$h} has $n @Path parameters", at)
        }
    }

    /** The old `FlowCollector<...>` content handler, unannotated: refused with the way to the new form. */
    private fun isFlowCollector(p: KSValueParameter): Boolean {
        if (p.annotations.any { a -> a.packageName() == API_PACKAGE }) return false
        return p.type
            .resolve()
            .declaration.qualifiedName
            ?.asString() == "kotlinx.coroutines.flow.FlowCollector"
    }

    /**
     * `suspend HttpResponse.() -> T`, unannotated: the block a 2xx is lent to. KSP gives it as `suspend (HttpResponse) -> T`: the receiver
     * marker of a function type is not in what it reports, so a block with a plain `HttpResponse` parameter is read the same way.
     */
    private fun isLentReader(p: KSValueParameter): Boolean {
        if (p.annotations.any { a -> a.packageName() == API_PACKAGE }) return false
        val type = p.type.resolve()
        if (!type.isSuspendFunctionType) return false
        val arguments = type.arguments.map { it.type?.resolve() }
        return arguments.size == 2 && arguments[0]?.declaration?.qualifiedName?.asString() == HTTP_RESPONSE
    }

    /** `CallTracking`, unannotated: who is told what the call does. */
    private fun isTracking(p: KSValueParameter): Boolean {
        if (p.annotations.any { a -> a.packageName() == API_PACKAGE }) return false
        return p.type
            .resolve()
            .declaration.qualifiedName
            ?.asString() == CALL_TRACKING
    }

    /** The return of a method that lends its answer to a block: `HttpResult<T>` where `T` is what the block answers. */
    private fun lentReturn(
        fn: KSFunctionDeclaration,
        reader: KSValueParameter,
    ): ReturnModel? {
        val declared = fn.returnType?.resolve()
        val answer =
            reader.type
                .resolve()
                .arguments[1]
                .type
                ?.resolve()
        val returned =
            declared
                ?.takeIf { it.declaration.qualifiedName?.asString() == "com.ditchoom.http.api.HttpResult" }
                ?.arguments
                ?.singleOrNull()
                ?.type
                ?.resolve()
        if (answer == null || returned == null || returned != answer || returned.declaration !is KSTypeParameter) {
            error(
                "${fn.simpleName.asString()} reads its answer in ${reader.name?.asString()}: it is `fun <T> ...(read: suspend HttpResponse.() -> T): HttpResult<T>`",
                fn,
            )
            return null
        }
        return ReturnModel(answer, Codec.Discard, ReturnShape.Plain, false)
    }

    private fun isBody(p: KSValueParameter): Boolean =
        p.annotations.any { a -> a.shortName.asString() == "Body" && a.packageName() == API_PACKAGE }

    /** Where the parameter's value goes, or null when no annotation of ours places it. */
    private fun parameter(p: KSValueParameter): ParameterModel? {
        val a =
            p.annotations.firstOrNull { a -> a.packageName() == API_PACKAGE && a.shortName.asString() in parameterAnnotations }
                ?: return null
        val short = a.shortName.asString()
        val given = a.stringOrNull("name").orEmpty()
        val name = given.ifEmpty { p.name?.asString().orEmpty() }
        val type = p.type.resolve()
        val nullable = type.isMarkedNullable
        val (found, repeated) = scalarOf(type.makeNotNullable(), p, allowRepeated = short == "Query") ?: return null
        val (scalar, rule) = found
        val place =
            when (short) {
                "Path" -> {
                    if (nullable) error("a @Path value cannot be null: the path has no way to leave it out", p)
                    if (a.enumName("encoding") == "Raw") Place.RawPath else Place.Path
                }
                "Query" -> Place.Query
                else -> {
                    if (!isToken(name)) error("\"$name\" is not a field name", p)
                    if (name.lowercase() in reservedFields) error("\"$name\" is a field the connection writes itself", p)
                    Place.Header
                }
            }
        if (nullable) note("${p.name?.asString()}: a null value is left out of the request", p)
        return ParameterModel(p, place, name, scalar, rule, nullable, repeated)
    }

    private fun scalarOf(
        type: KSType,
        at: KSNode,
        allowRepeated: Boolean,
    ): Pair<Pair<Scalar, PartRule>, Boolean>? {
        val q = type.declaration.qualifiedName?.asString()
        val element =
            when (q) {
                "kotlin.collections.List", "kotlin.collections.Set", "kotlin.collections.Collection", "kotlin.collections.Iterable",
                "kotlin.Array",
                ->
                    type.arguments
                        .firstOrNull()
                        ?.type
                        ?.resolve()
                else -> null
            }
        if (element != null) {
            if (!allowRepeated) {
                error("a collection repeats only a @Query parameter", at)
                return null
            }
            if (element.isMarkedNullable) error("a repeated @Query element cannot be null", at)
            val s = scalarOf(element, at, allowRepeated = false) ?: return null
            return s.first to true
        }
        val rule =
            when (val found = partRuleOf(type, httpParts)) {
                is PartLookup.Found -> found.rule
                is PartLookup.Refused -> {
                    error(
                        "$q cannot be written as a path, query or field value: use String, a whole number, Boolean, Double, Float, Char, " +
                            "an enum, or a value class around one of them",
                        at,
                    )
                    return null
                }
            }
        val scalar =
            when (rule) {
                is PartRule.Decimal -> Scalar.Integer
                is PartRule.Text -> Scalar.Text
                is PartRule.EnumName -> Scalar.Enum
                is PartRule.Display -> Scalar.Other
                is PartRule.Levels -> throw IllegalStateException("the HTTP rule has no composite part")
            }
        return (scalar to rule) to false
    }

    private fun returnOf(fn: KSFunctionDeclaration): ReturnModel? {
        val declared = fn.returnType?.resolve() ?: return null
        val q = declared.declaration.qualifiedName?.asString()
        val foreign =
            mapOf(
                "retrofit2.Call" to "Call<T>",
                "retrofit2.Response" to "Response<T>",
                "kotlinx.coroutines.flow.Flow" to "Flow<T>",
                "kotlinx.coroutines.Deferred" to "Deferred<T>",
            )
        foreign[q]?.let {
            error(
                "${fn.simpleName.asString()} returns $it: a generated method returns Outcome<T, Failure>",
                fn,
            )
            return null
        }
        val shape: ReturnShape
        val value: KSType
        when (q) {
            "com.ditchoom.http.api.HttpResult" -> {
                shape = ReturnShape.Result
                value = declared.arguments
                    .firstOrNull()
                    ?.type
                    ?.resolve() ?: return null
            }
            "com.ditchoom.http.api.HttpResultOr" -> {
                value = declared.arguments
                    .firstOrNull()
                    ?.type
                    ?.resolve() ?: return null
                val error =
                    declared.arguments
                        .getOrNull(1)
                        ?.type
                        ?.resolve() ?: return null
                shape = ReturnShape.ResultOr(error, declaredCases(error, fn) ?: return null)
            }
            else -> {
                shape = ReturnShape.Plain
                value =
                    resultValue(declared) ?: run {
                        error(
                            "${fn.simpleName.asString()} returns $declared: a generated method returns Outcome<$declared, Failure>, HttpResult<T> or HttpResultOr<T, E>",
                            fn,
                        )
                        return null
                    }
            }
        }
        if (value.isMarkedNullable) {
            error("${fn.simpleName.asString()} returns a nullable type: a call answers a value or a typed failure, never null", fn)
            return null
        }
        val withHead = shape !is ReturnShape.Plain && value.declaration.qualifiedName?.asString() == "com.ditchoom.http.api.WithHead"
        val content =
            if (withHead) {
                value.arguments
                    .firstOrNull()
                    ?.type
                    ?.resolve() ?: return null
            } else {
                value
            }
        if (content.isMarkedNullable) {
            error("${fn.simpleName.asString()} returns a nullable type: a call answers a value or a typed failure, never null", fn)
            return null
        }
        val codec = codec(content, fn, encoding = false) ?: return null
        return ReturnModel(content, codec, shape, withHead)
    }

    /**
     * The cases of the declared error type [type]: a sealed type whose every case has a `@StatusCode`: an object (the status alone),
     * or a class or sealed type read from the content. Reported at the method when the type does not say a status for each case.
     */
    private fun declaredCases(
        type: KSType,
        at: KSFunctionDeclaration,
    ): List<DeclaredCase>? {
        val declaration = type.declaration as? KSClassDeclaration
        if (declaration == null || Modifier.SEALED !in declaration.modifiers) {
            error(
                "${type.declaration.simpleName.asString()} is the error type of ${at.simpleName.asString()}: it must be a sealed type whose cases carry @StatusCode",
                at,
            )
            return null
        }
        val cases = mutableListOf<DeclaredCase>()
        var ok = true
        for (case in declaration.getSealedSubclasses()) {
            val code =
                case.annotations
                    .firstOrNull { it.qualified() == "com.ditchoom.http.api.StatusCode" }
                    ?.arguments
                    ?.firstOrNull { it.name?.asString() == "code" }
                    ?.value as? Int
            val name = case.simpleName.asString()
            when {
                code == null -> {
                    error(
                        "$name has no @StatusCode: every case of ${declaration.simpleName.asString()} stands for one status (error type of ${at.simpleName.asString()})",
                        at,
                    )
                    ok = false
                }
                case.classKind == ClassKind.OBJECT -> cases.add(DeclaredCase(case, code, null))
                else -> {
                    // A class or a sealed type: its content is read, with the codec any other type gets (parameter, interface, type).
                    val read = codec(case.asStarProjectedType(), case, encoding = false)
                    if (read == null) ok = false else cases.add(DeclaredCase(case, code, read))
                }
            }
        }
        if (cases.isEmpty() && ok) {
            error("${declaration.simpleName.asString()} has no cases: nothing it could declare", at)
            return null
        }
        return if (ok) cases else null
    }

    /** `T` of `Outcome<T, F>`, or of an alias of it; null for any other type. */
    private fun resultValue(type: KSType): KSType? {
        val d = type.declaration
        if (d is KSTypeAlias) return resultValue(d.type.resolve())
        if (d.qualifiedName?.asString() != "com.ditchoom.outcome.Outcome" || type.isMarkedNullable) return null
        return type.arguments
            .firstOrNull()
            ?.type
            ?.resolve()
    }

    /**
     * The codec for [type]. The shared lookup comes first: a codec named on the parameter, on this interface, or on the type, then buffer-codec's
     * own for a `@ProtocolMessage` or `@Packed` type, then what HTTP reads and writes without one: raw bytes, text, nothing, or JSON for a
     * kotlinx-serialization type.
     */
    private fun codec(
        type: KSType,
        at: KSNode,
        encoding: Boolean,
        param: KSAnnotated? = null,
    ): Codec? {
        val q = type.declaration.qualifiedName?.asString()
        if (type.isMarkedNullable) {
            error("a body cannot be null", at)
            return null
        }
        if (q == "kotlin.Unit") {
            return if (encoding) {
                error("a @Body of Unit sends nothing: drop the parameter", at)
                null
            } else {
                Codec.Discard
            }
        }
        val lookup = CodecLookup(diagnostics, BuiltInCodecs(::builtin), ::missingCodec)
        return when (val found = lookup.find(type, param, iface, at)) {
            is CodecLookupResult.Missing -> {
                failed = true
                null
            }
            is CodecLookupResult.Found ->
                when (val c = found.codec) {
                    is CodecRef.BuiltIn -> {
                        val codec = c.what as Codec
                        if (codec is Codec.Json &&
                            resolver.getClassDeclarationByName(resolver.getKSNameFromString("com.ditchoom.http.json.JsonBody")) == null
                        ) {
                            error("$q is a kotlinx-serialization type: add com.ditchoom:http-json to use JSON bodies", at)
                            null
                        } else {
                            codec
                        }
                    }
                    else -> {
                        error(
                            "$q has a buffer-codec codec, and a body is not read with one yet: use a String, a ReadBuffer or a @Serializable type",
                            at,
                        )
                        null
                    }
                }
        }
    }

    private fun builtin(type: KSType): Any? {
        val q = type.declaration.qualifiedName?.asString()
        return when {
            q == "kotlin.String" -> Codec.Text
            q == "com.ditchoom.buffer.ReadBuffer" ||
                (
                    readBuffer != null &&
                        readBuffer.asStarProjectedType().isAssignableFrom(type) &&
                        q?.startsWith("com.ditchoom.buffer.") == true
                ) ->
                Codec.Bytes
            serializable(type) -> Codec.Json(type)
            else -> null
        }
    }

    private fun missingCodec(type: KSType): String {
        val q = type.declaration.qualifiedName?.asString()
        return "no codec for $q: a body is a ReadBuffer (raw bytes), a String (UTF-8 text), Unit (no content) or a " +
            "@Serializable type (JSON through com.ditchoom:http-json)"
    }

    private fun serializable(type: KSType): Boolean {
        val d = type.declaration
        val q = d.qualifiedName?.asString() ?: return false
        if (q in builtinSerializable) return true
        if (q in collections) return type.arguments.all { arg -> arg.type?.resolve()?.let { serializable(it.makeNotNullable()) } ?: false }
        if (d is KSClassDeclaration && d.classKind == ClassKind.ENUM_CLASS) return true
        return d.annotations.any { it.qualified() == "kotlinx.serialization.Serializable" }
    }

    private fun replayOf(fn: KSFunctionDeclaration): Boolean? {
        val a = fn.annotations.firstOrNull { it.qualified() == "com.ditchoom.http.api.Replay" } ?: return null
        return a.enumName("safety") == "Safe"
    }

    private fun staticFields(fn: KSFunctionDeclaration): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()

        fun add(
            name: String,
            value: String,
        ) {
            when {
                !isToken(name) -> error("\"$name\" is not a field name", fn)
                name.lowercase() in reservedFields -> error("\"$name\" is a field the connection writes itself", fn)
                value != value.trim() || value.any { it.code < 0x20 && it != '\t' || it.code == 0x7F || it.code > 0xFF } ->
                    error("\"$value\" is not a field value", fn)
                else -> out.add(name to value)
            }
        }
        for (a in fn.annotations) {
            val q = a.qualified()
            when {
                q == "com.ditchoom.http.api.StaticHeader" -> add(a.string("name"), a.string("value"))
                q == "com.ditchoom.http.api.StaticHeader.Container" ->
                    (a.arguments.firstOrNull()?.value as? List<*>)?.filterIsInstance<KSAnnotation>()?.forEach {
                        add(
                            it.string("name"),
                            it.string("value"),
                        )
                    }
            }
        }
        return out
    }

    private fun error(
        message: String,
        at: KSNode,
    ) {
        failed = true
        logger.error("http-ksp: $message", at)
    }

    private fun note(
        message: String,
        at: KSNode,
    ) = logger.info("http-ksp: $message", at)

    private companion object {
        val builtinSerializable =
            setOf(
                "kotlin.String",
                "kotlin.Int",
                "kotlin.Long",
                "kotlin.Short",
                "kotlin.Byte",
                "kotlin.Boolean",
                "kotlin.Double",
                "kotlin.Float",
                "kotlin.Char",
                "kotlinx.serialization.json.JsonElement",
                "kotlinx.serialization.json.JsonObject",
                "kotlinx.serialization.json.JsonArray",
            )
        val collections =
            setOf("kotlin.collections.List", "kotlin.collections.Set", "kotlin.collections.Map", "kotlin.collections.Collection")
    }
}

private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

internal fun KSAnnotation.qualified(): String =
    annotationType
        .resolve()
        .declaration.qualifiedName
        ?.asString()
        .orEmpty()

internal fun KSAnnotation.packageName(): String =
    annotationType
        .resolve()
        .declaration.packageName
        .asString()

private fun KSAnnotation.argument(name: String): Any? =
    arguments.firstOrNull { it.name?.asString() == name }?.value ?: defaultArguments.firstOrNull { it.name?.asString() == name }?.value

private fun KSAnnotation.string(name: String): String = argument(name)?.toString().orEmpty()

private fun KSAnnotation.stringOrNull(name: String): String? = argument(name)?.toString()

/** An enum argument's entry name, whether KSP hands it as a type or as the entry's declaration. */
private fun KSAnnotation.enumName(name: String): String =
    when (val v = argument(name)) {
        is KSType -> v.declaration.simpleName.asString()
        is KSClassDeclaration -> v.simpleName.asString()
        null -> ""
        else -> v.toString().substringAfterLast('.')
    }
