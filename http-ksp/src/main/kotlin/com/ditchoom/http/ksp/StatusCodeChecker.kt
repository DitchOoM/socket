package com.ditchoom.http.ksp

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.FileLocation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.Modifier

private const val STATUS_CODE = "com.ditchoom.http.api.StatusCode"

/** The statuses a declared error type may name: the client and server errors. */
private val errorCodes = 400..599

/**
 * Checks the cases of declared error types: every `@StatusCode` is an error status (400 to 599), no two direct cases of one
 * sealed type share a code, and a sealed type that gives some cases a code gives every case one. Each problem is reported at
 * the declaration it is about.
 */
internal class StatusCodeChecker(
    private val resolver: Resolver,
    private val logger: KSPLogger,
) {
    fun check() {
        val annotated = resolver.getSymbolsWithAnnotation(STATUS_CODE).filterIsInstance<KSClassDeclaration>().toList()
        for (case in annotated) {
            val code = case.statusCode()
            if (code == null) {
                error("@StatusCode takes a number or one of the named codes (NotFound, Conflict, ...)", case)
            } else if (code !in errorCodes) {
                error("@StatusCode($code): use 400 to 599, the statuses of an error", case)
            }
        }
        val parents =
            annotated
                .flatMap { it.superTypes.map { s -> s.resolve().declaration }.toList() }
                .filterIsInstance<KSClassDeclaration>()
                .filter { Modifier.SEALED in it.modifiers }
                .distinctBy { it.qualifiedName?.asString() }
        for (parent in parents) {
            val seen = HashMap<Int, KSClassDeclaration>()
            // Source order, so the second of two equal codes is the one reported.
            for (case in parent.getSealedSubclasses().sortedBy { (it.location as? FileLocation)?.lineNumber ?: 0 }) {
                if (case.annotations.none { it.qualified() == STATUS_CODE }) {
                    error(
                        "${case.simpleName.asString()} has no @StatusCode: every case of ${parent.simpleName.asString()} stands for one status",
                        case,
                    )
                    continue
                }
                val code = case.statusCode()?.takeIf { it in errorCodes } ?: continue
                val first = seen.putIfAbsent(code, case)
                if (first != null) {
                    error(
                        "$code is used twice in ${parent.simpleName.asString()}: ${first.simpleName.asString()} and ${case.simpleName.asString()}",
                        case,
                    )
                }
            }
        }
    }

    private fun KSClassDeclaration.statusCode(): Int? =
        annotations
            .firstOrNull { it.qualified() == STATUS_CODE }
            ?.arguments
            ?.firstOrNull { it.name?.asString() == "code" }
            ?.value as? Int

    private fun error(
        message: String,
        at: KSClassDeclaration,
    ) = logger.error("http-ksp: $message", at)
}
