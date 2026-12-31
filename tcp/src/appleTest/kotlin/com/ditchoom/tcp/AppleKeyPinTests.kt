@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.nwhelpers.nw_helper_key_sha256
import com.ditchoom.trusttable.TableCertificates
import kotlinx.cinterop.convert
import platform.Foundation.NSData
import platform.Foundation.NSMakeRange
import platform.Foundation.base64EncodedStringWithOptions
import platform.Foundation.subdataWithRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The pin Apple works out of a certificate, against OpenSSL's `x509 -pubkey | pkey -outform der | sha256` for each kind of key a path can hold. */
class AppleKeyPinTests {
    @Test
    fun theKeyOfEachKindIsPinnedAsOpensslDoes() {
        for ((pem, pin) in listOf(P384, P521, RSA)) assertEquals(pin, assertNotNull(pinOf(derOf(pem)), pin))
    }

    @Test
    fun bytesThatAreNoWholeCertificateHaveNoPin() {
        val der = derOf(TableCertificates.GOOD.chainPem)
        assertNotNull(pinOf(der), "the control")
        assertNull(pinOf(NSData()))
        for (length in listOf(1, 2, 100, der.length.toInt() - 1)) {
            assertNull(pinOf(der.subdataWithRange(NSMakeRange(0.convert(), length.convert()))), "the first $length bytes")
        }
    }

    private fun pinOf(der: NSData): String? = nw_helper_key_sha256(der)?.base64EncodedStringWithOptions(0u)

