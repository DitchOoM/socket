package com.ditchoom.ownership

import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirCatch
import org.jetbrains.kotlin.fir.expressions.FirEqualityOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirOperation
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.expressions.FirStringConcatenationCall
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.CFGNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.FunctionCallExitNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.FunctionEnterNode
import org.jetbrains.kotlin.fir.resolve.dfa.cfg.VariableDeclarationExitNode
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirLocalPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.isNothing
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid

/** What one use of an owned value does with it. */
internal enum class Effect { Ended, HandedOn, Argument }

/**
 * A value this function has to end or hand on: a `val` set from a call, or what the `fold` of an outcome gives its lambda.
 *
 * [Received.Surely] from a constructor, a call that suspends (it dialled, opened or read: a getter does not wait) or one that `ownership.txt`
 * says makes one. Any other call may only show what somebody else owns, so there the value counts when this function ends it itself.
 */
internal class OwnedValue(
    val symbol: FirVariableSymbol<*>,
    val endedBy: Set<String>,
    val start: FirElement,
    val scope: FirFunction,
    val lambdas: Set<FirAnonymousFunction>,
    val source: KtSourceElement?,
    val received: Received,
) {
    val name = symbol.name.asString()

    fun startsAt(node: CFGNode<*>) = node is VariableDeclarationExitNode || node is FunctionEnterNode
}

internal enum class Received { Surely, Perhaps }

/** Finds the [OwnedValue]s of a function and of the lambdas in it; classes and functions declared inside are checked by themselves. */
internal class OwnedValues(
    private val known: Known,
) : FirVisitorVoid() {
    private val found = ArrayList<OwnedValue>()
    private val functions = ArrayDeque<FirFunction>()

    fun of(function: FirFunction): List<OwnedValue> {
        functions += function
        function.body?.accept(this)
        return found
    }

    override fun visitElement(element: FirElement) {
        if (element is FirClass || element is FirFunction && element !is FirAnonymousFunction) return
        element.acceptChildren(this)
    }

    override fun visitProperty(property: FirProperty) {
        val made = property.initializer
        if (property.symbol is FirLocalPropertySymbol && property.isVal && made is FirFunctionCall) {
            add(property.symbol, property.returnTypeRef.coneType, property, property.source, made)
        }
        property.acceptChildren(this)
    }

    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        val called = functionCall.calleeReference.toResolvedCallableSymbol()
        if (called?.name?.asString() == "fold" && known.isOneOf(called, known.rules.unwraps)) {
            val ok = (functionCall.arguments.firstOrNull() as? FirAnonymousFunctionExpression)?.anonymousFunction
            val given = ok?.valueParameters?.singleOrNull()
            if (given != null) {
                functions += ok
                add(given.symbol, given.returnTypeRef.coneType, ok, given.source ?: ok.source, functionCall)
                functions.removeLast()
            }
        }
        functionCall.acceptChildren(this)
    }

    override fun visitAnonymousFunction(anonymousFunction: FirAnonymousFunction) {
        functions += anonymousFunction
        anonymousFunction.acceptChildren(this)
        functions.removeLast()
    }

    private fun add(
        symbol: FirVariableSymbol<*>,
        type: ConeKotlinType,
        start: FirElement,
        source: KtSourceElement?,
        from: FirFunctionCall,
    ) {
        val endedBy = known.endsOf(type) ?: return
        if (type.isMarkedNullable) return
        val received = known.received(from) ?: return
        val lambdas = functions.filterIsInstance<FirAnonymousFunction>().toSet()
        found += OwnedValue(symbol, endedBy, start, functions.last(), lambdas, source, received)
    }
}

