package com.ditchoom.tcp

/** What a test TLS server does with a client's ALPN offer. */
internal sealed interface ServerAlpn {
    /** Picks the first of [protocols] the client offered; a client offering none of them gets `no_application_protocol`. */
    class Supports(
        val protocols: List<String>,
    ) : ServerAlpn

    /** Implements no ALPN: the offer is ignored. */
    data object Absent : ServerAlpn
}

/**
 * A loopback TLS server that echoes what it reads, presenting [AlpnTestCertificate]. Once it read the client's end
 * (close_notify) it writes [TLS_SERVER_TRAILER], then closes: a client that half-closed reads it.
 */
internal interface AlpnTlsServer {
    val port: Int

    suspend fun close()
}

/** What an [AlpnTlsServer] writes after the client's end. */
internal const val TLS_SERVER_TRAILER = "|end"

/** When an [AlpnTlsServer] ends its connection: close_notify, then a FIN. */
internal enum class ServerEnds { AfterTheClient, AfterTheFirstEcho }

/** Starts an [AlpnTlsServer] on `127.0.0.1`; throws [UnsupportedOperationException] where no TCP server can run. */
internal expect suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds = ServerEnds.AfterTheClient,
): AlpnTlsServer

/** What this platform's TLS says of a connection that ended without close_notify. */
internal enum class TlsTruncation { Reported, LooksLikeAnEnd }

internal expect val tlsTruncation: TlsTruncation

/** A self-signed P-256 certificate for `localhost` / `127.0.0.1` / `::1`, valid until 2126, and its PKCS#8 key. */
internal object AlpnTestCertificate {
    val CERT_PEM: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBizCCATKgAwIBAgIUAsHGm2S5ywcDtU7LVazCE+b9zQcwCgYIKoZIzj0EAwIw
        FDESMBAGA1UEAwwJbG9jYWxob3N0MCAXDTI2MTIwNjEyMTAwMloYDzIxMjYxMTEy
        MTIxMDAyWjAUMRIwEAYDVQQDDAlsb2NhbGhvc3QwWTATBgcqhkjOPQIBBggqhkjO
        PQMBBwNCAAQZjnQmyyGI7S2e8IzPs20kPRYmXWAuuQtoN6uEy55VcUofzvuFqPo5
        KD018qsgEzSspIFEQFL+wGkuGZJBAAkHo2AwXjAdBgNVHQ4EFgQUN+DYPzdaxkSV
        yOzap9CEU11ti4QwDwYDVR0TAQH/BAUwAwEB/zAsBgNVHREEJTAjgglsb2NhbGhv
        c3SHBH8AAAGHEAAAAAAAAAAAAAAAAAAAAAEwCgYIKoZIzj0EAwIDRwAwRAIgfwn4
        7383uuUGSKMeX28nMQkih3Qeid8d+yh1i3XuxcYCIEHWYgmmfVEozJBXh5A/opsD
        qTYNMe9Avp9rY5vSehmp
        -----END CERTIFICATE-----
        """.trimIndent()

    val KEY_PEM: String =
        """
        -----BEGIN PRIVATE KEY-----
        MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgqAbAQSpAXBNX039Y
        EJYGyk/2hj9jxEaNPJW0fJTPiTehRANCAAQZjnQmyyGI7S2e8IzPs20kPRYmXWAu
        uQtoN6uEy55VcUofzvuFqPo5KD018qsgEzSspIFEQFL+wGkuGZJBAAkH
        -----END PRIVATE KEY-----
        """.trimIndent()

    /** The same certificate and key as a PKCS#12 store under [P12_PASSWORD], for the platforms that take no PEM identity. */
    const val P12_PASSWORD = "test-password"

    val P12_BASE64: String =
        """
        MIIENAIBAzCCA+IGCSqGSIb3DQEHAaCCA9MEggPPMIIDyzCCAnoGCSqGSIb3DQEHBqCCAmswggJnAgEAMIICYAYJKoZIhvcNAQcB
        MF8GCSqGSIb3DQEFDTBSMDEGCSqGSIb3DQEFDDAkBBBc9PoXmubdr1LX2jOSFhhDAgIIADAMBggqhkiG9w0CCQUAMB0GCWCGSAFl
        AwQBKgQQERBbMeMNoU5Dvm2bbBrBpICCAfAhjms/kIa6WEcj4fYVryVwc2ziH2RQDnjHuyvYoWFtASv6CRkNAg/LQEnmDwjLBhG9
        kAMMe9Zs6quLa9UmMl8wpzO2Dr3xCQZUVOliGGgzL4ux+VQz26D0xN4ojvj1xd64Sa+AaY0ITbr6F+iSBRqYFXQYrjnPGNoIcq8P
        QDf4NdhG664sOlcJo6qfGik+zQnjAW30MLnqhUzZ1rlIlK8YOEq02jA2aBPbuGsgeohjZrZYScNe1xBOETb96tcYPqCX3+XC4BSk
        IEAzJydsVU/tr6+OJuYInzufRvWhqeu8+zUkNQNF9xUH5dPVlul0Sz92h+eow/EO7qJCom14DYY1+rBwwg9YitkpkXF6x7CRvEHN
        MtJqSGjY3rfIJeG5Bs6xRanRorR9EDRVi/1hJlEJzp1S8uBXXkl1J/S6DXRn0hMFuGQjShX96k0HLc6+CG3wRhj17MvlrqZ8F5V1
        91pkWTBXNqqnooaUntECC7e8ROqEYVcE5cx82TbuGC89pDa+OSF/EVVuyvUIwjvHj9z5rprUKrudMtOFphTy9mVFRDY7boKjoJvV
        WCMldGbcuuqpAhFZacV7OiCjwJ3/6E4160wqe6SUYa70prdZDBtssFMZHZdqq8Fdj+u1uoeUYKcs4HOD4hKJ2kPvGmVtet2lMIIB
        SQYJKoZIhvcNAQcBoIIBOgSCATYwggEyMIIBLgYLKoZIhvcNAQwKAQKggfcwgfQwXwYJKoZIhvcNAQUNMFIwMQYJKoZIhvcNAQUM
        MCQEEELGbRRiaN91qRxM0vskT9ICAggAMAwGCCqGSIb3DQIJBQAwHQYJYIZIAWUDBAEqBBAgGJPHljQkfeZNSIQBSvlwBIGQzt/T
        crEKUNgt21CDrj1NBgj7CSelakjuhPX9sIUbI+QZZlfE0BEB91bZDxUx0u58lHjZH7J1S11AsE4SI5PqOvuHnBQ8zB1BiPr2mnb/
        ZSdkiVi4Ouuxcs0tuPmuWnfMGvC4y1e9yn6/jqG4wUWnC6L+fJg9K0UnthpGFhG1I6+SEGJcy1KCmOntduMj4DuHMSUwIwYJKoZI
        hvcNAQkVMRYEFO0fausYAP5EmocNdX8q49WjiNpJMEkwMTANBglghkgBZQMEAgEFAAQgf5FV18RL0keA+IGgU6mr0FdSRmL3yiJv
        GSzb1gIIYwcEENRZck9fRBL8bKapXOIewb8CAggA
        """.trimIndent().replace("\n", "")
}

/** What a TLS client's [shutdownWrite] answers on this platform: Network.framework cannot read on after one. */
internal expect val tlsWriteShutdown: WriteShutdown

/** Whether this platform's server and client identities must be PKCS#12 (Apple takes no PEM identity). */
internal expect val identitiesArePkcs12Only: Boolean
