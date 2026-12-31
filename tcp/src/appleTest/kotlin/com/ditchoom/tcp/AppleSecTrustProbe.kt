@file:OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)

package com.ditchoom.tcp

import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFArrayAppendValue
import platform.CoreFoundation.CFArrayCreateMutable
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFErrorGetCode
import platform.CoreFoundation.CFErrorRefVar
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeArrayCallBacks
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecPolicyCreateSSL
import platform.Security.SecTrustCreateWithCertificates
import platform.Security.SecTrustEvaluateWithError
import platform.Security.SecTrustRefVar
import platform.Security.SecTrustSetAnchorCertificates
import platform.Security.SecTrustSetAnchorCertificatesOnly
import platform.Security.SecTrustSetNetworkFetchAllowed
import platform.Security.errSecSuccess
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.reflect.KClass

/**
 * Whether Security.framework can evaluate a certificate chain at all in this process.
 *
 * A test binary run by `simctl spawn --standalone` has no trust daemon (`trustd`) to ask, so every evaluation answers
 * errSecInternal (-26276), the valid cases included. A test that expects a refusal then passes for the wrong reason and one
 * that expects an acceptance fails, so neither says anything about the code under test. This evaluates one case that must
 * be accepted (the test certificate as its own only anchor, for `localhost`) once per process; a test that depends on trust
 * asks [secTrustCannotRun] first, which records a loud skip when that case is not accepted and has the caller skip the
 * body, so a refusal is asserted only after the probe has shown the system can accept.
 */
internal object AppleSecTrustProbe {
    /** Null when a known-good case is accepted; otherwise what it came to. */
    val whyItCannot: String? by lazy { probe() }

    private fun probe(): String? =
        memScoped {
            val base64 =
                CompliantTestCertificate.made.certPem
                    .lines()
                    .filterNot { it.startsWith("-----") }
                    .joinToString("")
            val der = Base64.decode(base64)
            val data = der.usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), der.size.convert()) }
            val certificate = SecCertificateCreateWithData(null, data)
            data?.let { CFRelease(it) }
            if (certificate == null) return@memScoped "the probe certificate is unreadable"
            val array = CFArrayCreateMutable(null, 1, kCFTypeArrayCallBacks.ptr)
            CFArrayAppendValue(array, certificate)
            val host = CFStringCreateWithCString(null, "localhost", kCFStringEncodingUTF8)
            val policy = SecPolicyCreateSSL(true, host)
            val trust = alloc<SecTrustRefVar>()
            val created = SecTrustCreateWithCertificates(array, policy, trust.ptr)
            val made = trust.value
            val outcome =
                if (created != errSecSuccess || made == null) {
                    "SecTrustCreateWithCertificates answered $created"
                } else {
                    SecTrustSetNetworkFetchAllowed(made, false)
                    if (SecTrustSetAnchorCertificates(made, array) != errSecSuccess ||
                        SecTrustSetAnchorCertificatesOnly(made, true) != errSecSuccess
                    ) {
                        "the probe anchor could not be set"
                    } else {
                        val error = alloc<CFErrorRefVar>()
                        if (SecTrustEvaluateWithError(made, error.ptr)) {
                            null
                        } else {
                            "a known-good self-anchored certificate was refused with OSStatus ${error.value?.let {
                                CFErrorGetCode(
                                    it,
                                ).convert<Long>()
                            }}"
                        }
                    }
                }
            made?.let { CFRelease(it) }
            CFRelease(policy)
            CFRelease(host)
            CFRelease(array)
            CFRelease(certificate)
            outcome
        }
}

/**
 * True, after recording a loud skip for [site], when trust evaluation does not work here: the caller returns without
 * running the test body. False when [AppleSecTrustProbe] showed it works, and the test goes on.
 */
internal fun secTrustCannotRun(site: KClass<*>): Boolean {
    val why = AppleSecTrustProbe.whyItCannot ?: return false
    recordSkip(
        site,
        SkipReason.SimulatorLacksNetworkServices(
            "SecTrust cannot evaluate here ($why): no trust daemon, as in a simulator launched by `simctl spawn " +
                "--standalone`; set IOS_SIMULATOR_BOOTED_UDID to a booted simulator to run these. A refusal asserted " +
                "here would pass for the wrong reason, so the test did not run",
        ),
    )
    return true
}

/**
 * What this host cannot provide. Outside a simulator both are the host's own (a Mac with node and a trust daemon), as before;
 * in one, node is on the PATH of a spawned shell only if the host put it there, and trust needs [AppleSecTrustProbe]'s daemon.
 */
internal actual fun hostLacks(need: HostNeed): String? {
    if (!isRunningInSimulator()) return null
    return when (need) {
        HostNeed.Sockets, HostNeed.ResetNamedDuringWrites -> null
        HostNeed.NodeTlsServer ->
            if (NodeExecutable.found != null) null else "the test starts a Node.js TLS server with `popen(node)`: ${NodeExecutable.tried}"
        HostNeed.TrustEvaluation ->
            AppleSecTrustProbe.whyItCannot?.let {
                "SecTrust cannot evaluate here ($it): no trust daemon, as in a simulator launched by `simctl spawn " +
                    "--standalone`; set IOS_SIMULATOR_BOOTED_UDID to a booted simulator to run these. A refusal asserted " +
                    "here would pass for the wrong reason, so the test did not run"
            }
    }
}
