package com.ditchoom.api.ksp

import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName

/** The test annotation every front end here reads: `test.Call` on a function of an interface. */
private const val CALL = "test.Call"

private fun KSClassDeclaration.calls(): List<KSFunctionDeclaration> =
    getDeclaredFunctions()
        .filter { f ->
            f.annotations.any {
                it.annotationType
                    .resolve()
                    .declaration.qualifiedName
                    ?.asString() == CALL
            }
        }.toList()

private fun KSClassDeclaration.fileName(suffix: String) = simpleName.asString() + suffix

/** Writes, for each call's one parameter, `writeX(value): String` and `readX(text): Any` (the value or the text "INVALID"). */
class PartsFront(
    private val policy: PartPolicy,
) : FrontEnd<PartsFront.Model> {
    class Model(
        val api: KSClassDeclaration,
        val parts: List<Pair<KSFunctionDeclaration, PartRule>>,
    )

    override val tool = "parts-test"
    override val callAnnotations = listOf(CALL)
    override val strayMessage = "a call must be a function of an interface"
    override val builtIns = BuiltInCodecs.None
    override val loopTemplate: LoopTemplate? = null

    override fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): Model? {
        val parts =
            api.calls().mapNotNull { fn ->
                val p: KSValueParameter = fn.parameters.single()
                when (val found = partRuleOf(p.type.resolve(), policy)) {
                    is PartLookup.Found -> fn to found.rule
                    is PartLookup.Refused -> {
                        kit.diagnostics.error(found.why, p)
                        null
                    }
                }
            }
        return Model(api, parts)
    }

    override fun file(
        model: Model,
        kit: ApiKit,
    ): FileSpec {
        val code = PartCode()
        val file = FileSpec.builder(model.api.packageName.asString(), model.api.fileName("Parts"))
        if (code.needsHelpers(model.parts.map { it.second }, policy)) code.helpers().forEach { file.addFunction(it) }
        for ((fn, rule) in model.parts) {
            val n = fn.simpleName.asString().replaceFirstChar { it.uppercase() }
            val type = rule.type.toTypeName()
            val write = FunSpec.builder("write$n").addParameter("v", type).returns(String::class)
            if (rule is PartRule.Text && code.needsCheck(rule, policy)) {
                write.beginControlFlow("if (!%L)", code.check(rule, "v"))
                write.addStatement("throw IllegalArgumentException(%S)", "not fit to be a part")
                write.endControlFlow()
            }
            write.addStatement("return %L", code.asText(rule, "v"))
            file.addFunction(write.build())
            if (rule is PartRule.Readable) {
                val read =
                    FunSpec
                        .builder("read$n")
                        .addParameter("text", CharSequence::class)
                        .returns(Any::class)
                        .addCode(
                            code.read(
                                rule,
                                "text",
                                "v",
                                policy,
                                onValue = CodeBlock.of("return v\n"),
                                onInvalid = CodeBlock.of("return %S\n", "INVALID"),
                            ),
                        ).build()
                file.addFunction(read)
            }
        }
        return file.build()
    }
}

class PartsProvider(
    private val policy: PartPolicy,
) : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ApiProcessor(PartsFront(policy), environment.codeGenerator, environment.logger)
}

/** For each call's one parameter type, says how its codec was found: `object CodecKinds { val kinds = listOf("fn:Kind") }`. */
class CodecsFront : FrontEnd<CodecsFront.Model> {
    class Model(
        val api: KSClassDeclaration,
        val kinds: List<String>,
    )

    override val tool = "codecs-test"
    override val callAnnotations = listOf(CALL)
    override val strayMessage = "a call must be a function of an interface"
    override val builtIns = BuiltInCodecs { type -> if (type.declaration.qualifiedName?.asString() == "kotlin.String") "text" else null }
    override val loopTemplate: LoopTemplate? = null

    override fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): Model {
        val kinds =
            api.calls().mapNotNull { fn ->
                val p = fn.parameters.single()
                when (val found = kit.codecs.find(p.type.resolve(), p, api, p)) {
                    is CodecLookupResult.Missing -> null
                    is CodecLookupResult.Found ->
                        fn.simpleName.asString() + ":" +
                            when (val c = found.codec) {
                                is CodecRef.Named -> "Named/${c.source}/${c.className.simpleName}"
                                is CodecRef.Generated -> "Generated/${c.className.simpleName}"
                                is CodecRef.BuiltIn -> "BuiltIn/${c.what}"
                            }
                }
            }
        return Model(api, kinds)
    }

    override fun file(
        model: Model,
        kit: ApiKit,
    ): FileSpec =
        FileSpec
            .builder(model.api.packageName.asString(), model.api.fileName("Kinds"))
            .addProperty(
                com.squareup.kotlinpoet.PropertySpec
                    .builder(
                        "kindsOf${model.api.simpleName.asString()}",
                        List::class.asClassName().parameterizedBy(String::class.asClassName()),
                    ).initializer("listOf(%L)", model.kinds.joinToString { "\"$it\"" })
                    .build(),
            ).build()
}

class CodecsProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ApiProcessor(CodecsFront(), environment.codeGenerator, environment.logger)
}

