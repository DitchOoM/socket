package com.ditchoom.ownership

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.lookupSuperTypes
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.name.ClassId

/**
 * The [rules] as they hold for the types and functions of a module: what `ownership.txt` says of a class is true of whatever extends it, and
 * what it says of a function is true of whatever overrides it.
 */
internal class Known(
    private val session: FirSession,
    val rules: Rules,
) {
    private val above = HashMap<ClassId, List<String>>()

    /** [id] and every type above it, itself first. A class inside a function has no name to find it by: it is only itself. */
    private fun withAbove(id: ClassId): List<String> {
        if (id.isLocal) return listOf(id.asString())
        return above.getOrPut(id) {
            val symbol = session.symbolProvider.getClassLikeSymbolByClassId(id) as? FirClassSymbol<*>
            val types = symbol?.let { lookupSuperTypes(it, lookupInterfaces = true, deep = true, useSiteSession = session) }.orEmpty()
            listOf(id.asString()) + types.mapNotNull { it.classId?.asString() }
        }
    }

    /** The functions that end a [type], or null when nobody has to. */
    fun endsOf(type: ConeKotlinType?): Set<String>? {
        val ends = withAbove(type?.classId ?: return null).mapNotNull { rules.owned[it] }
        return if (ends.isEmpty()) null else ends.flatten().toSet()
    }

    /** The owned type that [type] is, or carries as an argument (`Outcome<TcpConnection>`). */
    fun ownedIn(type: ConeKotlinType): String? =
        type.classId?.takeIf { endsOf(type) != null || carries(type) }?.asString()?.substringAfterLast('/')
            ?: (type as? ConeClassLikeType)?.typeArguments?.firstNotNullOfOrNull { argument -> argument.type?.let(::ownedIn) }

    private fun carries(type: ConeKotlinType) = type.classId?.let { id -> withAbove(id).any { it in rules.carriers } } == true

    /** Whether [called] is one of [names], or overrides one. */
    fun isOneOf(
        called: FirCallableSymbol<*>?,
        names: Set<String>,
    ): Boolean {
        val id = called?.idText() ?: return false
        if (id in names) return true
        val of = called.callableId?.classId ?: return false
        val name = id.substringAfterLast('.')
        return withAbove(of).any { "$it.$name" in names }
    }

    /** How surely what [call] answers is the caller's; null when nobody has to end it. */
    fun received(call: FirFunctionCall): Received? {
        val called = call.calleeReference.toResolvedCallableSymbol() ?: return null
        if (isOneOf(called, rules.unwraps)) return (call.explicitReceiver as? FirFunctionCall)?.let { received(it) }
        // A part of what a lambda was given (`forEach { (key, link) -> }`) is shown, not made.
        val whole = (call.explicitReceiver as? FirPropertyAccessExpression)?.calleeReference?.toResolvedCallableSymbol()
        if (call.calleeReference.name.asString().startsWith("component") && whole is FirValueParameterSymbol) return null
        val madeOn = (call.explicitReceiver as? FirFunctionCall)?.calleeReference?.toResolvedCallableSymbol()
        if (madeOn != null && isOneOf(madeOn, rules.collected)) return null
        val makes = called is FirConstructorSymbol || called.rawStatus.isSuspend || isOneOf(called, rules.makers)
        return if (makes) Received.Surely else Received.Perhaps
    }
}
