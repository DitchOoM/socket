package com.ditchoom.tcp

/**
 * Certificates for the paths of [NodeServerCheckTests], made once with OpenSSL (EC P-256, valid to 2126, no key ids, so that names alone say who
 * issued what).
 */
internal object NodePathFixtures {
    /** An authority. */
    val ROOT: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBTjCB9aADAgECAhQk96uw3wH8hoVfV/dTppK5n+LWYTAKBggqhkjOPQQDAjAU
        MRIwEAYDVQQDDAlwYXRoIHJvb3QwIBcNMjYxMjMxMTY0OTMxWhgPMjEyNjEyMDcx
        NjQ5MzFaMBQxEjAQBgNVBAMMCXBhdGggcm9vdDBZMBMGByqGSM49AgEGCCqGSM49
        AwEHA0IABFZ9/VRDyNSGjo6ia3ncWUogECllO32VL5Sq/6Q+J2o1Qs9J1Xzztup/
        4ZE4tDQWXz851B2aW3eA71qz7wW72sCjIzAhMA8GA1UdEwEB/wQFMAMBAf8wDgYD
        VR0PAQH/BAQDAgIEMAoGCCqGSM49BAMCA0gAMEUCIQCdf/hXHabX7M6J1A3stFHC
        oWVAaqEz9ZRZ+A30GwgNiwIgGQEXRe3QlHUUjEcYkxdyBcix5ptFxhZOpAV8k87A
        GRw=
        -----END CERTIFICATE-----
        """.trimIndent()

    /** Another authority, which signed nothing below [ROOT]. */
    val STRANGER: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBVjCB/aADAgECAhQ4iU6zUzPk4WM7KBqPaG4LpnNq0DAKBggqhkjOPQQDAjAY
        MRYwFAYDVQQDDA1wYXRoIHN0cmFuZ2VyMCAXDTI2MTIzMTE2NDkzMVoYDzIxMjYx
        MjA3MTY0OTMxWjAYMRYwFAYDVQQDDA1wYXRoIHN0cmFuZ2VyMFkwEwYHKoZIzj0C
        AQYIKoZIzj0DAQcDQgAEDZ3Hww/xWkBEFKDnqa4r6B04tuS4O+RrMxHWyN+Pcszj
        KKWJmM/6HpJafIeLTKqSYUz2VAMSBWWoLfa/fAP7WaMjMCEwDwYDVR0TAQH/BAUw
        AwEB/zAOBgNVHQ8BAf8EBAMCAgQwCgYIKoZIzj0EAwIDSAAwRQIhAP5WtpjxRswJ
        LGXAAU2xwaHKOyYQzMC9nlrIJE5yndakAiB4nZ7ulv761/XB8SKEvjq6XaKmtJeQ
        exJ0Ezckg/xtbA==
        -----END CERTIFICATE-----
        """.trimIndent()

