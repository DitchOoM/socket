package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.FirVariable
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid

internal const val FLOW = "kotlinx/coroutines/flow/flow"

/** What puts a value into the flow by the gate that looks at the collector's cancellation. */
internal val EMITS = setOf("kotlinx/coroutines/flow/FlowCollector.emit", "kotlinx/coroutines/flow/emitAll")

/**
 * A `flow { }` does not emit owned values that it takes from where they arrived. Its `emit` looks at the collector's cancellation first and
 * throws, and then the value is out of the channel and with nobody: no `onUndeliveredElement` hears of it.
 * What a function of the same module answers counts as taken when its body took it from there. A flow that hands what it took to a function of its own
 * is not reported: that function may close it when the emit throws.
 */
internal class FlowChecker(
    private val known: Known,
) : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (expression.calleeReference.toResolvedCallableSymbol()?.idText() != FLOW) return
        val lost = known.ownedIn(expression.resolvedType) ?: return
        val body = expression.arguments.firstNotNullOfOrNull { (it as? FirAnonymousFunctionExpression)?.anonymousFunction?.body } ?: return
        val seen = Takes(known).also { body.accept(it) }
        if (!seen.takes || !seen.emits) return
        reporter.reportOn(expression.calleeReference.source, OwnershipErrors.FLOW_OF_TAKEN, lost)
    }

    /** Whether the calls take something owned out of where it arrived, and whether they emit. */
    private class Takes(
        private val known: Known,
        private val seen: MutableSet<FirNamedFunctionSymbol> = HashSet(),
    ) : FirVisitorVoid() {
        var takes = false
            private set
        var emits = false
            private set

        override fun visitElement(element: FirElement) = element.acceptChildren(this)

        override fun visitFunctionCall(functionCall: FirFunctionCall) {
            val called = functionCall.calleeReference.toResolvedCallableSymbol()
            val from = functionCall.explicitReceiver ?: functionCall.arguments.firstOrNull()
            if (known.isOneOf(called, known.rules.arrivals) && from != null && known.ownedIn(from.resolvedType) != null) takes = true
            if (known.isOneOf(called, EMITS)) emits = true
            if (!takes && known.ownedIn(functionCall.resolvedType) != null && called is FirNamedFunctionSymbol) takes = Answers(known, seen).takenBy(called)
            super.visitFunctionCall(functionCall)
        }
    }

    /** Whether what a function answers is, or holds, something it took: not when it released that and answers something new. */
    private class Answers(
        private val known: Known,
        private val seen: MutableSet<FirNamedFunctionSymbol>,
    ) {
        private val taken = HashSet<FirCallableSymbol<*>>()

        /** One of another module has no body here. */
        @OptIn(SymbolInternals::class)
        fun takenBy(called: FirNamedFunctionSymbol): Boolean {
            if (!seen.add(called)) return false
            val function = called.fir
            var answered = false
            function.body?.accept(
                Everything {
                    if (it is FirVariable && it.initializer?.isTaken() == true) taken += it.symbol
                    if (it is FirReturnExpression && it.target.labeledElement === function && it.result.isTaken()) answered = true
                },
            )
            return answered
        }

        private fun FirElement.isTaken(): Boolean = Parts().also { accept(it) }.found

        private inner class Parts : FirVisitorVoid() {
            var found = false
                private set

            override fun visitElement(element: FirElement) = element.acceptChildren(this)

            override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
                if (propertyAccessExpression.calleeReference.toResolvedCallableSymbol() in taken) found = true
                propertyAccessExpression.explicitReceiver?.takeUnless { propertyAccessExpression.isNew(it) }?.accept(this)
            }

            override fun visitFunctionCall(functionCall: FirFunctionCall) {
                val called = functionCall.calleeReference.toResolvedCallableSymbol()
                val from = functionCall.explicitReceiver ?: functionCall.arguments.firstOrNull()
                if (known.isOneOf(called, known.rules.arrivals) && from != null && known.ownedIn(from.resolvedType) != null) found = true
                if (!found && known.ownedIn(functionCall.resolvedType) != null && called is FirNamedFunctionSymbol) found = Answers(known, seen).takenBy(called)
                functionCall.explicitReceiver?.takeUnless { functionCall.isNew(it) }?.accept(this)
                functionCall.arguments.forEach { it.accept(this) }
            }

            /** What a member of something owned answers is not that thing; what a wrapper or an iterator of owned things answers may be one. */
            private fun FirQualifiedAccessExpression.isNew(of: FirExpression) =
                known.ownedIn(resolvedType) == null || extensionReceiver == null && known.endsOf(of.resolvedType) != null
        }
    }
}
