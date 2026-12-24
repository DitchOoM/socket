package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.FirVariable
import org.jetbrains.kotlin.fir.expressions.FirBreakExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLoop
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFileSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirReceiverParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid

private const val UNCLAIMED = "com/ditchoom/io/Unclaimed"

/**
 * Who makes an `Unclaimed` of things that must be closed empties it at the end, somewhere in the class or function around: with a `poll` of that
 * one, or a loop around its `next` that leaves when it is over. A function of the same module that is given it may do that for its maker.
 * What waits in it when the last taker is gone has no other owner. Things that only carry something owned belong to what releases that, so a
 * queue of them is not reported.
 */
internal class UnclaimedChecker(
    private val known: Known,
) : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    @OptIn(SymbolInternals::class)
    override fun check(expression: FirFunctionCall) {
        if (expression.calleeReference.toResolvedCallableSymbol() !is FirConstructorSymbol) return
        val made = expression.resolvedType as? ConeClassLikeType ?: return
        if (made.classId?.asString() != UNCLAIMED) return
        val element = made.typeArguments.singleOrNull()?.type ?: return
        if (known.endsOf(element) == null) return
        val around = context.containingDeclarations.firstOrNull { it !is FirFileSymbol } ?: return
        val holders = HoldersOf(expression).also { around.fir.accept(it) }.found
        if (holders.any { holder -> Emptied(holder, HashSet()).also { around.fir.accept(it) }.found }) return
        reporter.reportOn(expression.calleeReference.source, OwnershipErrors.UNDRAINED, element.classId?.shortClassName?.asString().orEmpty())
    }

    /** What is set from an expression with [made] in it. */
    private class HoldersOf(
        private val made: FirFunctionCall,
    ) : FirVisitorVoid() {
        val found = ArrayList<FirBasedSymbol<*>>()

        override fun visitElement(element: FirElement) {
            if (element is FirVariable && element.initializer?.has(made) == true) found += element.symbol
            element.acceptChildren(this)
        }

        private fun FirElement.has(part: FirElement): Boolean {
            var has = false
            accept(Everything { if (it === part) has = true })
            return has
        }
    }

    /** Whether the calls empty the one that [holder] names: a variable, a parameter, or a function whose receiver it is. */
    private class Emptied(
        private val holder: FirBasedSymbol<*>,
        private val seen: MutableSet<Pair<FirBasedSymbol<*>, FirBasedSymbol<*>>>,
    ) : FirVisitorVoid() {
        private var loops = 0
        var found = false
            private set

        override fun visitElement(element: FirElement) {
            if (element is FirLoop) loops++
            element.acceptChildren(this)
            if (element is FirLoop) loops--
        }

        override fun visitFunctionCall(functionCall: FirFunctionCall) {
            val called = functionCall.calleeReference.toResolvedCallableSymbol()
            when (called?.idText()) {
                "$UNCLAIMED.poll" -> if (functionCall.dispatchReceiver.isIt()) found = true
                "$UNCLAIMED.next" -> if (functionCall.dispatchReceiver.isIt() && loops > 0 && functionCall.leavesWhenOver()) found = true
                else -> if (called is FirNamedFunctionSymbol) lookInto(called, functionCall)
            }
            visitElement(functionCall)
        }

        private fun FirExpression?.isIt(): Boolean =
            when (this) {
                is FirPropertyAccessExpression -> calleeReference.toResolvedCallableSymbol() == holder
                is FirThisReceiverExpression -> calleeReference.boundSymbol?.let { it == holder || it.receives() == holder } == true
                is FirWrappedArgumentExpression -> expression.isIt()
                else -> false
            }

        private fun FirBasedSymbol<*>.receives(): FirBasedSymbol<*>? =
            (this as? FirReceiverParameterSymbol)?.containingDeclarationSymbol

        private fun FirFunctionCall.leavesWhenOver(): Boolean {
            val over = resolvedArgumentMapping?.entries?.firstOrNull { it.value.name.asString() == "over" }?.key ?: return false
            var leaves = false
            over.accept(Everything { if (it is FirBreakExpression || it is FirReturnExpression && it.target.labeledElement !in over.functions()) leaves = true })
            return leaves
        }

        private fun FirElement.functions(): Set<FirElement> = HashSet<FirElement>().also { all -> accept(Everything { all += it }) }

        @OptIn(SymbolInternals::class)
        private fun lookInto(
            called: FirNamedFunctionSymbol,
            call: FirFunctionCall,
        ) {
            val given =
                call.resolvedArgumentMapping.orEmpty().filterKeys { it.isIt() }.values.map { it.symbol } +
                    listOfNotNull(called.takeIf { call.extensionReceiver.isIt() })
            for (inside in given) {
                if (!seen.add(called to inside)) continue
                if (Emptied(inside, seen).also { called.fir.body?.accept(it) }.found) found = true
            }
        }
    }
}
