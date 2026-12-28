package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.cfa.FirControlFlowChecker
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CFGNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CFGNodeWithSubgraphs
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CatchClauseEnterNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.ControlFlowGraph
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.FunctionCallExitNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.VariableAssignmentNode
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.name.ClassId

private val TELLS =
    setOf(
        "kotlinx/coroutines/CompletableDeferred.complete",
        "kotlinx/coroutines/CompletableDeferred.completeExceptionally",
        "kotlinx/coroutines/CompletableJob.complete",
        "kotlin/coroutines/Continuation.resumeWith",
        "kotlin/coroutines/resume",
        "kotlin/coroutines/resumeWithException",
        "kotlinx/coroutines/CancellableContinuation.resume",
        "kotlinx/coroutines/resume",
    )

private val PARKS =
    setOf(
        "kotlinx/coroutines/suspendCancellableCoroutine",
        "kotlin/coroutines/suspendCoroutine",
        "kotlin/coroutines/intrinsics/suspendCoroutineUninterceptedOrReturn",
    )

private val ATOMICS = setOf("AtomicInt", "AtomicLong", "AtomicReference", "AtomicBoolean", "AtomicInteger")
private val ATOMIC_PACKAGES = setOf("kotlin.concurrent.atomics", "kotlin.concurrent", "java.util.concurrent.atomic")
private val LOADS = setOf("load", "get", "value", "getAcquire", "getPlain", "getOpaque", "toString")

/**
 * A waiter is let go, and what it was told of is written after that: on another thread it may run in between, and reads the state of before.
 * What counts as state is what is made to be read by other threads: an atomic or a volatile property. Not a flow, whose write is itself how a
 * waiter is told. What is written behind a suspension is another step of the work, and often the teller is itself the one who waits.
 */
internal class ToldTooEarlyChecker(
    private val known: Known,
    private val session: FirSession,
) : FirControlFlowChecker(MppCheckerKind.Common) {
    private val volatile = listOf("kotlin/concurrent/Volatile", "kotlin/jvm/Volatile").map { ClassId.fromString(it) }

    context(reporter: DiagnosticReporter, context: CheckerContext)
    override fun analyze(graph: ControlFlowGraph) {
        if (graph.declaration is FirFunction) return look(graph)
        // What a property of a class is set to belongs to the graph of the class.
        graph.nodes
            .flatMap { (it as? CFGNodeWithSubgraphs<*>)?.subGraphs.orEmpty() }
            .filter { it.declaration is FirProperty }
            .forEach { look(it) }
    }

    context(reporter: DiagnosticReporter, context: CheckerContext)
    private fun look(graph: ControlFlowGraph) {
        val nodes = nodesOf(graph)
        for (node in nodes) {
            val call = node.call() ?: continue
            if (node.isDead || !known.isOneOf(call.calleeReference.toResolvedCallableSymbol(), TELLS)) continue
            val home = node.lambdas()
            // A wait that this function itself is in goes on behind the block that parks it.
            if (home.any { it.parks(nodes) }) continue
            val late =
                sameTurn(node).firstNotNullOfOrNull { after ->
                    val there = after.lambdas()
                    // A lambda that is only stored runs at another time, and whether one that told was run at all its function knows alone.
                    after.writes()?.takeIf { there.containsAll(home) && (there - home).none { it.invocationKind == null } }?.let { after to it }
                } ?: continue
            reporter.reportOn(late.first.fir.source, OwnershipErrors.TOLD_TOO_EARLY, late.second)
        }
    }

    /** The shared property that this step writes. */
    private fun CFGNode<*>.writes(): String? =
        when (this) {
            is FunctionCallExitNode -> call()?.let { call -> atomic(call.explicitReceiver)?.takeIf { call.calleeReference.name.asString() !in LOADS } }
            is VariableAssignmentNode -> {
                val to = (fir.lValue as? FirPropertyAccessExpression)
                val symbol = to?.calleeReference?.toResolvedCallableSymbol()
                if (symbol is FirPropertySymbol && isVolatile(symbol)) symbol.name.asString() else to?.explicitReceiver?.let { atomic(it) }
            }
            else -> null
        }

    private fun atomic(of: FirExpression?): String? {
        val access = (if (of is FirSmartCastExpression) of.originalExpression else of) as? FirPropertyAccessExpression ?: return null
        val symbol = access.calleeReference.toResolvedCallableSymbol() as? FirVariableSymbol<*> ?: return null
        val type = symbol.resolvedReturnTypeRef.coneType.classId ?: return null
        val isAtomic = type.packageFqName.asString() in ATOMIC_PACKAGES && type.shortClassName.asString() in ATOMICS
        return if (isAtomic) symbol.name.asString() else null
    }

    private fun isVolatile(symbol: FirPropertySymbol) =
        volatile.any { symbol.hasAnnotation(it, session) || symbol.backingFieldSymbol?.hasAnnotation(it, session) == true }

    /** The lambdas of this function that the step stands in, the innermost first. */
    private fun CFGNode<*>.lambdas(): Set<FirAnonymousFunction> {
        val all = LinkedHashSet<FirAnonymousFunction>()
        var graph: ControlFlowGraph? = owner
        while (graph != null && graph.declaration is FirAnonymousFunction) {
            all += graph.declaration as FirAnonymousFunction
            graph = graph.enterNode.previousNodes.firstOrNull { it.owner !== graph }?.owner
        }
        return all
    }

    private fun FirAnonymousFunction.parks(nodes: List<CFGNode<*>>) =
        nodes.any { node ->
            val call = node.call()
            call != null && call.calleeReference.toResolvedCallableSymbol()?.idText() in PARKS && call.takes(this)
        }

    private fun FirFunctionCall.takes(lambda: FirAnonymousFunction) =
        arguments.any { (it as? FirAnonymousFunctionExpression)?.anonymousFunction === lambda }
}

private fun CFGNode<*>.call(): FirFunctionCall? = (this as? FunctionCallExitNode)?.fir as? FirFunctionCall

private fun nodesOf(graph: ControlFlowGraph): List<CFGNode<*>> =
    ArrayList<CFGNode<*>>().also { all ->
        fun collect(graph: ControlFlowGraph) {
            for (node in graph.nodes) {
                all += node
                (node as? CFGNodeWithSubgraphs<*>)?.subGraphs?.forEach { if (it.isSubGraph) collect(it) }
            }
        }
        collect(graph)
    }

/**
 * Every step that control may come to after [from] in the same turn: not behind a suspension, nor behind the end of a loop, nor in a `catch`, which
 * the graph enters from the beginning of its `try`, as if nothing in between had run.
 */
private fun sameTurn(from: CFGNode<*>): Set<CFGNode<*>> {
    val seen = LinkedHashSet<CFGNode<*>>()
    val open = ArrayDeque(listOf(from))
    while (open.isNotEmpty()) {
        val at = open.removeFirst()
        for (next in at.followingNodes) {
            val edge = next.edgeFrom(at)
            if (next.isDead || edge.kind.isDead || !edge.kind.usedInCfa || edge.kind.isBack || next is CatchClauseEnterNode || !seen.add(next)) continue
            if (next.call()?.calleeReference?.toResolvedCallableSymbol()?.rawStatus?.isSuspend != true) open += next
        }
    }
    return seen
}
