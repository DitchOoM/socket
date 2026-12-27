package com.ditchoom.tcp

/**
 * Self-signed P-256 certificates made for the TLS conformance tables, with documentation addresses only (RFC 5737, RFC 3849).
 * [NAMES] names `names.test`, `*.wild.test`, `xn--bcher-kva.example`, 192.0.2.1 and 2001:db8::1 and is valid until 2126;
 * [EXPIRED] names `names.test`, signed by [CA], and ended on 2020-01-02 (same key as [NAMES]); [STRANGER] named `stranger.test` and listing `names.test`, under another key.
 */
internal object TlsNamesFixtures {
    class Identity(
        val certificate: String,
        val key: String,
    )

    val NAMES =
        Identity(
            """
            -----BEGIN CERTIFICATE-----
            MIIBtjCCAVugAwIBAgIUL5PV44fXsMidgz+5dWoAQMF2cXUwCgYIKoZIzj0EAwIw
            FTETMBEGA1UEAwwKbmFtZXMudGVzdDAgFw0yNjEyMTQxMzIxMTFaGA8yMTI2MTEy
            MDEzMjExMVowFTETMBEGA1UEAwwKbmFtZXMudGVzdDBZMBMGByqGSM49AgEGCCqG
            SM49AwEHA0IABLjSvPR+40PeyaYdHAsr8k1RNEXKBp45trh+U7bPhH1cgYotyL04
            iQOOWVfP3lRjCfsTEWIdyxlh1POhnWSFDIWjgYYwgYMwHQYDVR0OBBYEFBUFHni7
            Hs4VZnwdBYPGOCPbIk37MFEGA1UdEQRKMEiCCm5hbWVzLnRlc3SCFXhuLS1iY2hl
            ci1rdmEuZXhhbXBsZYILKi53aWxkLnRlc3SHBMAAAgGHECABDbgAAAAAAAAAAAAA
            AAEwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNJADBGAiEA6PV7CbBSzIG5
            eSDLaNoGTh0mP0Ve9hoFC+McZuhnaYkCIQCvWnWvm9CKGDs2NoGRmBJfAf63M1hf
            UrWtCEsHWbjGrw==
            -----END CERTIFICATE-----
            """.trimIndent(),
            """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgellj/NI1A8hO1maa
            cISKGR6QoYntwp+s4spkyan6hPKhRANCAAS40rz0fuND3smmHRwLK/JNUTRFygae
            Oba4flO2z4R9XIGKLci9OIkDjllXz95UYwn7ExFiHcsZYdTzoZ1khQyF
            -----END PRIVATE KEY-----
            """.trimIndent(),
        )

    val EXPIRED =
        Identity(
            """
            -----BEGIN CERTIFICATE-----
            MIIBTTCB9KADAgECAhRz48/vg9fptN052r6sh77JXvsK5TAKBggqhkjOPQQDAjAT
            MREwDwYDVQQDDAhUYWJsZSBDQTAeFw0yMDAxMDEwMDAwMDBaFw0yMDAxMDIwMDAw
            MDBaMBUxEzARBgNVBAMMCm5hbWVzLnRlc3QwWTATBgcqhkjOPQIBBggqhkjOPQMB
            BwNCAAS40rz0fuND3smmHRwLK/JNUTRFygaeOba4flO2z4R9XIGKLci9OIkDjllX
            z95UYwn7ExFiHcsZYdTzoZ1khQyFoyQwIjAVBgNVHREEDjAMggpuYW1lcy50ZXN0
            MAkGA1UdEwQCMAAwCgYIKoZIzj0EAwIDSAAwRQIgG/xjhWxnzOLDSoHS6y+UFBKY
            NbrzVWPio5cmQAP+2U0CIQCCw45MvmtyfawnHP9FIBJCBsxsmj9WsKznRIZnuG4P
            mg==
            -----END CERTIFICATE-----
            """.trimIndent(),
            NAMES.key,
        )

