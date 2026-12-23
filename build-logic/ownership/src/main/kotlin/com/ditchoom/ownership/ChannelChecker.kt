package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.types.resolvedType

private const val CHANNEL = "kotlinx/coroutines/channels/Channel"
private const val UNDELIVERED = "onUndeliveredElement"

/**
 * A channel of owned values says what becomes of one that no receiver got: the channel was cancelled with it inside, or its receiver was
 * cancelled as it was handed over.
 */
internal class ChannelChecker(
    private val known: Known,
) : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (expression.calleeReference.toResolvedCallableSymbol()?.idText() != CHANNEL) return
        val lost = known.ownedIn(expression.resolvedType) ?: return
        if (expression.resolvedArgumentMapping.orEmpty().values.any { it.name.asString() == UNDELIVERED }) return
        reporter.reportOn(expression.calleeReference.source, OwnershipErrors.UNDELIVERED_ELEMENT, lost)
    }
}
