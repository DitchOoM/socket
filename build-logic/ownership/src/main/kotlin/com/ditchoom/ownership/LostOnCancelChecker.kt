package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.expressions.explicitReceiver
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.types.resolvedType

/**
 * Rule 2, between two coroutines: an owned value answered by a call that drops its answer when the caller was cancelled meanwhile. With
 * it the shield that does that whatever the block answers: `withContext(dispatcher + NonCancellable)`.
 */
internal class LostOnCancelChecker(
    private val known: Known,
) : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val called = expression.calleeReference.toResolvedCallableSymbol() ?: return
        if (!known.isOneOf(called, known.rules.cancellable) || expression.answersAnyway(known)) return
        if (context.containingElements.any { it !== expression && it is FirFunctionCall && it.isShielded(known) }) return
        val lost = known.ownedIn(expression.resolvedType)?.takeUnless { expression.showsWhatIsKept() || context.isCaughtAround(expression) }
        when {
            lost != null ->
                reporter.reportOn(expression.calleeReference.source, OwnershipErrors.LOST_ON_CANCEL, lost, called.idText().orEmpty().substringAfterLast('/'))
            // [answersAnyway] is false: NonCancellable is there, and not alone.
            expression.isShielded(known) -> reporter.reportOn(expression.calleeReference.source, OwnershipErrors.SHIELD_RAISES)
        }
    }

    /** Whether the block answers only what it was shown: a parameter, or what a field holds. Whoever holds it still does. */
    private fun FirFunctionCall.showsWhatIsKept(): Boolean {
        val block = arguments.firstNotNullOfOrNull { (it as? FirAnonymousFunctionExpression)?.anonymousFunction } ?: return false
        val inside = HashSet<FirCallableSymbol<*>>()
        val answers = ArrayList<FirExpression>()
        block.accept(
            Everything {
                if (it is FirProperty) inside += it.symbol
                if (it is FirReturnExpression && it.target.labeledElement === block) answers += it.result
            },
        )

        fun shown(answer: FirExpression?): Boolean =
            when (answer) {
                is FirSmartCastExpression -> shown(answer.originalExpression)
                is FirThisReceiverExpression -> true
                is FirPropertyAccessExpression ->
                    answer.calleeReference.toResolvedCallableSymbol() !in inside &&
                        (answer.explicitReceiver == null || shown(answer.explicitReceiver))
                else -> false
            }
        return answers.isNotEmpty() && answers.all { shown(it) }
    }

    /** Whether a `catch` of this function has the cancellation of [call] and does more than throw it on: somebody thought of it. */
    private fun CheckerContext.isCaughtAround(call: FirFunctionCall): Boolean {
        var inner: FirElement = call
        for (outer in containingElements.asReversed()) {
            if (outer is FirAnonymousFunction && outer.invocationKind == null || outer is FirFunction && outer !is FirAnonymousFunction) return false
            if (outer is FirTryExpression && inner === outer.tryBlock) {
                val seeing = outer.catches.firstOrNull { it.seesCancellation() }
                if (seeing != null && seeing.block.statements.any { it !is FirThrowExpression }) return true
            }
            inner = outer
        }
        return false
    }
}
