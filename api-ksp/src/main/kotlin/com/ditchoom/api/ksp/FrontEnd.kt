package com.ditchoom.api.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.ksp.writeTo

/** What a front end gets for each round: the resolver and the shared tools that report errors at the source line. */
public class ApiKit(
    public val resolver: Resolver,
    public val diagnostics: Diagnostics,
    public val codecs: CodecLookup,
    /** The receive loops of the message types, or null for a front end that has none. */
    public val loops: ReceiveLoops?,
    /** Writes the files a shared loop goes into. */
    public val generator: CodeGenerator,
)

/**
 * A protocol's half of a generated client: it reads its own annotations and writes its own code, and nothing else. The shared half
 * ([ApiProcessor]) finds the annotated interfaces, waits for types that do not resolve yet, keeps every error at its line and writes
 * the files. A front end supplies:
 *
 * 1. [tool]: the name that starts every message;
 * 2. [callAnnotations]: the qualified names of the annotations that make a function a call;
 * 3. [strayMessage]: what to say about such an annotation on something that is not a function of an interface;
 * 4. [builtIns]: the types the protocol reads and writes without a codec of buffer-codec;
 * 5. [missingCodec]: its own words for a type that has no codec at all;
 * 6. [loopTemplate]: the inline loop that reads one pair of route values and message type, if the protocol receives streams;
 * 7. [checkAll]: the checks that look at the whole project and not one interface (a status code written on a type);
 * 8. [analyze]: one interface into its own model, errors reported through the kit (the shape of each call is checked with
 *    [signatureOf], the codec found with [CodecLookup.find], a path part or topic level with [partRuleOf]);
 * 9. [file]: the generated file of one model.
 *
 * And, outside this interface, the runtime library the generated code calls (the protocol's client, its results, its handles).
 */
public interface FrontEnd<M : Any> {
    public val tool: String
    public val callAnnotations: List<String>
    public val strayMessage: String
    public val builtIns: BuiltInCodecs
    public val loopTemplate: LoopTemplate?

    /** The error for [type] having no codec; the default names the three places `@UseCodec` may go. */
    public fun missingCodec(type: com.google.devtools.ksp.symbol.KSType): String = CodecLookup.defaultMissing(type)

    /** Checks that concern the whole project, once a round. */
    public fun checkAll(
        resolver: Resolver,
        diagnostics: Diagnostics,
    ) {
    }

    /** The model of [api], or null after reporting what is wrong with it. */
    public fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): M?

    /** The file that holds the client of [model]. */
    public fun file(
        model: M,
        kit: ApiKit,
    ): FileSpec
}

/** The driver of a [FrontEnd]: finds the interfaces its annotations mark, analyzes each once, and writes its file. */
public class ApiProcessor<M : Any>(
    private val frontEnd: FrontEnd<M>,
    private val codeGenerator: CodeGenerator,
    logger: KSPLogger,
) : SymbolProcessor {
    private val diagnostics = Diagnostics(logger, frontEnd.tool)
    private val codecs = CodecLookup(diagnostics, frontEnd.builtIns, frontEnd::missingCodec)
    private val done = mutableSetOf<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val loops = frontEnd.loopTemplate?.let { ReceiveLoops(resolver, diagnostics, it) }
        val kit = ApiKit(resolver, diagnostics, codecs, loops, codeGenerator)
        val apis = LinkedHashMap<String, KSClassDeclaration>()
        val strays = mutableListOf<KSFunctionDeclaration>()
        for (name in frontEnd.callAnnotations) {
            for (symbol in resolver.getSymbolsWithAnnotation(name)) {
                val fn = symbol as? KSFunctionDeclaration ?: continue
                val owner = fn.parentDeclaration as? KSClassDeclaration
                if (owner == null) {
                    strays += fn
                    continue
                }
                owner.qualifiedName?.asString()?.let { apis.putIfAbsent(it, owner) }
            }
        }
        strays.forEach { diagnostics.error(frontEnd.strayMessage, it) }
        frontEnd.checkAll(resolver, diagnostics)
        loops?.writeOwn(codeGenerator)
        val deferred = mutableListOf<KSAnnotated>()
        for ((name, api) in apis) {
            if (name in done) continue
            if (needsAnotherRound(api)) {
                deferred += api
                continue
            }
            done += name
            diagnostics.reset()
            val model = frontEnd.analyze(api, kit) ?: continue
            if (diagnostics.hasErrors) continue
            val containing = api.containingFile
            val dependencies = Dependencies(false, *listOfNotNull(containing).toTypedArray())
            frontEnd.file(model, kit).writeTo(codeGenerator, dependencies)
        }
        return deferred
    }

    /** Whether a type of the interface does not resolve yet (another processor's output): process it next round. */
    private fun needsAnotherRound(api: KSClassDeclaration): Boolean =
        api.getAllFunctions().any { fn ->
            fn.returnType?.resolve()?.isError == true || fn.parameters.any { it.type.resolve().isError }
        }
}
