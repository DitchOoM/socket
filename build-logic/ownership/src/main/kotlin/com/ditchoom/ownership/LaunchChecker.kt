package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirReceiverParameterSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid

internal val STARTS = setOf("kotlinx/coroutines/launch", "kotlinx/coroutines/async")

internal const val ATOMIC = "kotlinx/coroutines/CoroutineStart.ATOMIC"

/** The starts whose body runs whatever became of the scope. */
private val ALWAYS = setOf(ATOMIC, "kotlinx/coroutines/CoroutineStart.UNDISPATCHED")

/** Calls that say an end somebody may wait for. */
internal val SAYS_AN_END =
    setOf(
        "kotlinx/coroutines/CompletableDeferred.complete",
        "kotlinx/coroutines/CompletableDeferred.completeExceptionally",
        "kotlinx/coroutines/channels/SendChannel.close",
    )

/**
 * Rule 1: work that owes an end is not begun with a plain `launch` or `async` on a scope from outside: when that scope is over first the
 * body never runs, nor does its `finally`.
 *
 * It owes one when it has a `finally`, completes a deferred, closes a channel or ends an [owned][Rules.owned] value, itself or, when it is
 * one call, in the function of this module that it calls. What the work itself makes and ends is not owed: it is never made either. A child of a scope that a lambda gives (`coroutineScope { launch { } }`) is waited for by who wrote it.
 */
internal class LaunchChecker(
    private val known: Known,
) : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val started = expression.calleeReference.toResolvedCallableSymbol()?.idText() ?: return
        if (started !in STARTS || expression.extensionReceiver.isScopeOfALambda() || expression.extensionReceiver.isNeverOver()) return
        if (expression.arguments.any { (it as? FirPropertyAccessExpression)?.calleeReference?.toResolvedCallableSymbol()?.idText() in ALWAYS }) return
        val within = context.containingDeclarations.mapNotNull { (it as? FirCallableSymbol<*>)?.idText() ?: (it as? FirClassLikeSymbol<*>)?.classId?.asString() }
        if (within.any { it in known.rules.launches }) return
        val work = expression.arguments.firstNotNullOfOrNull { (it as? FirAnonymousFunctionExpression)?.anonymousFunction?.body } ?: return
        val first = work.statements.firstOrNull()
        if (known.isOneOf((first as? FirFunctionCall)?.calleeReference?.toResolvedCallableSymbol(), known.rules.timers)) return
        val owed = owedBy(work) ?: return
        reporter.reportOn(expression.calleeReference.source, OwnershipErrors.LAUNCH_WITHOUT_END, owed)
    }

    // The body of a function of this module is there; a library's has none.
    @OptIn(SymbolInternals::class)
    private fun owedBy(work: FirBlock): String? {
        val here = Owed(known).also { work.accept(it) }.what
        if (here != null) return here
        val only = work.statements.singleOrNull().let { if (it is FirReturnExpression) it.result else it } as? FirFunctionCall
        val called = only?.calleeReference?.toResolvedCallableSymbol() as? FirFunctionSymbol<*>
        val there = called?.fir?.body?.let { body -> Owed(known).also { body.accept(it) }.what } ?: return null
        return "$there of ${called.name}"
    }

    /** Finds the first end that work owes. */
    private class Owed(
        private val known: Known,
    ) : FirVisitorVoid() {
        var what: String? = null
            private set
        private val itsOwn = HashSet<FirCallableSymbol<*>>()

        override fun visitProperty(property: FirProperty) {
            if (property.initializer.isMadeHere()) itsOwn += property.symbol
            visitElement(property)
        }

        private fun FirExpression?.isMadeHere() = this is FirFunctionCall && known.received(this) == Received.Surely

        override fun visitElement(element: FirElement) {
            if (what == null) element.acceptChildren(this)
        }

        override fun visitTryExpression(tryExpression: FirTryExpression) {
            if (tryExpression.finallyBlock != null) what = what ?: "its finally" else super.visitTryExpression(tryExpression)
        }

        override fun visitFunctionCall(functionCall: FirFunctionCall) {
            val called = functionCall.calleeReference.toResolvedCallableSymbol()
            val receiver = functionCall.dispatchReceiver
            val on = receiver?.resolvedType
            val name = called?.name?.asString()
            val own = receiver.isMadeHere() || (receiver as? FirPropertyAccessExpression)?.calleeReference?.toResolvedCallableSymbol() in itsOwn
            if (known.isOneOf(called, SAYS_AN_END) || name in known.endsOf(on).orEmpty() && !own) what = what ?: "$name()"
            super.visitFunctionCall(functionCall)
        }
    }

    private fun FirExpression?.isNeverOver(): Boolean =
        this is FirResolvedQualifier && qualifierSymbol?.classId?.asString() == "kotlinx/coroutines/GlobalScope"

    private fun FirExpression?.isScopeOfALambda(): Boolean {
        val bound = (this as? FirThisReceiverExpression)?.calleeReference?.boundSymbol
        return bound is FirReceiverParameterSymbol && bound.containingDeclarationSymbol is FirAnonymousFunctionSymbol
    }
}

internal fun FirCallableSymbol<*>.idText(): String? = if (this is FirAnonymousFunctionSymbol) null else callableId?.toString()
