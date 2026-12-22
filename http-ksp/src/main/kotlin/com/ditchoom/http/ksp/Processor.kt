package com.ditchoom.http.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.squareup.kotlinpoet.ksp.writeTo

/** Registers [HttpApiProcessor] with KSP. */
public class HttpApiProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        HttpApiProcessor(environment.codeGenerator, environment.logger)
}

/**
 * Finds every interface with an HTTP method annotation on a function and writes its client. Each output is isolating: it
 * depends on its interface's file alone.
 */
internal class HttpApiProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {
    private val done = mutableSetOf<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val apis = LinkedHashMap<String, KSClassDeclaration>()
        val strays = mutableListOf<KSFunctionDeclaration>()
        for (name in methodAnnotationNames) {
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
        strays.forEach { logger.error("http-ksp: an HTTP method annotation belongs on a function of an interface", it) }
        StatusCodeChecker(resolver, logger).check()
        val analyzer = Analyzer(resolver, logger)
        val deferred = mutableListOf<KSAnnotated>()
        for ((name, api) in apis) {
            if (name in done) continue
            if (analyzer.needsAnotherRound(api)) {
                deferred += api
                continue
            }
            done += name
            val model = analyzer.analyze(api) ?: continue
            val file = api.containingFile
            Generator.file(model).writeTo(codeGenerator, if (file == null) Dependencies(false) else Dependencies(false, file))
        }
        return deferred
    }
}
