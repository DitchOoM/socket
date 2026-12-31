package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.test.fail

/**
 * Two self-signed test authorities, made once with OpenSSL (P-256, valid for 100 years, `CA:TRUE`, the name `localhost`): each is its own root
 * and serves as a server's certificate. The QUIC engine's tests have the same two.
 */
internal object TestAuthorities {
    /** An authority, and the server it vouches for. */
    class Authority(
        private val certificate: String,
        private val key: String,
    ) {
        fun trusted(): TrustedRoots = TrustedRoots.only(bytes(certificate)).getOrElse { fail("$it") }

        fun identity(): TlsIdentity = TlsIdentity.pem(bytes(certificate), bytes(key))

        fun server(): QuicTlsConfig = QuicTlsConfig.of(identity())

        private fun bytes(pem: String): ReadBuffer = pem.toReadBuffer()
    }

    val named get() = Authority(NAMED_CERT, NAMED_KEY)
    val other get() = Authority(OTHER_CERT, OTHER_KEY)

    private const val NAMED_CERT = """-----BEGIN CERTIFICATE-----
MIIBlzCCAT6gAwIBAgIUJcov8EDCrfqKFn74xmGsiwaOu+4wCgYIKoZIzj0EAwIw
JjEkMCIGA1UEAwwbc29ja2V0IHRlc3QgYXV0aG9yaXR5IG5hbWVkMCAXDTI2MTIy
NjE4MDM1MVoYDzIxMjYxMjAyMTgwMzUxWjAmMSQwIgYDVQQDDBtzb2NrZXQgdGVz
dCBhdXRob3JpdHkgbmFtZWQwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATeEgN1
NYn7ANzxDdEYWGkEqBOm4Yj+Ph9eLC4wpa/RGRgt2cKUBhxQPSZkoiJegw5u7sKB
dKythVd+Svn6c4Two0gwRjAdBgNVHQ4EFgQU/E0vikYYU+HIRKFtA9Pp9pXetK4w
DwYDVR0TAQH/BAUwAwEB/zAUBgNVHREEDTALgglsb2NhbGhvc3QwCgYIKoZIzj0E
AwIDRwAwRAIgdfV4Y0mOyR4SKHScxIRQIdc7USSIEHniGcaXjS/Mc3wCIF1WVk61
ekOUNJ2mwtjb32j+9Y/M6tZYQ/KnbwRRL3LU
-----END CERTIFICATE-----"""

    private const val NAMED_KEY = """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgfbhqcc+M35ano9V1
mBe+DK80hwZQlNAxxgYRa2TGlLKhRANCAATeEgN1NYn7ANzxDdEYWGkEqBOm4Yj+
Ph9eLC4wpa/RGRgt2cKUBhxQPSZkoiJegw5u7sKBdKythVd+Svn6c4Tw
-----END PRIVATE KEY-----"""

    private const val OTHER_CERT = """-----BEGIN CERTIFICATE-----
MIIBmDCCAT6gAwIBAgIUBQMtTA5J/XqcsvMtRjpCM4IzUXUwCgYIKoZIzj0EAwIw
JjEkMCIGA1UEAwwbc29ja2V0IHRlc3QgYXV0aG9yaXR5IG90aGVyMCAXDTI2MTIy
NjE4MDM1MVoYDzIxMjYxMjAyMTgwMzUxWjAmMSQwIgYDVQQDDBtzb2NrZXQgdGVz
dCBhdXRob3JpdHkgb3RoZXIwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATNPiil
fFxPEb3IaZOdaxdIATW21GSzbSi1FMxHUUPqZxd0p7/SQVfr/AJFXMj2lYP+ojvv
5eUCEqg+KGanWVSzo0gwRjAdBgNVHQ4EFgQUN0tZfy4Q5PYfgsn6IDMbexUBYc4w
DwYDVR0TAQH/BAUwAwEB/zAUBgNVHREEDTALgglsb2NhbGhvc3QwCgYIKoZIzj0E
AwIDSAAwRQIhANO7Yp/1fJAtJIU81UYYlaLBhmHI5ZUyY01IdXln4wXhAiADpAhK
Y+ajI16I3N3q72Eg68JyH7938FOQKCwbmGLxpg==
-----END CERTIFICATE-----"""

    private const val OTHER_KEY = """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgWvYU19Au6f8HaG/Y
7qs7k42sOrxuV/erRiRn1ebsRz6hRANCAATNPiilfFxPEb3IaZOdaxdIATW21GSz
bSi1FMxHUUPqZxd0p7/SQVfr/AJFXMj2lYP+ojvv5eUCEqg+KGanWVSz
-----END PRIVATE KEY-----"""
}