/**
 * Receive loops: each call `fun x(p: Msg)` or `fun x(route: R, p: Msg)` (two parameters: the first is the route) reads the pair. The loop is
 * `inline fun IncomingFrom<R, M>.readEach(block: (R, M) -> Unit)` reading the route's text from the stub's reused text, with no object made.
 */
class LoopsFront : FrontEnd<LoopsFront.Model> {
    class Model(
        val api: KSClassDeclaration,
        val refs: List<Triple<String, LoopRef, LoopKey>>,
    )

    override val tool = "loops-test"
    override val callAnnotations = listOf(CALL)
    override val strayMessage = "a call must be a function of an interface"
    override val builtIns = BuiltInCodecs.None
    override val loopTemplate: LoopTemplate =
        object : LoopTemplate {
            override val functionName = "readEach"
            override val tool = "loops-test"

            private fun codeOf(
                key: LoopKey,
                name: String,
                modifiers: List<KModifier>,
            ) = PartCode(
                scope =
                    name +
                        key.route
                            ?.declaration
                            ?.simpleName
                            ?.asString()
                            .orEmpty() + key.message.simpleName.asString(),
                published =
                    KModifier.PRIVATE !in modifiers,
            )

            override fun helpers(
                key: LoopKey,
                name: String,
                modifiers: List<KModifier>,
            ): List<FunSpec> = if (key.route == null) emptyList() else codeOf(key, name, modifiers).helpers()

            override fun function(
                key: LoopKey,
                codec: CodecRef,
                name: String,
                modifiers: List<KModifier>,
            ): FunSpec {
                val message = key.message.toClassName()
                val incoming = com.squareup.kotlinpoet.ClassName("test", "IncomingFrom")
                val routeType = key.route?.toTypeName() ?: com.squareup.kotlinpoet.ClassName("test", "NoRoute")
                val receiver = incoming.parameterizedBy(routeType, message)
                val block =
                    com.squareup.kotlinpoet.LambdaTypeName.get(
                        null,
                        listOf(ParameterSpec.unnamed(routeType), ParameterSpec.unnamed(message)),
                        Unit::class.asClassName(),
                    )
                val body = CodeBlock.builder()
                body.beginControlFlow("while (true)")
                body.addStatement("val m = next() ?: break")
                val route = key.route
                if (route == null) {
                    body.addStatement("block(%T, m)", com.squareup.kotlinpoet.ClassName("test", "NoRoute"))
                } else {
                    val rule = (partRuleOf(route, PartPolicy.Strict) as PartLookup.Found).rule as PartRule.Readable
                    body.add(
                        codeOf(key, name, modifiers).read(
                            rule,
                            "routeText",
                            "r",
                            PartPolicy.Strict,
                            onValue = CodeBlock.of("block(r, m)\n"),
                            onInvalid = CodeBlock.of("continue\n"),
                        ),
                    )
                }
                body.endControlFlow()
                return FunSpec
                    .builder(name)
                    .addModifiers(modifiers + KModifier.INLINE)
                    .receiver(receiver)
                    .addParameter("block", block)
                    .addCode(body.build())
                    .build()
            }
        }

    override fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): Model {
        val refs =
            api.calls().map { fn ->
                val message = fn.parameters.last()
                val route =
                    if (fn.parameters.size == 2) {
                        fn.parameters
                            .first()
                            .type
                            .resolve()
                    } else {
                        null
                    }
                val declaration = message.type.resolve().declaration as KSClassDeclaration
                val codec = CodecRef.Generated(declaration.asStarProjectedType(), declaration)
                val key = LoopKey(route, declaration)
                Triple(fn.simpleName.asString(), kit.loops!!.require(kit.generator, key, codec, api, fn), key)
            }
        return Model(api, refs)
    }

    override fun file(
        model: Model,
        kit: ApiKit,
    ): FileSpec {
        val file = FileSpec.builder(model.api.packageName.asString(), model.api.fileName("Client"))
        val names = ArrayList<String>()
        for ((fn, ref, key) in model.refs) {
            names += "$fn=${ref.name}"
            if (ref is LoopRef.Own) {
                file.addFunction(ref.function)
                ref.helpers.forEach { file.addFunction(it) }
                // The generated client is the one place that calls its own private loop; the tests reach it through this.
                val route = key.route!!.toTypeName()
                val message = key.message.toClassName()
                val incoming =
                    com.squareup.kotlinpoet
                        .ClassName("test", "IncomingFrom")
                        .parameterizedBy(route, message)
                val block =
                    com.squareup.kotlinpoet.LambdaTypeName.get(
                        null,
                        listOf(ParameterSpec.unnamed(route), ParameterSpec.unnamed(message)),
                        Unit::class.asClassName(),
                    )
                file.addFunction(
                    FunSpec
                        .builder("own${fn.replaceFirstChar { it.uppercase() }}")
                        .addParameter("source", incoming)
                        .addParameter("block", block)
                        .addStatement("source.%N { r, m -> block(r, m) }", ref.name)
                        .build(),
                )
            }
        }
        file.addProperty(
            com.squareup.kotlinpoet.PropertySpec
                .builder("loopsOf${model.api.simpleName.asString()}", String::class)
                .initializer("%S", names.joinToString(","))
                .build(),
        )
        return file.build()
    }
}

class LoopsProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ApiProcessor(LoopsFront(), environment.codeGenerator, environment.logger)
}
