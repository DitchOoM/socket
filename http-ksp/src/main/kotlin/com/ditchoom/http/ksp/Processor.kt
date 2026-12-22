package com.ditchoom.http.ksp

import com.ditchoom.api.ksp.ApiKit
import com.ditchoom.api.ksp.ApiProcessor
import com.ditchoom.api.ksp.BuiltInCodecs
import com.ditchoom.api.ksp.Diagnostics
import com.ditchoom.api.ksp.FrontEnd
import com.ditchoom.api.ksp.LoopTemplate
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.squareup.kotlinpoet.FileSpec

/** Registers the HTTP client generator with KSP. */
public class HttpApiProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ApiProcessor(HttpFront(environment.logger), environment.codeGenerator, environment.logger)
}

/**
 * The HTTP half of the generated client: its annotations, its rules for a path, a query, a field and a status, and the client it writes.
 * What every generated client shares (finding the interfaces, waiting for types that do not resolve yet, codec lookup, the text rule
 * of a part, errors at the source line, writing the file) is in `:api-ksp`. Each output is isolating: it depends on its interface's file
 * alone.
 */
internal class HttpFront(
    private val logger: KSPLogger,
) : FrontEnd<ApiModel> {
    override val tool = "http-ksp"
    override val callAnnotations = methodAnnotationNames
    override val strayMessage = "an HTTP method annotation belongs on a function of an interface"
    override val builtIns = BuiltInCodecs.None
    override val loopTemplate: LoopTemplate? = null

    override fun checkAll(
        resolver: Resolver,
        diagnostics: Diagnostics,
    ) = StatusCodeChecker(resolver, logger).check()

    override fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): ApiModel? = Analyzer(kit.resolver, logger, kit.diagnostics).analyze(api)

    override fun file(
        model: ApiModel,
        kit: ApiKit,
    ): FileSpec = Generator.file(model)
}