    private companion object {
        /** subject=C=US, O=Amazon, CN=Amazon Root CA 4 */
        val P384 =
            Pair(
                """
                -----BEGIN CERTIFICATE-----
                MIIB8jCCAXigAwIBAgITBmyf18G7EEwpQ+Vxe3ssyBrBDjAKBggqhkjOPQQDAzA5
                MQswCQYDVQQGEwJVUzEPMA0GA1UEChMGQW1hem9uMRkwFwYDVQQDExBBbWF6b24g
                Um9vdCBDQSA0MB4XDTE1MDUyNjAwMDAwMFoXDTQwMDUyNjAwMDAwMFowOTELMAkG
                A1UEBhMCVVMxDzANBgNVBAoTBkFtYXpvbjEZMBcGA1UEAxMQQW1hem9uIFJvb3Qg
                Q0EgNDB2MBAGByqGSM49AgEGBSuBBAAiA2IABNKrijdPo1MN/sGKe0uoe0ZLY7Bi
                9i0b2whxIdIA6GO9mif78DluXeo9pcmBqqNbIJhFXRbb/egQbeOc4OO9X4Ri83Bk
                M6DLJC9wuoihKqB1+IGuYgbEgds5bimwHvouXKNCMEAwDwYDVR0TAQH/BAUwAwEB
                /zAOBgNVHQ8BAf8EBAMCAYYwHQYDVR0OBBYEFNPsxzplbszh2naaVvuc84ZtV+WB
                MAoGCCqGSM49BAMDA2gAMGUCMDqLIfG9fhGt0O9Yli/W651+kI0rz2ZVwyzjKKlw
                CkcO8DdZEv8tmZQoTipPNU0zWgIxAOp1AE47xDqUEpHJWEadIRNyp4iciuRMStuW
                1KyLa2tJElMzrdfkviT8tQp21KW8EA==
                -----END CERTIFICATE-----
                """.trimIndent(),
                "9+ze1cZgR9KO1kZrVDxA4HQ6voHRCSVNz4RdTCx4U8U=",
            )

        /** subject=C=US, O=Apple Inc., CN=Apple Platform Bootstrap ECC Root CA - G1 */
        val P521 =
            Pair(
                """
                -----BEGIN CERTIFICATE-----
                MIICdDCCAdegAwIBAgIQLhUwpQQxCH7w78sKPi/gQjAKBggqhkjOPQQDBDBWMQsw
                CQYDVQQGEwJVUzETMBEGA1UECgwKQXBwbGUgSW5jLjEyMDAGA1UEAwwpQXBwbGUg
                UGxhdGZvcm0gQm9vdHN0cmFwIEVDQyBSb290IENBIC0gRzEwIBcNMjQxMjEzMDAx
                MDE1WhgPMjA1NDEyMDkwMDAwMDBaMFYxCzAJBgNVBAYTAlVTMRMwEQYDVQQKDApB
                cHBsZSBJbmMuMTIwMAYDVQQDDClBcHBsZSBQbGF0Zm9ybSBCb290c3RyYXAgRUND
                IFJvb3QgQ0EgLSBHMTCBmzAQBgcqhkjOPQIBBgUrgQQAIwOBhgAEAdZC5LOxdAfm
                4iUq1BOhZJyJ/OWiZ4heGexK7HEJ6rZFFOvtfl23Ak3N5zvhA5zacLSYdex1PXKo
                hID34mbGMfT3AW45pdVSjCSLbN8u/cXzpXoCec3EiQOXKTuCAYofkt+EI/9rLzF1
                BQHNTsccetESaFOc9OZomUSqB5+eEc4SsHUTo0IwQDAPBgNVHRMBAf8EBTADAQH/
                MB0GA1UdDgQWBBSdjHO3umhLxStfUJhex403bKrw6jAOBgNVHQ8BAf8EBAMCAQYw
                CgYIKoZIzj0EAwQDgYoAMIGGAkFkNY6cqRR2XRjnLuMwlRc6t8kxgvnA758UaOgL
                YzNUBRLjPYNNWSG32Dz4+a8qERI5kQlQ0Dh2Ln3EjTaS9EGorgJBG9zsc4o25gQU
                WIhI/kmDoAjxLcBlNXtzCxRzJ0Fyoga+ixqElh/rf4ZXUrbgXTlff+EoNencBzMX
                EQ2T4Oza+U4=
                -----END CERTIFICATE-----
                """.trimIndent(),
                "Z7uquUyzhLFYnFoEtteTAGGBqGytfnBUvH54P+3OOZo=",
            )

        /** subject=C=PL, O=Unizeto Sp. z o.o., CN=Certum CA */
        val RSA =
            Pair(
                """
                -----BEGIN CERTIFICATE-----
                MIIDDDCCAfSgAwIBAgIDAQAgMA0GCSqGSIb3DQEBBQUAMD4xCzAJBgNVBAYTAlBM
                MRswGQYDVQQKExJVbml6ZXRvIFNwLiB6IG8uby4xEjAQBgNVBAMTCUNlcnR1bSBD
                QTAeFw0wMjA2MTExMDQ2MzlaFw0yNzA2MTExMDQ2MzlaMD4xCzAJBgNVBAYTAlBM
                MRswGQYDVQQKExJVbml6ZXRvIFNwLiB6IG8uby4xEjAQBgNVBAMTCUNlcnR1bSBD
                QTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAM6xwS7TT3zNJc4YPk/E
                jG+AanPIW1H4m9LcuwBcsaD8dQPugfCI7iNS6eYVM42sLQnFdvkrOYCJ5JdLkKWo
                ePhzQ3ukYbDYWMzhbGZ+nPMJXlVjhNWo7/OxLjBos8Q82KxujZlakE403Daaj4GI
                ULdtlkIJ89eVgw1BS7Bqa/j8D35in2fE7SZfECYPCE/wpFcozo+47UX2bu4lXapu
                Ob7kky/ZR6By6/qmW6/KUz/iDsaWVhFu9+lmqSbYf5VT7QqFiLpPKaVCjF62/IUg
                AKpoC6EahQGcxEZjgoi2IrHu/qpGWX7PNSzVttpd90gzFFS269lvzs2I1qsb2pY7
                HVkCAwEAAaMTMBEwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0BAQUFAAOCAQEA
                uI3O7+cUus/usESSbLQ5PqKEbq24IXfS1HeCh+YgQYHu4vgRt2PRFze+GXYkHAQa
                TOs9qmdvLdTN/mUxcMUbpgIKumB7bVjCmkn+YzILa+M6wKyrO7Do0wlRjBCDxjTg
                xSvgGrZgFCdsMneMvLJymM/NzD+5yCRCFNZX/OYmQ6kd5YCQzgNUKD73P9P4Te1q
                CjqTE5s7FCMTY5w/0YcneeVMUeMBrYVdGjux1XMQpNPyvG5k9VpWkKjHDkx0Dy5x
                O/fIR/RpbxXyEV6DHpx8Uq79AtoSqFlnGNu8cN2bsWntgM6JQEhqDjXKKWYVIZQs
                6GAqm4VKQPNriiTsBhYscw==
                -----END CERTIFICATE-----
                """.trimIndent(),
                "lzasOyXRbEWkVBipZFeBVkgKjMQ0VB3cXdWSMyKYaN4=",
            )
    }
}
