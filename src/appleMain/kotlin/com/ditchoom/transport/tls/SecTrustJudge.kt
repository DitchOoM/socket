@file:OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)

package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SystemTrustFailure
import com.ditchoom.transport.tls.InsecureTlsApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreFoundation.CFArrayAppendValue
import platform.CoreFoundation.CFArrayCreateMutable
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFErrorCopyDescription
import platform.CoreFoundation.CFErrorGetCode
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeArrayCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Security.SecCertificateCopyData
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecCertificateRef
import platform.Security.SecPolicyCreateSSL
import platform.Security.SecTrustCreateWithCertificates
import platform.Security.SecTrustEvaluateAsyncWithError
import platform.Security.SecTrustGetCertificateAtIndex
import platform.Security.SecTrustGetCertificateCount
import platform.Security.SecTrustRef
import platform.Security.SecTrustRefVar
import platform.Security.SecTrustSetAnchorCertificates
import platform.Security.SecTrustSetAnchorCertificatesOnly
import platform.Security.SecTrustSetNetworkFetchAllowed
import platform.Security.errSecSuccess
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import kotlin.concurrent.AtomicInt
import kotlin.coroutines.resume

/**
 * [TrustedRoots.System]: the chain evaluated by Security.framework against the device trust
 * store with an SSL policy for the server name.
 *
 * Evaluated with `SecTrustEvaluateAsyncWithError`, called from the dispatch queue it answers on (its
 * documented contract). It may fetch revocation data or intermediates and answers when it is done. The coroutine suspends cancellably on that answer and
 * holds no thread meanwhile; the synchronous `SecTrustEvaluateWithError` blocked one, and could not be
 * interrupted, so a slow evaluation held the connect past its deadline and past its cancellation.
 * (Available on every Apple target built here: macOS 10.15, iOS 13, tvOS 13, watchOS 6.)
 *
 * The chain's Core Foundation objects are released when BOTH the call into Security.framework has
 * returned and its callback has run, in whichever order those happen ([TwoPartyHold]), and whether or
 * not anything is still waiting: a cancelled evaluation is abandoned, not freed under Security.framework.
 * Releasing them from the callback alone is a use-after-free: the callback is delivered on a concurrent
 * queue and can run on another thread while `SecTrustEvaluateAsyncWithError` is still executing, which
 * then touches the trust object it was given (the crash was in `dispatch_group_leave` under
 * `SecTrustEvaluateIfNecessaryFastAsync`, inside that call).
 * Every certificate is copied into a CFData before the call, so nothing here refers to the caller's
 * buffers once it has started.
 */
@InternalSocketApi
val appleSystemJudge =
    ChainJudge { serverName, chain -> evaluateWithSecTrust(serverName, chain) }

/** [appleSystemJudge] with the authorities of [pems], a PEM block each, beside the device's roots, and with the server's name as [hostname] says. */
@InternalSocketApi
fun appleJudge(
    pems: List<String>,
    hostname: HostnameCheck,
): ChainJudge {
    if (pems.isEmpty() && hostname == HostnameCheck.Required) return appleSystemJudge
    val beside = AnchorsAsked.BesideTheSystems(pems.map(::certificateIn))
    return ChainJudge { serverName, chain -> evaluate(serverName, chain, beside, hostname, ChainRole.Server) }
}

/**
 * [appleJudge] for the chain of a [role]: a client's is judged under the SSL policy of client authentication, which names no host.
 */
@InternalSocketApi
fun appleJudgeAs(
    pems: List<String>,
    hostname: HostnameCheck,
    role: ChainRole,
): ChainJudge {
    if (pems.isEmpty() && hostname == HostnameCheck.Required && role == ChainRole.Server) return appleSystemJudge
    val beside = AnchorsAsked.BesideTheSystems(pems.map(::certificateIn))
    return ChainJudge { serverName, chain -> evaluate(serverName, chain, beside, hostname, role) }
}

/** The roots a chain may lead to. */
private sealed interface AnchorsAsked {
    val certificates: List<ReadBuffer>

    /** These, in place of the device's. None in production. */
    class Alone(
        override val certificates: List<ReadBuffer>,
    ) : AnchorsAsked

    /** The device's, and these. */
    class BesideTheSystems(
        override val certificates: List<ReadBuffer>,
    ) : AnchorsAsked
}

/** The Core Foundation objects an evaluation owns, released exactly once by whoever finishes with them. */
private class OwnedCf {
    private val objects = mutableListOf<CFTypeRef?>()

