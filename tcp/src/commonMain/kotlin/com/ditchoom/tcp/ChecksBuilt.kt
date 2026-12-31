package com.ditchoom.tcp

import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck

/** Which checks of a server this platform's TLS can make. It goes once every engine makes all of them. */
internal enum class ChecksBuilt {
    All,

    /** The system's roots with the name or without it, and none at all. */
    SystemRootsAlone,
}

internal expect val checksBuilt: ChecksBuilt

/** Ends a connect whose [check] this platform cannot make yet, before anything is resolved or dialled: it is never made in part. */
internal fun requireBuilt(check: CertificateCheck) {
    when (checksBuilt) {
        ChecksBuilt.All -> Unit
        ChecksBuilt.SystemRootsAlone -> if (!asksSystemRootsAlone(check)) throw TransportException(TlsFault.NotBuiltYet)
    }
}

/** Whether [check] looks at the server's chain, or at anything of it: only [CertificateCheck.Skipped] does not. */
@OptIn(InsecureTlsApi::class)
internal fun checksTheChain(check: CertificateCheck): Boolean = check != CertificateCheck.Skipped

@OptIn(InsecureTlsApi::class)
private fun asksSystemRootsAlone(check: CertificateCheck): Boolean =
    check == CertificateCheck.Skipped ||
        check == CertificateCheck.Required.Default ||
        check == CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)
