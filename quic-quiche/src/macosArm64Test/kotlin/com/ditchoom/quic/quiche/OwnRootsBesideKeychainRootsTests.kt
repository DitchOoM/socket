@file:OptIn(ExperimentalForeignApi::class, InternalSocketApi::class, InsecureTlsApi::class) // the chain alone is asked about

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.appleJudge
import com.ditchoom.transport.tls.evaluateWithSecTrust
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFArrayRefVar
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.Security.SecCertificateCopyData
import platform.Security.SecTrustCopyAnchorCertificates
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail

/**
 * Authorities of the app's own are added to the system's. macOS lists its roots, so one of them can be asked about; reading the list changes
 * nothing.
 */
class OwnRootsBesideKeychainRootsTests {
    @Test
    fun aRootOfTheSystemsStillCounts() =
        recordedBlocking {
            val own = TrustedRoots.systemAnd(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") }
            val system = appleJudge(emptyList(), HostnameCheck.Skipped)
            val beside = appleJudge(own.certificates, HostnameCheck.Skipped)
            val roots = systemRoots()
            // No root may be a server's certificate, but the refusal differs: "not permitted for this usage" for one the system knows, "not
            // trusted" for one it does not.
            val stranger = ChainJudge { name, chain -> evaluateWithSecTrust(name, chain, anchors = listOf(roots.last().toReadBuffer())) }
            val known =
                assertNotNull(
                    roots.dropLast(1).firstOrNull { system.answerFor(it) != stranger.answerFor(it) },
                    "no root is told from a stranger by its refusal",
                )
            assertEquals(system.answerFor(known), beside.answerFor(known))
        }

    private suspend fun ChainJudge.answerFor(root: ByteArray): String = judge(HOST, listOf(root.toReadBuffer())).toString()

    private fun systemRoots(): List<ByteArray> =
        memScoped {
            val listed = alloc<CFArrayRefVar>()
            SecTrustCopyAnchorCertificates(listed.ptr).let { if (it != 0) fail("SecTrustCopyAnchorCertificates: $it") }
            val roots = listed.value
            List(CFArrayGetCount(roots).toInt()) { at ->
                val der = SecCertificateCopyData(CFArrayGetValueAtIndex(roots, at.toLong())?.reinterpret())
                val bytes = CFDataGetBytePtr(der)?.readBytes(CFDataGetLength(der).toInt()) ?: ByteArray(0)
                CFRelease(der)
                bytes
            }.also { CFRelease(roots) }
        }

    private fun ByteArray.toReadBuffer(): ReadBuffer = BufferFactory.managed().wrap(this)

    private companion object {
        const val HOST = "example.test"
    }
}
