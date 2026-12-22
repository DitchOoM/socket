package com.ditchoom.api.ksp

import com.ditchoom.outcome.Value
import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSNode
import com.google.devtools.ksp.symbol.KSType
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.ksp.writeTo

/**
 * The key of one receive loop: the message, and the values the route carries that the loop hands to its block next to it
 * (`readEach { id, reading -> }`). The route is nothing, one value class, or one small user-defined type for several levels:
 * [route] is null for nothing. The message is exactly the payload; no value of the route is ever a field of it.
 */
public class LoopKey(
    public val route: KSType?,
    public val message: KSClassDeclaration,
) {
    /**
     * A name part that no other pair of the same package shares (`<Route><Message>`), for what a loop's file needs once, such as the
     * [PartCode] scope of its helpers: two loops in one package must not both declare the same helper.
     */
    public val scope: String = (route?.declaration?.simpleName?.asString() ?: "") + message.simpleName.asString()

    /** `route.qualified:message.qualified`, how the key is told apart. */
    public val id: String =
        (route?.declaration?.qualifiedName?.asString() ?: "-") + ":" + (message.qualifiedName?.asString() ?: message.simpleName.asString())
}

/** What a front end writes for one receive loop; the shared half decides where it goes and what it is called. */
public interface LoopTemplate {
    /** The name of the loop that is shared (public, next to the message): `readEach`. */
    public val functionName: String

    /** What names the generator in the build error when a loop is missing. */
    public val tool: String

    /**
     * The loop of [key] read with [codec]: an `inline` function called [name] whose block takes the route value (when there is
     * one) and the message as they are, so a value class is never boxed. [modifiers] is empty for a shared loop and `private` for
     * the one that belongs to one interface's file.
     */
    public fun function(
        key: LoopKey,
        codec: CodecRef,
        name: String,
        modifiers: List<KModifier>,
    ): FunSpec

    /** Functions the loop calls, written into the same file (the text rules of [PartCode], scoped to [name]). */
    public fun helpers(
        key: LoopKey,
        name: String,
        modifiers: List<KModifier>,
    ): List<FunSpec> = emptyList()
}

/** Where the loop of a pair is. */
public sealed interface LoopRef {
    /** The name to call. */
    public val name: String

    /** Public, in the message's package, written once next to the message's codec. */
    @Value
    public class Shared(
        override val name: String,
    ) : LoopRef

    /** Private to the file of the interface that reads the pair: no other module can write the same function. */
    @Value
    public class Own(
        override val name: String,
        /** The function, to be added to the interface's file. */
        public val function: FunSpec,
        /** What it calls, to be added with it. */
        public val helpers: List<FunSpec>,
    ) : LoopRef
}

/**
 * One receive loop for each pair of route and message (finding A8). Where the loop goes decides whether two modules can clash:
 *
 * - the pair has no route: the loop is of the message alone and goes next to its codec, in the module that declares the message
 *   ([writeOwn] writes it for every message of the module, used or not, because a later module may use it); a module that reads
 *   a message of another module calls that one, and when it is missing the build fails at the line;
 * - the pair has a route: the module that declares the message writes the public loop next to the codec the first time an
 *   interface of it reads the pair; any other module (the message is a library's) looks for that loop and, when it is not there,
 *   writes its own PRIVATE loop in the interface's file, under a name made from the interface, so two modules that read the same
 *   pair each have their own and never one function twice.
 */