    /** The authority that signed [LEAF], itself signed by [ROOT]. */
    val ISSUER: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBUTCB96ADAgECAhRaGzN36v+6AoVfx8Xv1bVBBehnRTAKBggqhkjOPQQDAjAU
        MRIwEAYDVQQDDAlwYXRoIHJvb3QwIBcNMjYxMjMxMTY0OTMxWhgPMjEyNjEyMDcx
        NjQ5MzFaMBYxFDASBgNVBAMMC3BhdGggaXNzdWVyMFkwEwYHKoZIzj0CAQYIKoZI
        zj0DAQcDQgAEtxKzL9CgrQ4f8inkGWFAt6hSBISkjlzL8gnnO+knaBW1BfyZbsGl
        necxZszWA5grJNm/am39TTgZISBv+tbmmqMjMCEwDwYDVR0TAQH/BAUwAwEB/zAO
        BgNVHQ8BAf8EBAMCAgQwCgYIKoZIzj0EAwIDSQAwRgIhAP1iKnD9F5P7HTFPRKwV
        Kl8Whbir6ZaD4MvCjuulU5eDAiEA6eAqcHjShm+U4o1tnUAmOsblICfgS0VBe9mc
        ww04h/I=
        -----END CERTIFICATE-----
        """.trimIndent()

    /** As [ISSUER] by its name, with the key of [FORGED_PIN]. It signed itself and nothing else. */
    val FORGED_ISSUER: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBUjCB+aADAgECAhRCwqDWR/CfyctvP0GMDYeGxZP5uzAKBggqhkjOPQQDAjAW
        MRQwEgYDVQQDDAtwYXRoIGlzc3VlcjAgFw0yNjEyMzExNjQ5MzFaGA8yMTI2MTIw
        NzE2NDkzMVowFjEUMBIGA1UEAwwLcGF0aCBpc3N1ZXIwWTATBgcqhkjOPQIBBggq
        hkjOPQMBBwNCAARNfmaFNBxer2Y7d1iAv0z76XlqMlrfWaIelwqxwEd4+q1N0y1q
        icckSA4EL1/+sGOigRpgrrDLaqTlNg4xWZ9DoyMwITAPBgNVHRMBAf8EBTADAQH/
        MA4GA1UdDwEB/wQEAwICBDAKBggqhkjOPQQDAgNIADBFAiEAvBicBJ+8D5pNCPR+
        Qi60JrgK4tP0PzUUjAinqOa22skCIDkTIaGH8hiOMFGiLmyjbi23o3m9Jc6hpJ9E
        ePC8DTka
        -----END CERTIFICATE-----
        """.trimIndent()

    /** As [FORGED_ISSUER], run out in 2021: OpenSSL passes over it for a valid one of the same name, wherever it stands. */
    val FORGED_ISSUER_RUN_OUT: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBTzCB96ADAgECAhRODE5AmWw8gp5XY3y0582wblNq3TAKBggqhkjOPQQDAjAW
        MRQwEgYDVQQDDAtwYXRoIGlzc3VlcjAeFw0yMDAxMDEwMDAwMDBaFw0yMTAxMDEw
        MDAwMDBaMBYxFDASBgNVBAMMC3BhdGggaXNzdWVyMFkwEwYHKoZIzj0CAQYIKoZI
        zj0DAQcDQgAETX5mhTQcXq9mO3dYgL9M++l5ajJa31miHpcKscBHePqtTdMtaonH
        JEgOBC9f/rBjooEaYK6wy2qk5TYOMVmfQ6MjMCEwDwYDVR0TAQH/BAUwAwEB/zAO
        BgNVHQ8BAf8EBAMCAgQwCgYIKoZIzj0EAwIDRwAwRAIgOl+WiyviNHrTbnYsv8Cn
        Jesz5ajYYswTnx9K4A+YG1gCICaaAR5nXoIDdp5dKj+mjAPvNRiO9JmLAmOOtpuO
        fecs
        -----END CERTIFICATE-----
        """.trimIndent()

    /** A server for `table.test`, signed by [ISSUER]. */
    val LEAF: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBVDCB/KADAgECAhRporc7f9HVHUdYCpa7LFN4laCYbzAKBggqhkjOPQQDAjAW
        MRQwEgYDVQQDDAtwYXRoIGlzc3VlcjAgFw0yNjEyMzExNjQ5MzFaGA8yMTI2MTIw
        NzE2NDkzMVowFTETMBEGA1UEAwwKdGFibGUudGVzdDBZMBMGByqGSM49AgEGCCqG
        SM49AwEHA0IABKDLy8YlGmneayPgDFa0FQE8WgJ18a/Ex+TlvWfSUpdd+L/yEfI3
        xq7yPcDdOFeOp3P6SYkIwJ8f0BSfR/2a9n6jJzAlMBUGA1UdEQQOMAyCCnRhYmxl
        LnRlc3QwDAYDVR0TAQH/BAIwADAKBggqhkjOPQQDAgNHADBEAiACb2batDpLHOMT
        BNg2/pVnBokgYmS0oTZo+t+uJObMvgIgaqBDIYWN1Z+MWmQYTj2VbjYJmwAL+mWp
        WJZ079YUTBg=
        -----END CERTIFICATE-----
        """.trimIndent()

