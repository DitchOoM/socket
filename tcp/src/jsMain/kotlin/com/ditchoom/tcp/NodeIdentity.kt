@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.TlsIdentity

/**
 * A [TlsIdentity] as Node's `key` / `cert` (PEM) or `pfx` / `passphrase` (PKCS#12) options. Node reads views of the caller's
 * buffers while it builds the secure context and keeps nothing: the identity buffers stay where they were.
 */
internal object NodeIdentity {
    /** Sets [identity] on [target], an options object for `tls.createSecureContext`, `tls.createServer` or `tls.connect`. */
    fun applyTo(
        identity: TlsIdentity,
        target: dynamic,
    ) {
        when (identity) {
            is TlsIdentity.Pem -> {
                target.cert = view(identity.chain)
                target.key = view(identity.privateKey)
            }
            is TlsIdentity.Pkcs12 -> {
                target.pfx = view(identity.store)
                target.passphrase = identity.password.concatToString()
            }
        }
    }

    /**
     * A secure context holding [identity] and, when given, [roots] as the CAs it trusts; Node's own roots otherwise.
     * Throws [TlsIdentityException] for an identity Node cannot use: this is where a wrong password, a key that is not the
     * certificate's, or text that is not PEM is found, once, instead of at every handshake.
     */
    fun context(
        identity: TlsIdentity,
        roots: Array<String>?,
    ): dynamic {
        val options: dynamic = js("({})")
        applyTo(identity, options)
        if (roots != null) options.ca = roots
        try {
            return nodeModule("tls").createSecureContext(options)
        } catch (e: Throwable) {
            throw TransportException(TransportFailure.Tls.IdentityUnusable(faultOf(e, identity)), e)
        }
    }

    private fun view(buffer: ReadBuffer) = buffer.asUint8Array(buffer.position(), buffer.remaining())

    private fun faultOf(
        failure: Throwable,
        identity: TlsIdentity,
    ): TlsIdentityFault {
        val text = (failure.asDynamic().message as? String).orEmpty().lowercase()
        val code = (failure.asDynamic().code as? String).orEmpty().lowercase()
        val said = "$text $code"
        return when {
            identity is TlsIdentity.Pkcs12 && listOf("mac verify", "bad decrypt", "bad_decrypt").any { it in said } ->
                TlsIdentityFault.WrongPassword
            "key values mismatch" in said || "key_values_mismatch" in said -> TlsIdentityFault.KeyDoesNotMatch
            "unsupported" in said || "unknown public key" in said -> TlsIdentityFault.UnsupportedKeyAlgorithm
            "no start line" in said || "no_start_line" in said -> TlsIdentityFault.Incomplete
            else -> TlsIdentityFault.Unreadable
        }
    }
}
