@file:OptIn(InternalOutcomeApi::class)

package com.ditchoom.testsuite.failures

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Status
import com.ditchoom.io.LocalStall
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.quic.QuicLoss
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import java.io.File
import java.lang.reflect.Modifier
import java.util.jar.JarFile
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One failure as a value: [name] is its class, with what was chosen for the parts its meaning can depend on. */
internal class Sample(
    val name: String,
    val value: Any,
)

/**
 * Every failure of every module on this classpath, made by reflection from the class files themselves, so that a failure somebody adds is in
 * the tables without anybody thinking of it: it is a row that the table lacks. A part of a sealed type or an enum is taken in each of its cases.
 */
internal object Samples {
    private val dialed = Dialed.Target(Dial("example.test", 443))

    private val address = SocketAddress(IpAddress.LoopbackV4, Port(443))

    /** What a part of these types is, whatever failure it is a part of: the failure's meaning does not hang on it. */
    private val given: Map<KClass<*>, Any> =
        mapOf(
            LinkWaits::class to LinkWaits.Completions, // its other cases hold a live descriptor, channel or wake
            Dialed::class to dialed,
            Dialed.Endpoint::class to Dialed.Endpoint(address, Dial("example.test", 443)),
            SocketAddress::class to address,
            PlatformDetail::class to PlatformDetail.None,
            LocalStall::class to LocalStall.Unsupported,
            Evidence::class to Evidence.None,
            EndCode::class to EndCode.None,
            PeerReason::class to PeerReason.None,
            LossKind::class to LossKind.Other,
            PeerCertificateRejection::class to PeerCertificateRejection.RejectedByVerifier("no"),
            Fields::class to Fields.Empty,
            Duration::class to 5.seconds,
            FailureKind::class to FailureKind.noConnection,
            Status::class to Status(404),
            TlsAlert::class to TlsAlert.HandshakeFailure,
            Throwable::class to IllegalStateException("thrown"),
            Exception::class to IllegalStateException("thrown"),
        )