    /** The key of [LEAF]. */
    val LEAF_KEY: String =
        """
        -----BEGIN PRIVATE KEY-----
        MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgULxNIrUX557zCDy6
        Md5Vfn1cMjT2+KUwjtz/soUeJduhRANCAASgy8vGJRpp3msj4AxWtBUBPFoCdfGv
        xMfk5b1n0lKXXfi/8hHyN8au8j3A3ThXjqdz+kmJCMCfH9AUn0f9mvZ+
        -----END PRIVATE KEY-----
        """.trimIndent()

    /** Signed by [ROOT], and no authority (`CA:FALSE`). */
    val REAL_LEAF: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBPDCB5KADAgECAhRAmFEDo57qUp6LfnBrcpQAGYZnyTAKBggqhkjOPQQDAjAU
        MRIwEAYDVQQDDAlwYXRoIHJvb3QwIBcNMjYxMjMxMTY0OTMxWhgPMjEyNjEyMDcx
        NjQ5MzFaMBYxFDASBgNVBAMMC2EgcmVhbCBsZWFmMFkwEwYHKoZIzj0CAQYIKoZI
        zj0DAQcDQgAEdlb9eEPYVxtNwYoGwfHqw9N/qtPWZGl5WY4sYdy7qxx4gCbkGEVu
        MK67I1unD2/2wQFo1xeQ4cxnVdzTxzn72qMQMA4wDAYDVR0TAQH/BAIwADAKBggq
        hkjOPQQDAgNHADBEAiBkKNQ7xTQLiUppCpqhFmc9UrsmkPvvJAqpEEgJQMSFsAIg
        JK9zX21w7/PUTYhd2TtIl1ISKcAgo5Hsrc++I8Hzt94=
        -----END CERTIFICATE-----
        """.trimIndent()

    /** A server for `table.test`, signed with the key of [REAL_LEAF]. */
    val MISISSUED: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBVjCB/KADAgECAhRRhu3bPJ5f/pOvuug8lp2+kmHhVTAKBggqhkjOPQQDAjAW
        MRQwEgYDVQQDDAthIHJlYWwgbGVhZjAgFw0yNjEyMzExNjQ5MzFaGA8yMTI2MTIw
        NzE2NDkzMVowFTETMBEGA1UEAwwKdGFibGUudGVzdDBZMBMGByqGSM49AgEGCCqG
        SM49AwEHA0IABN9Hi4IcpKxKdMAJxrRpLQ6rfIsRwpp8SbiALpomAidk2dHFOn8r
        6O2IysveJ4ARlpNGaaREG7mgLLUchi8fQOWjJzAlMBUGA1UdEQQOMAyCCnRhYmxl
        LnRlc3QwDAYDVR0TAQH/BAIwADAKBggqhkjOPQQDAgNJADBGAiEAoVBivR4Pj9Wy
        cl+zRWj02N2kj3cW4wS9cxphIhmyMsMCIQCWk9zqDJBfApyNMnhLgmSRzs90YIRQ
        YpWSD8iNJWaSIg==
        -----END CERTIFICATE-----
        """.trimIndent()

    /** The key of [MISISSUED]. */
    val MISISSUED_KEY: String =
        """
        -----BEGIN PRIVATE KEY-----
        MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgcPBymQgsD81BHkXo
        Oq7YwFubFg9xs22zZXKS1sJAYsahRANCAATfR4uCHKSsSnTACca0aS0Oq3yLEcKa
        fEm4gC6aJgInZNnRxTp/K+jtiMrL3ieAEZaTRmmkRBu5oCy1HIYvH0Dl
        -----END PRIVATE KEY-----
        """.trimIndent()