    fun <T : CFTypeRef?> keep(obj: T): T {
        objects += obj
        return obj
    }

    fun release() {
        objects.forEach { if (it != null) CFRelease(it) }
        objects.clear()
    }
}

/**
 * Something two parties each hold until they are done with it, released by whichever lets go last and
 * exactly once. Here the parties are the call into Security.framework and the callback it delivers; they
 * finish on different threads in either order, so the count is the only thing both can agree on.
 */
@InternalSocketApi
class TwoPartyHold(
    private val release: () -> Unit,
) {
    private val holders = AtomicInt(2)

    /** One party is done. The second call, from whichever thread, releases. */
    fun letGo() {
        if (holders.decrementAndGet() == 0) release()
    }
}

/** What building the trust object came to: one to evaluate, or the verdict that ends it before that. */
private sealed interface Prepared {
    class Ready(
        val trust: SecTrustRef,
        val owned: OwnedCf,
    ) : Prepared

    class Refused(
        val verdict: SystemTrustVerdict,
    ) : Prepared
}

/**
 * [serverName] is a `Host.certificateHost`, taken as it is: this parses no host. An IP address (IPv4, or IPv6 without
 * brackets or zone) is matched against the certificate's IP SANs, a name against its DNS SANs. [anchors], none in
 * production (the device's trust store decides), are the only roots trusted when given: a test pins its self-signed
 * certificate there to learn what the name check alone says, without touching a keychain or trust store.
 */
@InternalSocketApi
suspend fun evaluateWithSecTrust(
    serverName: String,
    chain: List<ReadBuffer>,
    anchors: List<ReadBuffer> = emptyList(),
): SystemTrustVerdict =
    evaluate(
        serverName,
        chain,
        if (anchors.isEmpty()) AnchorsAsked.BesideTheSystems(anchors) else AnchorsAsked.Alone(anchors),
        HostnameCheck.Required,
        ChainRole.Server,
    )

private suspend fun evaluate(
    serverName: String,
    chain: List<ReadBuffer>,
    anchors: AnchorsAsked,
    hostname: HostnameCheck,
    role: ChainRole,
): SystemTrustVerdict =
    when (val prepared = prepare(serverName, chain, anchors, hostname, role)) {
        is Prepared.Refused -> prepared.verdict
        is Prepared.Ready ->
            suspendCancellableCoroutine { continuation ->
                // Security.framework's contract (SecTrust.h): "this function MUST be called from that
                // queue" — the one the callback is delivered on. So the call itself is dispatched there
                // rather than made from whichever thread the coroutine happens to be on. Any work the
                // evaluation does inline (the header allows the callback to run synchronously) then
                // also happens on a dispatch thread, not on a coroutine dispatcher's.
                val queue = dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.convert(), 0u)
                val hold = TwoPartyHold(prepared.owned::release)
                dispatch_async(queue) {
                    val started =
                        SecTrustEvaluateAsyncWithError(prepared.trust, queue) { _, trusted, error ->
                            // Runs on a dispatch thread, once, possibly after the caller has gone (resuming
                            // a cancelled continuation is ignored) and possibly before the call that
                            // started it has returned, so it only lets go of its share of the objects.
                            val verdict =
                                when {
                                    trusted -> {
                                        val path = evaluatedPath(prepared.trust)
                                        SystemTrustVerdict.Trusted { path }
                                    }
                                    error == null -> untrusted(SystemTrustFailure.RefusedWithoutError)
                                    else -> {
                                        val description = CFBridgingRelease(CFErrorCopyDescription(error)).toString()
                                        untrusted(SystemTrustFailure.Refused(CFErrorGetCode(error).convert(), description))
                                    }
                                }
                            hold.letGo()
                            continuation.resume(verdict)
                        }
                    if (started != errSecSuccess) {
                        // The callback will not run, so its share is let go here.
                        hold.letGo()
                        continuation.resume(untrusted(SystemTrustFailure.TrustCreationFailed(started)))
                    }
                    // The call has returned: Security.framework is no longer executing with the trust.
                    hold.letGo()
                }
            }
    }

