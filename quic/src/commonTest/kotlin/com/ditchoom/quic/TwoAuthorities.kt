package com.ditchoom.quic

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.test.fail

/** Two authorities whose keys nobody has: values for roots, never used in a handshake. */
internal object TwoAuthorities {
    val one: TrustedRoots.Only get() = only(ONE)
    val two: TrustedRoots.Only get() = only(TWO)
    val besideOne: TrustedRoots.SystemAnd get() = TrustedRoots.systemAnd(ONE.toReadBuffer()).getOrElse { fail("$it") }

    private fun only(pem: String) = TrustedRoots.only(pem.toReadBuffer()).getOrElse { fail("$it") }

    private val ONE =
        """
        -----BEGIN CERTIFICATE-----
        MIIBUjCB+KADAgECAhQYCG96Viegn7Ws/8YLspOQtJVYBjAKBggqhkjOPQQDAjAO
        MQwwCgYDVQQDDANvbmUwIBcNMjYxMjMxMTQyNDI1WhgPMjEyNjEyMDcxNDI0MjVa
        MA4xDDAKBgNVBAMMA29uZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABCNoc7JF
        vLfSnrWP0xCV57/kLHO6wM7seh0aCvVdyOQjO5UKEy1JB8/AIbu0XC63bcrlXlw5
        A1Y9l4dhd+UHUNGjMjAwMB0GA1UdDgQWBBSkjjeUQjuahKHePKFUkYabaxTzhDAP
        BgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0kAMEYCIQCHXbnnBBaaI8HImkGl
        Q4n1yi40sNvUmYcYKwD5OiJbDwIhAJRXOTSUnxTdmxLkCyG4I4IUEbkMtMLuHZ1z
        43AEG/Qo
        -----END CERTIFICATE-----
        """.trimIndent()

    private val TWO =
        """
        -----BEGIN CERTIFICATE-----
        MIIBUTCB+KADAgECAhQzIGvcEhqnjfnWOcvXqd4K3m+fwTAKBggqhkjOPQQDAjAO
        MQwwCgYDVQQDDAN0d28wIBcNMjYxMjMxMTQyNDI1WhgPMjEyNjEyMDcxNDI0MjVa
        MA4xDDAKBgNVBAMMA3R3bzBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABAvvdkri
        069PYveWZDF5mGeyY/cFiWVyph8DStyUKZNQTgzZROB9a66W5XnLPFN5CZh2lt5z
        MOb7uMpEZ5d5/NGjMjAwMB0GA1UdDgQWBBTNip99lOnnNRrAyghq7ZkvxLvDsDAP
        BgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIBY5+VxDmX9ONMRsVH2B
        2BFmiO6H6Tw63LRshBYJKF9HAiEArhTVqn7ug8S4TL9cZ/3DIUZEKcEYrLrk2joi
        lCE6h7g=
        -----END CERTIFICATE-----
        """.trimIndent()
}