    /** A server for `table.test`, signed by [STRANGER]. */
    val STRANGE_LEAF: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBVjCB/qADAgECAhR3+Gn3D/7ukFkfqvwDyXLUrOXfwTAKBggqhkjOPQQDAjAY
        MRYwFAYDVQQDDA1wYXRoIHN0cmFuZ2VyMCAXDTI2MTIzMTE2NDkzMVoYDzIxMjYx
        MjA3MTY0OTMxWjAVMRMwEQYDVQQDDAp0YWJsZS50ZXN0MFkwEwYHKoZIzj0CAQYI
        KoZIzj0DAQcDQgAECHdAYskiiO9KPe02wVGMWigGTvq92x5l+2UH5TUcTLe0zovW
        YT8jTwFEChhiVVYL6AWqfVk4BzHCUJwwAnvepqMnMCUwFQYDVR0RBA4wDIIKdGFi
        bGUudGVzdDAMBgNVHRMBAf8EAjAAMAoGCCqGSM49BAMCA0cAMEQCIGLP7pjq+3zb
        4mmhS/toRG/WXAc3bTuMA2qHDiuQ3a0pAiAv/ePDGmZ9A9cVqdm1s9QXCXvHkapA
        +FIzISLWCDPbmA==
        -----END CERTIFICATE-----
        """.trimIndent()

    /** The key of [STRANGE_LEAF]. */
    val STRANGE_LEAF_KEY: String =
        """
        -----BEGIN PRIVATE KEY-----
        MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg8t5KgXrONH/XnY28
        KZ5+GLJkvqapesd07AOdMoN3uI+hRANCAAQId0BiySKI70o97TbBUYxaKAZO+r3b
        HmX7ZQflNRxMt7TOi9ZhPyNPAUQKGGJVVgvoBap9WTgHMcJQnDACe96m
        -----END PRIVATE KEY-----
        """.trimIndent()

    /** Signed with a key that two authorities certified: [ISSUER_FOR_SERVERS] and [ISSUER_FOR_ANY_USE]. */
    val TWICE_SIGNED_LEAF: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBPjCB5qADAgECAhRRzgmaUFMY0DxkGj9+ogTTSEwhzjAKBggqhkjOPQQDAjAZ
        MRcwFQYDVQQDDA5wdXJwb3NlIGlzc3VlcjAgFw0yNjEyMzExNzUyMTdaGA8yMTI2
        MTIwNzE3NTIxN1owEzERMA8GA1UEAwwIYSBjbGllbnQwWTATBgcqhkjOPQIBBggq
        hkjOPQMBBwNCAAT49Ig83fjT4t0aFs1EQ+KjN63mEjAJuXJzGFgx2iadYDM9AEY7
        voO7c6xWfJg+R5le0w6uXm7WbJAOeld0cFqQoxAwDjAMBgNVHRMBAf8EAjAAMAoG
        CCqGSM49BAMCA0cAMEQCIEFIywSrkglc630ll6JCpRWVlfH+ycawknf2jqQOsLvV
        AiBCHGMgkRw+X6zDvSNuXF31n1i0mmC3VPN7+vl0M5VXlg==
        -----END CERTIFICATE-----
        """.trimIndent()