@OptIn(InsecureTlsApi::class) // HostnameCheck.Skipped is one of the answers
private fun prepare(
    serverName: String,
    chain: List<ReadBuffer>,
    anchors: AnchorsAsked,
    hostname: HostnameCheck,
    role: ChainRole,
): Prepared {
    val owned = OwnedCf()
    return memScoped {
        val certificates = owned.keep(CFArrayCreateMutable(null, chain.size.convert(), kCFTypeArrayCallBacks.ptr))
        for ((index, der) in chain.withIndex()) {
            val data = cfData(der)
            if (data == null) {
                owned.release()
                return@memScoped Prepared.Refused(untrusted(SystemTrustFailure.CopyFailed(index)))
            }
            owned.keep(data)
            val certificate = SecCertificateCreateWithData(null, data)
            if (certificate == null) {
                owned.release()
                return@memScoped Prepared.Refused(untrusted(SystemTrustFailure.UnreadableCertificate(index)))
            }
            owned.keep(certificate)
            CFArrayAppendValue(certificates, certificate)
        }
        // A policy without a name holds the certificate to everything else.
        val host =
            when (hostname) {
                HostnameCheck.Required -> owned.keep(CFStringCreateWithCString(null, serverName, kCFStringEncodingUTF8))
                HostnameCheck.Skipped -> null
            }
        // The SSL policy holds a certificate to the use it is for: a server's to serving, a client's to the client authentication it shows.
        val policy = owned.keep(SecPolicyCreateSSL(role == ChainRole.Server, host))
        val trust = alloc<SecTrustRefVar>()
        val created = SecTrustCreateWithCertificates(certificates, policy, trust.ptr)
        val made = trust.value
        if (created != errSecSuccess || made == null) {
            owned.release()
            return@memScoped Prepared.Refused(untrusted(SystemTrustFailure.TrustCreationFailed(created)))
        }
        owned.keep(made)
        // A client's chain names addresses of its own (an issuer's, a responder's): the server fetches from none of them.
        if (role == ChainRole.Client) SecTrustSetNetworkFetchAllowed(made, false)
        if (anchors.certificates.isNotEmpty()) {
            val roots = owned.keep(CFArrayCreateMutable(null, anchors.certificates.size.convert(), kCFTypeArrayCallBacks.ptr))
            for ((index, der) in anchors.certificates.withIndex()) {
                val data = cfData(der)
                val root = data?.let { SecCertificateCreateWithData(null, it) }
                data?.let { CFRelease(it) }
                if (root == null) {
                    owned.release()
                    return@memScoped Prepared.Refused(untrusted(SystemTrustFailure.UnreadableCertificate(index)))
                }
                owned.keep(root)
                CFArrayAppendValue(roots, root)
            }
            val alone = anchors is AnchorsAsked.Alone
            // Roots alone: the verdict is the name check's, so no revocation or intermediate fetch is made.
            if (alone) SecTrustSetNetworkFetchAllowed(made, false)
            val set = SecTrustSetAnchorCertificates(made, roots)
            if (set != errSecSuccess || SecTrustSetAnchorCertificatesOnly(made, alone) != errSecSuccess) {
                owned.release()
                return@memScoped Prepared.Refused(untrusted(SystemTrustFailure.TrustCreationFailed(set)))
            }
        }
        Prepared.Ready(made, owned)
    }
}

private fun untrusted(failure: SystemTrustFailure) = SystemTrustVerdict.Untrusted(failure)

/** A CFData holding [der]'s remaining bytes; null when CoreFoundation cannot allocate (`CFDataCreate`). */
private fun cfData(der: ReadBuffer) =
    memScoped {
        val length = der.remaining()
        val bytes = allocArray<UByteVar>(length)
        val start = der.position()
        for (i in 0 until length) bytes[i] = der[start + i].toUByte()
        CFDataCreate(null, bytes, length.convert())
    }

/**
 * The certificates of the path [trust] was evaluated by, the server's own first, the root last. `SecTrustCopyCertificateChain` says the same, from
 * iOS 15 and macOS 12 on; this one is on every version we run on.
 */
private fun evaluatedPath(trust: SecTrustRef): List<ReadBuffer> =
    (0 until SecTrustGetCertificateCount(trust)).mapNotNull { index ->
        SecTrustGetCertificateAtIndex(trust, index)?.let(::derOf)
    }

private fun derOf(certificate: SecCertificateRef): ReadBuffer? {
    val data = SecCertificateCopyData(certificate) ?: return null
    val length = CFDataGetLength(data).toInt()
    val bytes = CFDataGetBytePtr(data)
    val copy = BufferFactory.managed().allocate(length.bytes)
    if (bytes != null) for (i in 0 until length) copy.writeByte(bytes[i].toByte()).let { }
    CFRelease(data)
    copy.resetForRead()
    return copy
}