    val STRANGER =
        Identity(
            """
            -----BEGIN CERTIFICATE-----
            MIIBfjCCASOgAwIBAgIUQsli/zY+0KCBt3qOg5Dh34wphIowCgYIKoZIzj0EAwIw
            GDEWMBQGA1UEAwwNc3RyYW5nZXIudGVzdDAgFw0yNjEyMTQxMzI0MzFaGA8yMTI2
            MTEyMDEzMjQzMVowGDEWMBQGA1UEAwwNc3RyYW5nZXIudGVzdDBZMBMGByqGSM49
            AgEGCCqGSM49AwEHA0IABNlIT2nsJplEoolKfQcW1+9iCB4MGT5XMbj40/OgDvBJ
            hFZ6QEk7SQKYsm4DtU7I8rmpCpWNfvlcT2vdXseL8wSjSTBHMB0GA1UdDgQWBBRX
            9xxGxWq37JVjKNLFuwGYf4p6NzAPBgNVHRMBAf8EBTADAQH/MBUGA1UdEQQOMAyC
            Cm5hbWVzLnRlc3QwCgYIKoZIzj0EAwIDSQAwRgIhAKd2J0KOpHBLEFR76yM0J53v
            jrPM3j2QYoGt4FZ1KlMXAiEA6GQWDLjM0G9w4UHShb4NRhRee1rNcRWIJc3tyRpj
            5yQ=
            -----END CERTIFICATE-----
            """.trimIndent(),
            """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg4BU64kmue3AuTFQy
            Tc7BWlhROuB+OC3qZb7APdMe3ZihRANCAATZSE9p7CaZRKKJSn0HFtfvYggeDBk+
            VzG4+NPzoA7wSYRWekBJO0kCmLJuA7VOyPK5qQqVjX75XE9r3V7Hi/ME
            -----END PRIVATE KEY-----
            """.trimIndent(),
        )

    /** Its subject's common name is `names.test`, and it has no subject alternative name. */
    val COMMON_NAME_ONLY =
        Identity(
            """
            -----BEGIN CERTIFICATE-----
            MIIBYDCCAQagAwIBAgIUe7WhEOXnM8ToRxi6SqLhLiWcm9IwCgYIKoZIzj0EAwIw
            FTETMBEGA1UEAwwKbmFtZXMudGVzdDAgFw0yNjEyMjYxOTA5NTlaGA8yMTI2MTIw
            MjE5MDk1OVowFTETMBEGA1UEAwwKbmFtZXMudGVzdDBZMBMGByqGSM49AgEGCCqG
            SM49AwEHA0IABOcqZuyu7JMfoPzeiTFZHmJWM7coE5g8ePiwWLdk+/VfzgwPdYyM
            1R8UFAmHTBBC9mBajZwmnkxWFjXEZuIy6vSjMjAwMB0GA1UdDgQWBBQuQUydClg/
            08SMf+yaledRMCvAJDAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUC
            IQDnTUwqnStYsf4YOuDEvL1i8B/+qU4GJzWThqxym3BAJQIgBdB8QrTYhB76JBMb
            ObyaEs2Lxl40ZJNI6wqJQtRR5CA=
            -----END CERTIFICATE-----
            """.trimIndent(),
            """
            -----BEGIN PRIVATE KEY-----
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg6iEY0yZJzW4e9nRR
            JXDSV93BRPnZhqGUVwfg0kKfNj2hRANCAATnKmbsruyTH6D83okxWR5iVjO3KBOY
            PHj4sFi3ZPv1X84MD3WMjNUfFBQJh0wQQvZgWo2cJp5MVhY1xGbiMur0
            -----END PRIVATE KEY-----
            """.trimIndent(),
        )

    /** The root [EXPIRED] was issued under; a client that trusts it alone finds the leaf expired and its chain otherwise sound. */
    val CA =
        Identity(
            """
            -----BEGIN CERTIFICATE-----
            MIIBbTCCARKgAwIBAgIUPsU7cwRCin15WEiyNRHY1UChyEowCgYIKoZIzj0EAwIw
            EzERMA8GA1UEAwwIVGFibGUgQ0EwIBcNMjYxMjE0MTMyMzQyWhgPMjEyNjExMjAx
            MzIzNDJaMBMxETAPBgNVBAMMCFRhYmxlIENBMFkwEwYHKoZIzj0CAQYIKoZIzj0D
            AQcDQgAERn/Bdx4trymEn+V1R8gylcp9dweZZxhcnLLIgaXNC3YhEyk0NsrEVn8j
            4nKbMdIn8pc7C+0lu8HN2Hj53j/KL6NCMEAwHQYDVR0OBBYEFGVH50jYeWuBiNBm
            5HS1Yi5dZsmSMA8GA1UdEwEB/wQFMAMBAf8wDgYDVR0PAQH/BAQDAgIEMAoGCCqG
            SM49BAMCA0kAMEYCIQCuDjuRXtNECPc16aGct00qa/M8quoiwAIVP53HtbQzxwIh
            AJzPGrpj9bGQq8xEzYCLpT74BXT06wv4BwkKd19QP1Pm
            -----END CERTIFICATE-----
            """.trimIndent(),
            "",
        )
}