    /** Certified by [ROOT_OF_THE_ISSUER_FOR_SERVERS] for the certificates of servers alone (`extendedKeyUsage`). */
    val ISSUER_FOR_SERVERS: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBbDCCARKgAwIBAgIUOIKp3OytvYQSQJExiB8IReYfo90wCgYIKoZIzj0EAwIw
        FzEVMBMGA1UEAwwMcHVycG9zZSByb290MCAXDTI2MTIzMTE3NTIxN1oYDzIxMjYx
        MjA3MTc1MjE3WjAZMRcwFQYDVQQDDA5wdXJwb3NlIGlzc3VlcjBZMBMGByqGSM49
        AgEGCCqGSM49AwEHA0IABIpe/3mpH6joj4zoA0pmH+W+N/z1gFXQz75DgKci/YSH
        B106vond8Zhq8a0bmpbWQsWDeab8HCGe3x+xIpRzh2CjODA2MA8GA1UdEwEB/wQF
        MAMBAf8wDgYDVR0PAQH/BAQDAgIEMBMGA1UdJQQMMAoGCCsGAQUFBwMBMAoGCCqG
        SM49BAMCA0gAMEUCIGT1VakP8iBUOstL2j5BzavivoQQuTg8ZoXrnjKh9tTHAiEA
        lAwMLDK9+BBn+zIxiieqeuz6mlJLi4gDJqhl3cE8kTA=
        -----END CERTIFICATE-----
        """.trimIndent()

    /** The same name and key, certified by an authority that is not among these for any use. */
    val ISSUER_FOR_ANY_USE: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBWzCCAQGgAwIBAgIUBUCVfx8phvVH/qr30ASQ8Kw9ABIwCgYIKoZIzj0EAwIw
        GzEZMBcGA1UEAwwQcHVycG9zZSBzdHJhbmdlcjAgFw0yNjEyMzExNzUyMTdaGA8y
        MTI2MTIwNzE3NTIxN1owGTEXMBUGA1UEAwwOcHVycG9zZSBpc3N1ZXIwWTATBgcq
        hkjOPQIBBggqhkjOPQMBBwNCAASKXv95qR+o6I+M6ANKZh/lvjf89YBV0M++Q4Cn
        Iv2EhwddOr6J3fGYavGtG5qW1kLFg3mm/Bwhnt8fsSKUc4dgoyMwITAPBgNVHRMB
        Af8EBTADAQH/MA4GA1UdDwEB/wQEAwICBDAKBggqhkjOPQQDAgNIADBFAiEA/V/I
        B5//jcetkLgU6gPyQD/lYsW9aBidBW8+yPjjjOwCIE0rMGP9L2JC2uTEKzdWg/fo
        tZwyIemkaO7VkEzQ8+0B
        -----END CERTIFICATE-----
        """.trimIndent()

    /** An authority. */
    val ROOT_OF_THE_ISSUER_FOR_SERVERS: String =
        """
        -----BEGIN CERTIFICATE-----
        MIIBUzCB+6ADAgECAhQJUBQp3/M41/eY741MjGV1aSdxizAKBggqhkjOPQQDAjAX
        MRUwEwYDVQQDDAxwdXJwb3NlIHJvb3QwIBcNMjYxMjMxMTc1MjE3WhgPMjEyNjEy
        MDcxNzUyMTdaMBcxFTATBgNVBAMMDHB1cnBvc2Ugcm9vdDBZMBMGByqGSM49AgEG
        CCqGSM49AwEHA0IABNP8XHqpSVqH0u82MY2oEc+ZFhhl6HeuIao1peCH/AITsEi0
        0a91EIhekc4Y2EoNOwkyZgHrqTZZuNGZJq8Qz+OjIzAhMA8GA1UdEwEB/wQFMAMB
        Af8wDgYDVR0PAQH/BAQDAgIEMAoGCCqGSM49BAMCA0cAMEQCIC2hioeTIWjEIB+R
        2OAbDTqWpj+6cWZPzzMOGVeM5s5JAiAE9By0t/oV11Cn+HtCfjNXXXtIAYJ40yYT
        lOs4JI5Wyw==
        -----END CERTIFICATE-----
        """.trimIndent()

    /** The key of [FORGED_ISSUER]. */
    const val FORGED_PIN: String = "sha256/4xk/Sk800fTQQfDeGGZVVoIN+YfnR6hLchckeOV7jQ0="

