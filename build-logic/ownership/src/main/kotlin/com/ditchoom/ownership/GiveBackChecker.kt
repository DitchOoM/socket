package com.ditchoom.ownership

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.cfa.FirControlFlowChecker
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CFGNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CFGNodeWithSubgraphs
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CatchClauseEnterNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.ControlFlowGraph
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.FinallyBlockExitNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.FunctionCallExitNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.NormalPath
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.PostponedLambdaExitNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.UncaughtExceptionPath

/** What may be true of a value at a point, over all the ways to it. A set of bits: ways that meet add up. */
private const val HELD = 1
private const val PASSED = 2 // lent or given to a call: we cannot tell which
private const val GONE = 4

/** More than any function needs. A compile must end, whatever graph it meets. */
private const val SWEEPS = 100

/**
 * Rule 2, within one function: a value of an owned type that the function made or received is ended or handed on, on every way out.
 * A way out is a return, a `throw`, a call that only ever throws (`error`) or that checks (`require`), and the cancellation of a suspending
 * call, unless something in this function catches it. That any other call may throw is not counted.
 *
 * It says nothing when it cannot tell: once the value was stored, captured or returned it is somebody else's; once it was an argument it
 * may be, unless this function ends it itself further on, which shows that it was only lent.
 */
internal class GiveBackChecker(
    private val known: Known,
) : FirControlFlowChecker(MppCheckerKind.Common) {
    context(reporter: DiagnosticReporter, context: CheckerContext)
    override fun analyze(graph: ControlFlowGraph) {
        val function = graph.declaration as? FirFunction ?: return
        val nodes = ArrayList<CFGNode<*>>().also { collect(graph, it) }
        for (value in OwnedValues(known).of(function)) {
            val uses = Uses(value, known).also { function.body?.accept(it) }
            if (value.received == Received.Surely || Effect.Ended in uses.effects.values) Way(value, uses, nodes).check()
        }
    }

    /** The nodes of [graph] and of the lambdas that run in place in it; any other lambda is checked as a function of its own. */
    private fun collect(
        graph: ControlFlowGraph,
        into: MutableList<CFGNode<*>>,
    ) {
        for (node in graph.nodes) {
            into += node
            (node as? CFGNodeWithSubgraphs<*>)?.subGraphs?.forEach { if (it.isSubGraph) collect(it, into) }
        }
    }

    private class Way(
        private val value: OwnedValue,
        private val uses: Uses,
        private val nodes: List<CFGNode<*>>,
    ) {
        private val before = HashMap<CFGNode<*>, Int>()
        private val catches = nodes.filterIsInstance<CatchClauseEnterNode>().associateBy { it.fir }

        context(reporter: DiagnosticReporter, context: CheckerContext)
        fun check() {
            flow()
            val lost = nodes.firstOrNull { it is FunctionCallExitNode && lostByCancelling(it) }
            if (lost != null) {
                val by = (lost.fir as? FirFunctionCall)?.calleeReference?.name?.asString()
                return reporter.reportOn(value.source, OwnershipErrors.NOT_GIVEN_BACK, value.name, "is cancelled in $by")
            }
            val left = nodes.any { it.isExitOf(value.scope) && heldAt(it) }
            if (left) return reporter.reportOn(value.source, OwnershipErrors.NOT_GIVEN_BACK, value.name, "returns")
            val thrown = nodes.any { it.fir in uses.throws && heldAt(it) && !uses.isGuarded(it.fir) && !uses.isCaught(it.fir) }
            if (thrown) reporter.reportOn(value.source, OwnershipErrors.NOT_GIVEN_BACK, value.name, "throws")
        }

        private fun heldAt(node: CFGNode<*>) = !node.isDead && (before[node] ?: 0) and HELD != 0

        private fun CFGNode<*>.isExitOf(scope: FirElement) = this === owner.exitNode && owner.declaration === scope

        private fun lostByCancelling(node: CFGNode<*>): Boolean {
            val call = node.fir as? FirFunctionCall ?: return false
            if (node.isDead || !call.suspends() || !uses.isOnTheWay(call) || uses.isGuarded(call) || uses.isCaught(call)) return false
            val now = before[node] ?: 0
            val effect = uses.effects[call]
            return when {
                effect == Effect.Ended || effect == Effect.HandedOn -> false
                effect == null && now == HELD -> true
                effect == Effect.Argument || now and PASSED != 0 -> now and GONE == 0 && endedAfter(node)
                else -> false
            }
        }

        private fun FirFunctionCall.suspends() = calleeReference.toResolvedCallableSymbol()?.rawStatus?.isSuspend == true

        /** Whether this function ends the value itself on some way on from [node]. */
        private fun endedAfter(node: CFGNode<*>): Boolean {
            val seen = hashSetOf(node)
            val open = ArrayDeque(listOf(node))
            while (open.isNotEmpty()) {
                val from = open.removeFirst()
                for (next in from.followingNodes) {
                    if (next.isDead || next.edgeFrom(from).kind.isBack || !seen.add(next)) continue
                    if (uses.effects[next.fir] == Effect.Ended) return true
                    open += next
                }
            }
            return false
        }

        /** Follows the value from where it starts, over and over until nothing changes: a loop needs its own end. */
        private fun flow() {
            val after = HashMap<CFGNode<*>, Int>()
            val thrownInto = HashMap<CFGNode<*>, Int>()
            repeat(SWEEPS) {
                var changed = false
                for (node in nodes) {
                    val now = arriving(node, after) or (thrownInto[node] ?: 0)
                    before[node] = now
                    val effect = uses.effects[node.fir]?.takeIf { uses.takesPlaceAt(node) }
                    val then =
                        when {
                            node.fir === value.start && value.startsAt(node) -> HELD
                            effect == Effect.Argument -> (now and HELD.inv()) or PASSED
                            effect != null -> GONE
                            else -> now
                        }
                    if (uses.mayThrow(node) && effect == null) {
                        // It may have thrown: the handlers around it find the value as it was before it.
                        for (handler in uses.handlers[node.fir].orEmpty().mapNotNull { catches[it] }) {
                            val had = thrownInto[handler] ?: 0
                            thrownInto[handler] = had or now
                            if (had or now != had) changed = true
                        }
                    }
                    if (after.put(node, then) != then) changed = true
                }
                if (!changed) return
            }
        }

        private fun arriving(
            node: CFGNode<*>,
            after: Map<CFGNode<*>, Int>,
        ): Int {
            if (node is CatchClauseEnterNode) return 0
            var all = 0
            var heldOnAll = HELD
            for (from in node.previousNodes) {
                val edge = node.edgeFrom(from)
                if (!edge.kind.usedInCfa || edge.kind.isDead || edge.label == UncaughtExceptionPath) continue
                var state = after[from] ?: continue
                // A finally block joins ways that part again behind it: which one held the value is not known any more.
                if (from is FinallyBlockExitNode && edge.label != NormalPath) state = state and HELD.inv()
                all = all or state
                heldOnAll = heldOnAll and state
            }
            // A call and the lambdas that ran in place in it are not ways to choose from: what one of them ended is ended.
            val together = node is FunctionCallExitNode || node is PostponedLambdaExitNode
            return if (together) (all and HELD.inv()) or (if (all == 0) 0 else heldOnAll) else all
        }
    }
}