/** Every use of [value] in a function: its effect, and which handlers stand around each call. */
internal class Uses(
    private val value: OwnedValue,
    private val known: Known,
) : FirVisitorVoid() {
    val effects = HashMap<FirElement, Effect>()

    /** The catch blocks for any throw around this call. One for a certain failure says that somebody expects it, not from which call. */
    val handlers = HashMap<FirElement, List<FirCatch>>()
    /** What throws whatever happens, or when a check fails. */
    val throws = HashSet<FirElement>()
    private val guarded = HashSet<FirElement>()
    private val inRunCatching = HashSet<FirElement>()

    private var around = emptyList<FirCatch>()
    private var shields = 0
    private var catchings = 0
    private val calls = ArrayDeque<FirElement>()

    /** Whether a cancellation in [element] still ends or hands on the value, or cannot happen there. */
    fun isGuarded(element: FirElement) = element in guarded

    /** Whether what [element] throws goes no further than this function: a `catch` or `runCatching` has it, and the value is still there. */
    fun isCaught(element: FirElement): Boolean {
        val seen = if (element in throws) SEE_A_FAILURE else SEE_CANCELLATION
        return element in inRunCatching || handlers[element].orEmpty().any { it.type() in seen }
    }

    fun mayThrow(node: CFGNode<*>) = node is FunctionCallExitNode || node.fir is FirThrowExpression

    /** Whether this function itself makes the call, and not something it only stores or starts. */
    fun isOnTheWay(call: FirFunctionCall) = call in handlers

    /** Whether the effect of [node]'s element happens at this node: a call's when it returns. */
    fun takesPlaceAt(node: CFGNode<*>) = node.fir !is FirFunctionCall || node is FunctionCallExitNode

    override fun visitElement(element: FirElement) {
        if (element is FirDeclaration && (element is FirClass || element is FirFunction)) return captured(element)
        element.acceptChildren(this)
    }

    override fun visitAnonymousFunction(anonymousFunction: FirAnonymousFunction) {
        if (anonymousFunction.invocationKind == null && anonymousFunction !in value.lambdas) return captured(anonymousFunction)
        anonymousFunction.acceptChildren(this)
    }

    override fun visitFunctionCall(functionCall: FirFunctionCall) {
        val called = functionCall.calleeReference.toResolvedCallableSymbol()
        if (shields > 0 || functionCall.answersAnyway(known)) guarded += functionCall
        handlers[functionCall] = around
        if (catchings > 0) inRunCatching += functionCall
        if (functionCall.resolvedType.isNothing || called?.idText() in CHECKS) throws += functionCall
        val catching = called?.idText() == RUN_CATCHING && functionCall.arguments.none { it.isOfTheValue() }
        val beyond = around
        if (catching) {
            catchings++
            around = emptyList()
        }
        calls += functionCall
        val shielded = functionCall.isShielded(known)
        if (shielded) shields++
        val receiver = functionCall.explicitReceiver
        val takes = known.isOneOf(called, known.rules.takers) || called is FirConstructorSymbol
        when {
            receiver == null -> Unit
            !receiver.isTheValue() -> receiver.accept(this)
            called?.name?.asString().let { it in value.endedBy || it == "use" } -> effects[functionCall] = Effect.Ended
            takes -> effects[functionCall] = Effect.HandedOn
            functionCall.extensionReceiver != null -> effects[functionCall] = Effect.Argument
        }
        for (argument in functionCall.arguments) {
            when {
                !argument.isTheValue() -> argument.accept(this)
                takes -> effects[functionCall] = Effect.HandedOn
                else -> effects[functionCall] = Effect.Argument
            }
        }
        if (catching) {
            catchings--
            around = beyond
        }
        if (shielded) shields--
        calls.removeLast()
    }

    override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
        if (propertyAccessExpression.isTheValue()) {
            effects[propertyAccessExpression] = Effect.HandedOn
        } else {
            propertyAccessExpression.explicitReceiver?.takeUnless { it.isTheValue() }?.accept(this)
        }
    }

    override fun visitCallableReferenceAccess(callableReferenceAccess: FirCallableReferenceAccess) {
        if (callableReferenceAccess.explicitReceiver.isTheValue()) effects[callableReferenceAccess] = Effect.HandedOn
    }

    override fun visitSmartCastExpression(smartCastExpression: FirSmartCastExpression) = smartCastExpression.originalExpression.accept(this)

    override fun visitEqualityOperatorCall(equalityOperatorCall: FirEqualityOperatorCall) = looksAt(equalityOperatorCall.arguments)

    override fun visitStringConcatenationCall(stringConcatenationCall: FirStringConcatenationCall) =
        looksAt(stringConcatenationCall.arguments)

    override fun visitTypeOperatorCall(typeOperatorCall: FirTypeOperatorCall) {
        val looks = typeOperatorCall.operation == FirOperation.IS || typeOperatorCall.operation == FirOperation.NOT_IS
        if (looks) looksAt(typeOperatorCall.arguments) else typeOperatorCall.acceptChildren(this)
    }

    override fun visitThrowExpression(throwExpression: FirThrowExpression) {
        throws += throwExpression
        handlers[throwExpression] = around
        if (catchings > 0) inRunCatching += throwExpression
        throwExpression.acceptChildren(this)
    }

    override fun visitTryExpression(tryExpression: FirTryExpression) {
        val last = tryExpression.finallyBlock?.let(::gives) == true
        val outside = around
        val broad = tryExpression.catches.filter { it.seesCancellation() }
        // A finally that gives the value back runs before the handlers outside: none of them finds it held.
        val beyond = if (last) emptyList() else outside
        around = if (broad.any { it.type() in ALL }) broad else broad + beyond
        guarding(last || tryExpression.catches.any { it.seesCancellation() && gives(it.block) }, tryExpression.tryBlock)
        around = beyond
        tryExpression.catches.forEach { guarding(last, it) }
        around = outside
        tryExpression.finallyBlock?.accept(this)
    }

    private fun guarding(
        guards: Boolean,
        block: FirElement,
    ) {
        if (guards) block.accept(Everything { guarded += it })
        block.accept(this)
    }

    private fun looksAt(arguments: List<FirExpression>) = arguments.filterNot { it.isTheValue() }.forEach { it.accept(this) }

    /** Something that may run later, or never, has the value: it is not this function's alone any more. */
    private fun captured(by: FirElement) {
        var has = false
        by.accept(Everything { if (it is FirExpression && it.isTheValue()) has = true })
        if (has) effects[calls.lastOrNull() ?: by] = Effect.HandedOn
    }

    /** A lambda the value was made in, or that ends it or hands it on: what is thrown there before that is not made good behind it. */
    private fun FirExpression.isOfTheValue() =
        this is FirAnonymousFunctionExpression && (anonymousFunction in value.lambdas || gives(anonymousFunction.body ?: this))

    private fun gives(block: FirElement) = Uses(value, known).also { block.accept(it) }.effects.isNotEmpty()

    private fun FirExpression?.isTheValue(): Boolean =
        when (this) {
            is FirSmartCastExpression -> originalExpression.isTheValue()
            is FirPropertyAccessExpression -> calleeReference.toResolvedCallableSymbol() == value.symbol
            else -> false
        }
}

