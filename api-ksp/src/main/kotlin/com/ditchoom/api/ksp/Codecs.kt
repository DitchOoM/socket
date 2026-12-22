package com.ditchoom.api.ksp

import com.ditchoom.buffer.codec.processor.ProcessorSupportApi
import com.ditchoom.buffer.codec.processor.UseCodecLookup
import com.ditchoom.buffer.codec.processor.UseCodecSite
import com.ditchoom.buffer.codec.processor.generatedCodecName
import com.ditchoom.buffer.codec.processor.isPacked
import com.ditchoom.buffer.codec.processor.isProtocolMessage
import com.ditchoom.buffer.codec.processor.lookupUseCodec
import com.ditchoom.outcome.Value
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSType
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.ksp.toClassName

/** The codec a value is read and written with, found when the API is processed and never at run time. */
public sealed interface CodecRef {
    /** The type this codec is for. */
    public val type: KSType

    /** Where the codec was named: on the parameter, on the interface, or on the type. [codec] is the `object`. */
    @Value
    public class Named(
        override val type: KSType,
        public val codec: KSClassDeclaration,
        public val source: CodecSite,
    ) : CodecRef {
        /** The object, to call as `Codec.decode(...)`. */
        public val className: ClassName get() = codec.toClassName()
    }

    /** buffer-codec writes it next to the type: `@ProtocolMessage` or `@Packed`; the name is buffer-codec's own rule ([generatedCodecName]). */
    @Value
    public class Generated(
        override val type: KSType,
        public val declaration: KSClassDeclaration,
    ) : CodecRef {
        /** The generated object, by name (it may not exist yet in the round the lookup runs). */
        @OptIn(ProcessorSupportApi::class)
        public val className: ClassName
            get() = checkNotNull(declaration.generatedCodecName()) { "${declaration.qualifiedName?.asString()} has no generated codec" }
    }

    /** A codec the front end supplies for a type of its own (text, raw bytes, JSON): [what] is the front end's own description. */
    @Value
    public class BuiltIn(
        override val type: KSType,
        public val what: Any,
    ) : CodecRef
}

/** Where a `@UseCodec` was written: the closest wins, parameter, then interface, then type. */
public enum class CodecSite { Parameter, Interface, Type }

/** What [CodecLookup.find] found. */
public sealed interface CodecLookupResult {
    @Value
    public class Found(
        public val codec: CodecRef,
    ) : CodecLookupResult

    /** The error was reported at the source line. */
    public data object Missing : CodecLookupResult
}

/**
 * The two codecs of a request: what is written and what is read back. It cannot be built without both ([CodecLookup.findRequest] is
 * the only way), so a request shape that has a lookup for one side only does not exist.
 */
public class RequestCodecs internal constructor(
    /** The codec of the message the caller sends. */
    public val request: CodecRef,
    /** The codec of the answer the caller reads. */
    public val response: CodecRef,
)

/** What [CodecLookup.findRequest] found: both codecs, or the errors (one for each side that has none) reported at the source. */
public sealed interface RequestCodecsLookup {
    @Value
    public class Found(
        public val codecs: RequestCodecs,
    ) : RequestCodecsLookup

    /** At least one side has no codec; each missing side was reported at its own line. */
    public data object Missing : RequestCodecsLookup
}

/** The types a protocol reads and writes without a codec of buffer-codec (text, raw bytes, a JSON type). */
public fun interface BuiltInCodecs {
    /** What stands for the codec of [type], or null when this protocol has none for it. */
    public fun find(type: KSType): Any?

    public companion object {
        /** None. */
        public val None: BuiltInCodecs = BuiltInCodecs { null }
    }
}

/**
 * Finds the codec of a type used at a parameter or a return type: the codec the parameter names with `@UseCodec`, else the one its
 * interface names for that type, else the one on the type (`@UseCodec`), else the one buffer-codec writes for a `@ProtocolMessage`
 * or a `@Packed` type, else the protocol's own ([BuiltInCodecs]). The first three are buffer-codec's own rule
 * (`resolveUseCodec`). None is a build error at the line of [find]'s `at`: there is no list of converters at run time.
 */
@OptIn(ProcessorSupportApi::class)
public class CodecLookup(
    private val diagnostics: Diagnostics,
    private val builtIns: BuiltInCodecs,
    private val missing: (KSType) -> String = ::defaultMissing,
) {
    /** The codec of [type] at [parameter] (null for a return type) inside [api]; the error, if any, is reported at [at]. */
    public fun find(
        type: KSType,
        parameter: KSAnnotated?,
        api: KSClassDeclaration?,
        at: KSNode,
    ): CodecLookupResult {
        when (val named = lookupUseCodec(type, parameter, api)) {
            is UseCodecLookup.Named -> return CodecLookupResult.Found(CodecRef.Named(type, named.codec, named.site.toCodecSite()))
            is UseCodecLookup.NotAnObject -> {
                val written =
                    named.annotation.arguments
                        .firstOrNull()
                        ?.value
                diagnostics.error(
                    "@UseCodec($written) names something that is not a Kotlin `object`: the generated code calls its decode directly",
                    named.annotation,
                )
                return CodecLookupResult.Missing
            }
            UseCodecLookup.None -> Unit
        }
        val declaration = type.declaration as? KSClassDeclaration
        if (declaration != null && (declaration.isProtocolMessage() || declaration.isPacked())) {
            return CodecLookupResult.Found(CodecRef.Generated(type, declaration))
        }
        builtIns.find(type)?.let { return CodecLookupResult.Found(CodecRef.BuiltIn(type, it)) }
        diagnostics.error(missing(type), at)
        return CodecLookupResult.Missing
    }

    /**
     * The two codecs of a request: [requestParameter] carries the message ([request] is its type), [response] is the return type.
     * Both are always looked up, so one missing codec never hides the other's error. The response error is reported at [at].
     */
    public fun findRequest(
        request: KSType,
        requestParameter: KSAnnotated,
        response: KSType,
        api: KSClassDeclaration?,
        at: KSNode,
    ): RequestCodecsLookup {
        val sent = find(request, requestParameter, api, requestParameter)
        val read = find(response, null, api, at)
        return if (sent is CodecLookupResult.Found && read is CodecLookupResult.Found) {
            RequestCodecsLookup.Found(RequestCodecs(sent.codec, read.codec))
        } else {
            RequestCodecsLookup.Missing
        }
    }

    public companion object {
        /** The message of a type that has no codec. */
        public fun defaultMissing(type: KSType): String {
            val name = type.declaration.simpleName.asString()
            return "$name has no codec: add @ProtocolMessage or @Packed, or @UseCodec on the type, the interface or this parameter"
        }
    }
}

/** Whether this declaration carries one of the annotations named by qualified name. */
public fun KSAnnotated.hasAnnotation(vararg qualifiedNames: String): Boolean =
    annotations.any { a ->
        a.annotationType
            .resolve()
            .declaration.qualifiedName
            ?.asString() in qualifiedNames
    }

@OptIn(ProcessorSupportApi::class)
private fun UseCodecSite.toCodecSite(): CodecSite =
    when (this) {
        UseCodecSite.Parameter -> CodecSite.Parameter
        UseCodecSite.Interface -> CodecSite.Interface
        UseCodecSite.Type -> CodecSite.Type
    }
