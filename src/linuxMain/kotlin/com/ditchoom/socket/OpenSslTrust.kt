package com.ditchoom.socket

import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*

/**
 * Loads the system's CA certificates into [context] from the first location this distribution has, and answers which
 * it was and how many roots it holds: Debian/Ubuntu, RHEL/Fedora/CentOS, OpenSUSE, Alpine/Arch, then the TLS
 * library's default paths.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun loadTrust(context: CPointer<SSL_CTX>?): TrustStoreUsed {
    for (location in CA_LOCATIONS) {
        if (SSL_CTX_load_verify_locations(context, location.file, location.directory) == 1) {
            return TrustStoreUsed.CaFile(location.file, location.directory, ssl_ctx_root_count(context))
        }
    }
    if (SSL_CTX_set_default_verify_paths(context) == 1) return TrustStoreUsed.DefaultPaths(ssl_ctx_root_count(context))
    throw SSLProtocolException("Failed to load CA certificates. Tried: ${CA_LOCATIONS.joinToString { it.file }}, and default paths")
}

/** Why X509 verification refused the chain: [code] is `SSL_get_verify_result`'s `X509_V_ERR_*`. */
@OptIn(ExperimentalForeignApi::class)
internal fun verdictOf(code: Long): ChainVerdict {
    val text = X509_verify_cert_error_string(code)?.toKString() ?: "X509 verify error $code"
    val fault =
        when (code.toInt()) {
            X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT, X509_V_ERR_UNABLE_TO_GET_ISSUER_CERT_LOCALLY,
            X509_V_ERR_DEPTH_ZERO_SELF_SIGNED_CERT, X509_V_ERR_SELF_SIGNED_CERT_IN_CHAIN,
            X509_V_ERR_UNABLE_TO_VERIFY_LEAF_SIGNATURE,
            -> ChainFault.UntrustedIssuer
            X509_V_ERR_CERT_HAS_EXPIRED -> ChainFault.Expired
            X509_V_ERR_CERT_NOT_YET_VALID -> ChainFault.NotYetValid
            X509_V_ERR_HOSTNAME_MISMATCH, X509_V_ERR_IP_ADDRESS_MISMATCH, X509_V_ERR_EMAIL_MISMATCH -> ChainFault.NameMismatch
            else -> ChainFault.Other
        }
    return ChainVerdict(fault, PlatformVerifyError.X509(code.toInt(), text))
}

/** The chain the server presented, leaf first: each certificate's subject and issuer, no key material. */
@OptIn(ExperimentalForeignApi::class)
internal fun presentedChain(ssl: CPointer<SSL>?): PresentedChain =
    memScoped {
        val length = ssl_peer_chain_length(ssl)
        if (length < 0) return PresentedChain.NotReported
        val name = allocArray<ByteVar>(NAME_LENGTH)

        fun nameAt(
            index: Int,
            issuer: Int,
        ): String = if (ssl_peer_chain_name(ssl, index, issuer, name, NAME_LENGTH) == 0) name.toKString() else "(unreadable)"
        PresentedChain.Certificates(List(length) { PresentedCertificate(subject = nameAt(it, 0), issuer = nameAt(it, 1)) })
    }

/** One CA file and the hashed directory beside it, as a distribution lays them out. */
private class CaLocation(
    val file: String,
    val directory: String,
)

private val CA_LOCATIONS =
    listOf(
        CaLocation("/etc/ssl/certs/ca-certificates.crt", "/etc/ssl/certs"),
        CaLocation("/etc/pki/tls/certs/ca-bundle.crt", "/etc/pki/tls/certs"),
        CaLocation("/etc/ssl/ca-bundle.pem", "/etc/ssl/certs"),
        CaLocation("/etc/ssl/cert.pem", "/etc/ssl/certs"),
    )

/** Room for one certificate name, as `X509_NAME_oneline` writes it. */
private const val NAME_LENGTH = 512