    /** A client's identity, signed by [STRANGER], whose certificate is in the store too; the password is `secret`. */
    const val CLIENT_P12_WITH_THE_STRANGER: String =
        "" +
            "MIIFdAIBAzCCBSIGCSqGSIb3DQEHAaCCBRMEggUPMIIFCzCCA7oGCSqGSIb3DQEHBqCCA6swggOnAgEAMIIDoAYJKoZIhvcNAQcBMF8G" +
            "CSqGSIb3DQEFDTBSMDEGCSqGSIb3DQEFDDAkBBBT6GDpaX+AaIpKx6KgerRhAgIIADAMBggqhkiG9w0CCQUAMB0GCWCGSAFlAwQBKgQQ" +
            "slxUaAP0oY1etO29U/k6IYCCAzBv+LxT2MQvcrqW1vmgDlnoUtwxpnSTusxZMxszFvWHX0+riLH/1qR8UNgiYg9uy6cWU4966oDjfYIM" +
            "RkgEKVcEEPG+IBt+NhGLWSBHpC9Vjvr0A5ZTEC7uc5i3P/XG/cNeODT5aywWejFyldqqtaf5btbIUuKKmWZrJFfkYDTrZ/w49bGCM6hy" +
            "+vR/ToLIBrHUg6St805ORKWSIlUQAtmiqpxh8J5DgT0TS96G/kGFw01evQ0L71y98taHpAI8kZfBNl3p+oEC3unNRrKSs3l1IicJex+i" +
            "OEt9PSZmGknApDIQslaCLX6WOG4wb0DqMDeviLvjuAeceqT8Ao3SG9I0LPQ9yxahcFlOM+gxXKxpeBve6fwiB7OTGG0x+sJ8aOnm0Jfe" +
            "QRAFixUHDe3fuTdfsiMvwGo2wk4dMs9Yw2YtmNfz/TGLWBbXEzeazpvAjGmzXdnKWi5GCWXJmj6gpGfsZRPfFRuBKyyTYgZ8fCWV/VRZ" +
            "piNoBJUtlBt+tFR71NAQZhsgHf1KX7AkvrHnlNWLFMJrL6CCGwktzEwq4bSpoLpIpLSSUf9GCca2p9E+gzwoui45U8pRYNJ8XejK3Fvh" +
            "LQ2d0bypnMAYjrDyJTrs9+jo5XTTr6qMEavJjBf2KsNf7S6zk7VQy3In7etavKVXXqn+zeCBrtFBTa34gX45BNdSaEIZyT7hzBxEV+Bf" +
            "Di1fgICUtoK6mSSUwN/0RkMV+L4KEOx5NeeeCFXbd+zVfoKwYPrei07ux4+RCUHsH50WhzG8umId0UnjsTRJ8+x1285b1dkg4EwkiiTX" +
            "NVmUiFNvsP3Xqov7A71Czd/o5MlejqlKYuMsCycw0jDzJFK+APqvFdetoUf/+rPrk4CrMJ2JcNF90ICpUOhoy9zxSX/DwJ4klNOde+Pt" +
            "aCRFDbrEzF6O1zl0zDEmfZF1I5FqSt1Cm/72WC0ZFFmLz1a+m9QwsC0Dj3Cc9K6XYHXDQNIBBAQOOkZWFiLoUCAS1ynof0+8O2DIrQ7J" +
            "zDMb1Wpr5ZqnNAEmPXs7rp28/KawgaEJc7gTV4mSxNO9a23A1lHF9YllEorcgIm9H1K8+mipO/gwggFJBgkqhkiG9w0BBwGgggE6BIIB" +
            "NjCCATIwggEuBgsqhkiG9w0BDAoBAqCB9zCB9DBfBgkqhkiG9w0BBQ0wUjAxBgkqhkiG9w0BBQwwJAQQ71l8/+o1b1yKvNFLno7HHQIC" +
            "CAAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEBM1jBd1jOBz043yiud09pwEgZC2/f9TO4kFCg28x58ibg5o8bPRzIqdHzIoZGB8" +
            "p3WpHBQYeZImoOWgZDUl28B7/2UWqdf+2wYUvpELp54J5U30lHckLjNwcOEojelS8vWIm63VqGTL4P1KnDgtgzMqVto7MWnHotwq1TX6" +
            "WVpIXawZwdmErRLCFgJc70LFtfxjuGyOeeyOismmMCEIBBC7mlExJTAjBgkqhkiG9w0BCRUxFgQUaY77ZiHQPL6fFrAE2hUmypPyxvAw" +
            "STAxMA0GCWCGSAFlAwQCAQUABCCjpb4CtQj6mG7WTjqiXVqOOGtFzoAclrzpKLo8flv4hQQQ6uFCSoaVkqWcwoNlxnDnHQICCAA="
}
