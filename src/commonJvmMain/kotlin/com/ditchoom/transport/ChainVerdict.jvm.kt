package com.ditchoom.transport

import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException

/** What a trust manager's refusal [failure] says of the chain: JSSE's, Conscrypt's, or the text of one that names nothing typed. */
@InternalSocketApi
fun chainVerdictOf(failure: Throwable): ChainVerdict {
    val causes = generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }.take(MAX_CAUSES).toList()
    val reasons = causes.filterIsInstance<CertPathValidatorException>().map { it.reason.toString() }.filter { it != "UNSPECIFIED" }
    val named =
        causes.firstOrNull { it is CertPathValidatorException || it is CertPathBuilderException || it is CertificateException } ?: failure
    causes.firstOrNull { it is NotForServer }?.let {
        return ChainVerdict(ChainFault.NameMismatch, PlatformVerifyError.CertPath("NotForServer", it.message.orEmpty()))
    }
    val texts = causes.map { it.message.orEmpty() }
    val fault =
        when {
            "EXPIRED" in reasons || causes.any { it is CertificateExpiredException } -> ChainFault.Expired
            "NOT_YET_VALID" in reasons || causes.any { it is CertificateNotYetValidException } -> ChainFault.NotYetValid
            causes.any { it is CertPathBuilderException } || texts.any(::mentionsUntrustedIssuer) -> ChainFault.UntrustedIssuer
            texts.any(::mentionsNameMismatch) -> ChainFault.NameMismatch
            else -> ChainFault.Other
        }
    return ChainVerdict(
        fault,
        PlatformVerifyError.CertPath(reasons.firstOrNull() ?: named.javaClass.simpleName, named.message.orEmpty()),
    )
}

// "unable to find valid certification path" (JDK PKIX), "Trust anchor for certification path not found." (Conscrypt).
private fun mentionsUntrustedIssuer(text: String): Boolean =
    text.contains("unable to find valid certification path") || text.contains("Trust anchor for certification path not found")

// The HTTPS endpoint identification's messages: "No subject alternative names matching IP address ...", "No name matching ..." (JDK),
// "No subjectAltNames on the certificate match" (Conscrypt).
private fun mentionsNameMismatch(text: String): Boolean =
    listOf("No subject alternative", "No name matching", "No subjectAltNames").any { text.contains(it, ignoreCase = true) }

private const val MAX_CAUSES = 16