private fun FirCatch.type() =
    parameter.returnTypeRef.coneType.classId
        ?.asString()

internal fun FirCatch.seesCancellation() = type() in SEE_CANCELLATION

private const val RUN_CATCHING = "kotlin/runCatching"
private val CHECKS = setOf("kotlin/require", "kotlin/requireNotNull", "kotlin/check", "kotlin/checkNotNull")
private val ALL = setOf("kotlin/Throwable", "java/lang/Throwable")
private val SEE_A_FAILURE = ALL + setOf("kotlin/Exception", "kotlin/RuntimeException", "java/lang/Exception", "java/lang/RuntimeException")
private val SEE_CANCELLATION =
    SEE_A_FAILURE +
        setOf(
            "kotlin/IllegalStateException",
            "java/lang/IllegalStateException",
            "java/util/concurrent/CancellationException",
            "kotlin/coroutines/cancellation/CancellationException",
            "kotlinx/coroutines/CancellationException",
        )

internal class Everything(
    private val at: (FirElement) -> Unit,
) : FirVisitorVoid() {
    override fun visitElement(element: FirElement) {
        at(element)
        element.acceptChildren(this)
    }
}

/** Whether this call answers also a caller that was cancelled: `withContext(NonCancellable)`, but not with a dispatcher added to it. */
internal fun FirFunctionCall.answersAnyway(known: Known): Boolean =
    known.isOneOf(calleeReference.toResolvedCallableSymbol(), known.rules.guards) ||
        arguments.any { it.isTheShield() }

/** `withContext(NonCancellable)`, also as part of a sum of contexts, or a `guard` of `ownership.txt`: in its block no cancellation is seen. */
internal fun FirFunctionCall.isShielded(known: Known): Boolean {
    var shields = known.isOneOf(calleeReference.toResolvedCallableSymbol(), known.rules.guards)
    for (argument in arguments) {
        if (argument is FirAnonymousFunctionExpression) continue
        argument.accept(
            Everything {
                if (it is FirExpression && it.isTheShield()) shields = true
            },
        )
    }
    return shields
}

/** `NonCancellable`, by its own name or another. */
private fun FirExpression.isTheShield() =
    (this is FirResolvedQualifier || this is FirPropertyAccessExpression) &&
        resolvedType.classId?.asString() == "kotlinx/coroutines/NonCancellable"
