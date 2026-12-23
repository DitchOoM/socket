package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirPropertyAccessExpressionChecker
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol

/**
 * `CoroutineStart.ATOMIC` written by hand begins work also on a scope that is over, and has no answer when the dispatcher refuses it: no end
 * is said and the job stays for ever. The `launch` functions of `ownership.txt` answer that, and are the only place for it.
 */
internal class AtomicStartChecker(
    private val known: Known,
) : FirPropertyAccessExpressionChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirPropertyAccessExpression) {
        if (expression.calleeReference.toResolvedCallableSymbol()?.idText() != ATOMIC) return
        if (context.containingDeclarations.any { (it as? FirCallableSymbol<*>)?.idText() in known.rules.launches }) return
        reporter.reportOn(expression.calleeReference.source, OwnershipErrors.ATOMIC_START)
    }
}