@OptIn(KspExperimental::class)
public class ReceiveLoops(
    private val resolver: Resolver,
    private val diagnostics: Diagnostics,
    private val template: LoopTemplate,
) {
    private val written = HashSet<String>()

    /** Writes the loop of every `@ProtocolMessage` and `@Packed` type of this module that has no route. */
    public fun writeOwn(generator: CodeGenerator) {
        for (name in MESSAGE_ANNOTATIONS) {
            for (symbol in resolver.getSymbolsWithAnnotation(name)) {
                val message = symbol as? KSClassDeclaration ?: continue
                val file = message.containingFile ?: continue
                writeShared(generator, LoopKey(null, message), file)
            }
        }
    }

    /**
     * The loop of [key] for [api]'s file, read with [codec]; [at] is the line an error names. [generator] writes a shared loop;
     * an own loop is returned for the caller to add to the interface's file.
     */
    public fun require(
        generator: CodeGenerator,
        key: LoopKey,
        codec: CodecRef,
        api: KSClassDeclaration,
        at: KSNode,
    ): LoopRef {
        val declaredHere = key.message.containingFile
        if (codec !is CodecRef.Generated) return own(key, codec, api)
        if (key.route == null) {
            if (declaredHere != null || exists(key)) return LoopRef.Shared(template.functionName)
            val type = key.message.simpleName.asString()
            val qualified = key.message.qualifiedName?.asString()
            val module = resolver.getModuleName().asString()
            diagnostics.error(
                "$type ($qualified) has no receive loop: its module was compiled without ${template.tool}, and module '$module' " +
                    "cannot write the loop for a type it does not declare. Apply ${template.tool} to the module that declares it",
                at,
            )
            return LoopRef.Shared(template.functionName)
        }
        if (exists(key)) return LoopRef.Shared(template.functionName)
        if (declaredHere != null) {
            writeShared(generator, key, declaredHere)
            return LoopRef.Shared(template.functionName)
        }
        return own(key, codec, api)
    }

    private fun writeShared(
        generator: CodeGenerator,
        key: LoopKey,
        from: KSFile,
    ) {
        if (!written.add(key.id)) return
        val message = key.message
        val codec = CodecRef.Generated(message.asStarProjectedType(), message)
        val route = key.route?.simpleName()
        val fileName = message.simpleName.asString() + (if (route == null) "" else "From$route") + "Loop"
        FileSpec
            .builder(message.packageName.asString(), fileName)
            .addFileComment("Generated by %L. Do not edit.", template.tool)
            .addFunction(template.function(key, codec, template.functionName, emptyList()))
            .also { f -> template.helpers(key, template.functionName, emptyList()).forEach { f.addFunction(it) } }
            .build()
            .writeTo(generator, Dependencies(false, from))
    }

    private fun own(
        key: LoopKey,
        codec: CodecRef,
        api: KSClassDeclaration,
    ): LoopRef.Own {
        val route = key.route?.simpleName().orEmpty()
        val name = template.functionName + api.simpleName.asString() + route + key.message.simpleName.asString()
        return LoopRef.Own(
            name,
            template.function(key, codec, name, listOf(KModifier.PRIVATE)),
            template.helpers(key, name, listOf(KModifier.PRIVATE)),
        )
    }

    private fun exists(key: LoopKey): Boolean {
        val q = key.message.qualifiedName?.asString()
        val route = key.route?.qualifiedName()
        val inPackage = resolver.getDeclarationsFromPackage(key.message.packageName.asString())
        return inPackage.filterIsInstance<KSFunctionDeclaration>().any { fn ->
            fn.simpleName.asString() == template.functionName && receiverMatches(fn, q, route)
        }
    }

    private fun receiverMatches(
        fn: KSFunctionDeclaration,
        message: String?,
        route: String?,
    ): Boolean {
        val receiver = fn.extensionReceiver?.resolve() ?: return false
        val args = receiver.arguments.mapNotNull { it.type?.resolve()?.qualifiedName() }
        return args.lastOrNull() == message && (route == null || args.dropLast(1) == listOf(route))
    }

    private companion object {
        val MESSAGE_ANNOTATIONS =
            listOf(
                "com.ditchoom.buffer.codec.annotations.ProtocolMessage",
                "com.ditchoom.buffer.codec.annotations.Packed",
            )
    }
}

private fun KSType.qualifiedName(): String? = declaration.qualifiedName?.asString()

private fun KSType.simpleName(): String = declaration.simpleName.asString()