    /** A failure inside a failure: one that passes, one that another network may change, one that says no, and an end of ours. */
    private val inner: List<Sample> =
        listOf(
            Sample("passes", NotOpened(TransportFailure.Connect.Refused(dialed), dialed)),
            Sample("notTrusted", Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier("no")))),
            Sample("saysNo", NoCommonProtocol(emptyList())),
            Sample("ours", End.WeFinished),
        )

    /** The parts whose number means something, by class and part. */
    private val numbers: Map<String, List<Pair<String, Any>>> =
        mapOf(
            "NoEphemeralPort.last" to listOf("any" to IoFault.ConnectCancelled),
            "RefusedByPeer.phase" to listOf(TlsIoPhase.Handshake, TlsIoPhase.Read).map { "$it" to it },
            "RefusedByPeerAs.phase" to listOf(TlsIoPhase.Handshake, TlsIoPhase.Read).map { "$it" to it },
            "HandshakeClosedByPeer.code" to listOf(0x0L, 0x1L, 0x2L, 0x3L, 0xaL, 0xbL).map { "0x${it.toString(16)}" to it },
            "RefusedByPeer.alert" to listOf(0, 40, 42, 46, 48, 70, 80, 90, 112, 116, 255).map { "$it" to TlsAlert(it) },
            "RefusedByPeerAs.oneOf" to
                listOf(
                    "both" to listOf(TlsAlert(46), TlsAlert(116)),
                    "one" to listOf(TlsAlert(46), TlsAlert(80)),
                    "none" to emptyList<TlsAlert>(),
                ),
            "AnsweredNo.status" to listOf(400, 401, 403, 404, 407, 500, 501, 511).map { "$it" to Status(it) },
            "Refused.status" to listOf(400, 401, 403, 404, 407, 500, 501, 511).map { "$it" to Status(it) },
            "AnsweredLater.status" to listOf(408, 425, 429, 502, 503, 504).map { "$it" to Status(it) },
            "QuicConnectionNeverMade.end" to
                listOf(
                    "HandshakeUnanswered" to End.Lost(LossKind.HandshakeUnanswered),
                    "AccessDenied" to End.Lost(QuicLoss.AccessDenied),
                    "ServerCertificateRefused" to End.Lost(QuicLoss.ServerCertificateRefused),
                    "EarlyDataRefused" to End.Lost(QuicLoss.EarlyDataRefused),
                    "HandshakeSendRefused" to End.Lost(QuicLoss.HandshakeSendRefused),
                ),
        )

    /** What reflection cannot find: a failure made by a function, and one that is what it wraps. */
    private val byHand: List<Sample> =
        listOf(
            Sample("End.Lost", End.Lost(LossKind.Other)),
            Sample("End.Lost(refusedForGood)", End.Lost.refusedForGood(LossKind.Other)),
            Sample("End.Lost(cause=passes)", End.Lost(LossKind.Other, lossOf(inner[0]))),
            Sample("End.Lost(cause=notTrusted)", End.Lost(LossKind.Other, lossOf(inner[1]))),
            Sample("End.Lost(cause=saysNo)", End.Lost(LossKind.Other, lossOf(inner[2]))),
        )

    private fun lossOf(sample: Sample): LossCause = LossCause.Failed(sample.value as Failure)

    /** Every failure there is, sorted by name. */
    val all: List<Sample> by lazy {
        (
            classes().filter { isFailure(it) }.flatMap { type -> casesOf(type.kotlin, 0).ifEmpty { error("$type: no way to make one") } } +
                byHand
        ).sortedBy { it.name }
    }

    /** The classes of this repository's published modules: none of a test or of a test kit. */
    private fun classes(): List<Class<*>> =
        System
            .getProperty("java.class.path")
            .split(File.pathSeparator)
            .map(::File)
            .filter { entry -> "/build/" in entry.path && TestModules.none { entry.path.substringBefore("/build/").endsWith(it) } }
            .flatMap(::namesIn)
            .distinct()
            .filter { it.startsWith("com.ditchoom.") && !it.startsWith("com.ditchoom.buffer") }
            // swallowed-cause-ok: a class that does not load here (another JDK's, an optional module's) is no failure this table can make
            .mapNotNull { runCatching { Class.forName(it, false, Samples::class.java.classLoader) }.getOrNull() }

    private fun namesIn(entry: File): List<String> =
        when {
            entry.isDirectory ->
                entry
                    .walk()
                    .filter { it.extension == "class" }
                    .map { it.relativeTo(entry).path }
                    .toList()
            entry.extension == "jar" ->
                JarFile(entry).use { jar ->
                    jar
                        .entries()
                        .asSequence()
                        .map { it.name }
                        .toList()
                }
            else -> emptyList()
        }.filter { it.endsWith(".class") && !it.startsWith("META-INF") }
            .map { it.removeSuffix(".class").replace('/', '.') }

    /** A stand-in that a recording reads back (`Recorded…`) is no failure of its own: the tables ask it beside the one it stands for. */
    private fun isFailure(type: Class<*>): Boolean =
        !Modifier.isAbstract(type.modifiers) &&
            !type.isInterface &&
            !type.isAnonymousClass &&
            !type.simpleName.startsWith("Recorded") &&
            type != End.Lost::class.java &&
            Failure::class.java.isAssignableFrom(type)

    /** [type] in each case its parts allow, one part at a time. */
    private fun casesOf(
        type: KClass<*>,
        depth: Int,
    ): List<Sample> {
        val name = nameOf(type)
        type.objectInstance?.let { return listOf(Sample(name, it)) }
        val make = maker(type)
        val parts = make.parameters
        val allowed = parts.associateWith { choices(type, it, depth) }
        if (allowed.values.any { it.isEmpty() }) return emptyList()
        val usual = allowed.mapValues { it.value.first() }
        val made =
            allowed.flatMap { (part, choices) ->
                if (choices.size < 2) emptyList() else choices.map { "$name(${part.name}=${it.name})" to usual + (part to it) }
            }
        val cases = made.ifEmpty { listOf(name to usual) }
        return cases.map { (label, with) -> Sample(label, make.callBy(with.mapValues { it.value.value })) }
    }

    /** How an app or a protocol makes one: a constructor for this library alone may be told what the other works out. */
    private fun maker(type: KClass<*>): KFunction<Any> {
        val primary = type.primaryConstructor
        val open = type.constructors.filter { it.visibility == KVisibility.PUBLIC }
        val make = if (primary != null && primary.visibility == KVisibility.INTERNAL && open.size == 1) open.single() else primary
        return checkNotNull(make) { "$type has no constructor" }.also {
            it.isAccessible =
                true
        }
    }

    private fun choices(
        owner: KClass<*>,
        part: KParameter,
        depth: Int,
    ): List<Sample> {
        val key = "${owner.simpleName}.${part.name}"
        numbers[key]?.let { all -> return all.map { Sample(it.first, it.second) } }
        val values = valuesOf(part.type, depth)
        // A wrapper is answered as what it holds is: one of each kind of answer will do, and the thing itself has its rows.
        if (part.type.classifier == TransportFailure::class && owner != NotOpened::class) return values.filter { it.name in Few }
        if (owner == NotOpened::class || depth > 0) return values
        return values.distinctBy { it.name.substringBefore('(') }
    }

    private fun valuesOf(
        type: KType,
        depth: Int,
    ): List<Sample> {
        val of = type.classifier as KClass<*>
        given[of]?.let { return listOf(Sample("given", it)) }
        if (of == Failure::class) return inner
        // A part that is a request that was not sent is one the layer above made of what the layer below said: it has the kind of that.
        if (of == RequestNotSent::class) return inner.map { Sample(it.name, RequestNotSent.Intercepted(it.value as Failure)) }
        if (of == End::class) return listOf(Sample("reset", End.PeerReset(EndCode.None)), Sample("ours", End.WeFinished))
        plain(of)?.let { return listOf(Sample("$it", it)) }
        if (depth == DEEPEST) return emptyList() // a type that holds itself: another of its cases does
        if (of.java.isEnum) return of.java.enumConstants.map { Sample("$it", it) }
        if (of.isSealed) return leavesOf(of).flatMap { casesOf(it, depth + 1) }
        return casesOf(of, depth + 1)
    }

    private fun leavesOf(type: KClass<*>): List<KClass<*>> =
        type.sealedSubclasses.sortedBy { nameOf(it) }.flatMap { if (it.isSealed || it.isAbstract) leavesOf(it) else listOf(it) }

    private fun plain(type: KClass<*>): Any? =
        when (type) {
            Int::class -> 1
            Long::class -> 1L
            Double::class -> 1.0
            Boolean::class -> true
            String::class -> "text"
            List::class -> emptyList<Any>()
            Set::class -> emptySet<Any>()
            Map::class -> emptyMap<Any, Any>()
            else -> null
        }

    /** The class's name without its package. */
    fun nameOf(type: KClass<*>): String =
        type.java.name
            .substringAfterLast('.')
            .replace('$', '.')

    private const val DEEPEST = 5
    private val Few =
        listOf("TransportFailure.Connect.Refused", "TransportFailure.Connect.NetworkUnreachable", "TransportFailure.Connect.Unclassified")
    private val TestModules = listOf("testkit", "testsuite", "testfixture")
}
