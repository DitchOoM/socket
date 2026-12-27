package com.ditchoom.transport

/** A subject alternative name as a certificate holds it (RFC 5280 section 4.2.1.6). */
internal sealed interface San {
    class Dns(
        val text: String,
    ) : San {
        override fun toString() = "DNS:$text"
    }

    /** The octets of an iPAddress, in hexadecimal. */
    class Address(
        val hex: String,
    ) : San {
        override fun toString() = "address $hex"
    }

    class Uri(
        val text: String,
    ) : San {
        override fun toString() = "URI:$text"
    }

    class Email(
        val text: String,
    ) : San {
        override fun toString() = "email:$text"
    }
}

/**
 * Which certificates are for which host: one table for every platform whose TLS leaves the check to us. [ServerNamesTests] asks the rule itself, and
 * the JVM's, Android's and Node's tests ask it through their own reader of a certificate that has these names ([certificateOf]).
 */
internal object ServerNamesTable {
    class Row(
        val host: String,
        val covered: Boolean,
        val names: List<San>,
        /** The subject's common name, which decides nothing. */
        val commonName: String,
    ) {
        override fun toString() = "$host by $names, CN=$commonName"
    }

    private fun covers(
        host: String,
        vararg names: San,
    ) = Row(host, true, names.toList(), "unused.example")

    private fun refuses(
        host: String,
        vararg names: San,
        commonName: String = "unused.example",
    ) = Row(host, false, names.toList(), commonName)

    private fun dns(text: String) = San.Dns(text)

    private const val V4 = "c0000201" // 192.0.2.1
    private const val V6 = "20010db8000000000000000000000001" // 2001:db8::1
    private const val MAPPED = "00000000000000000000ffffc0000201" // ::ffff:192.0.2.1

    val rows =
        listOf(
            // A name is itself, in any case, whichever of the names it is.
            covers("a.example.test", dns("a.example.test")),
            covers("a.example.test", dns("b.example.test"), dns("A.Example.TEST")),
            covers("A.Example.Test.", dns("a.example.test")),
            covers("localhost", dns("localhost")),
            covers("my_service.example.test", dns("my_service.example.test")),
            covers("b\u00fccher.example", dns("xn--bcher-kva.example")),
            refuses("a.example.test", dns("example.test")),
            refuses("example.test", dns("a.example.test")),
            refuses("a.example.test", dns("a.example.test.")),
            refuses("a.example.test", dns(".example.test")),
            refuses("a.example.test", dns("")),
            covers("last.example.test", *Array(2000) { dns("n$it.example.test") }, dns("last.example.test")),
            // A star is exactly one whole label, the first, over two labels or more.
            covers("a.example.test", dns("*.example.test")),
            covers("A.EXAMPLE.test", dns("*.Example.Test")),
            covers("xn--bcher-kva.example.test", dns("*.example.test")),
            refuses("example.test", dns("*.example.test")),
            refuses("b.a.example.test", dns("*.example.test")),
            refuses("a.notexample.test", dns("*.example.test")),
            refuses("ab.example.test", dns("a*.example.test")),
            refuses("a.b.example.test", dns("*.*.example.test")),
            refuses("a.b.example.test", dns("a.*.example.test")),
            refuses("printer.local", dns("*.local")),
            refuses("example.test", dns("*.test")),
            refuses("a.test", dns("*.test.")),
            refuses("localhost", dns("*")),
            refuses("a.test", dns("*.")),
            // Bytes that are no host name's end no name early and join no two.
            refuses("a.example.test", dns("a.example.test\u0000.evil.test")),
            refuses("a.example.test", dns("a.example.test\u0000")),
            refuses("a.example.test", dns("evil.test, DNS:a.example.test")),
            refuses("a.example.test", dns("evil.test\", DNS:a.example.test, DNS:\"")),
            refuses("a.example.test", dns("evil.test\nDNS:a.example.test")),
            refuses("a.example.test", dns(" a.example.test")),
            refuses("b\u00fccher.example", dns("b\u00fccher.example")),
            // An address is equal to an address, never to a text.
            covers("192.0.2.1", San.Address(V4)),
            covers("2001:DB8::1", San.Address(V6)),
            covers("[2001:db8:0:0::1]", San.Address(V6)),
            refuses("192.0.2.2", San.Address(V4)),
            refuses("::ffff:192.0.2.1", San.Address(V4)),
            refuses("192.0.2.1", dns("192.0.2.1")),
            refuses("192.0.2.1", dns("*.0.2.1")),
            refuses("192.0.2.1", San.Uri("https://192.0.2.1"), commonName = "192.0.2.1"),
            // No other name is a server's.
            refuses("a.example.test", San.Uri("https://a.example.test")),
            refuses("a.example.test", San.Uri("DNS:a.example.test")),
            refuses("a.example.test", San.Email("a.example.test")),
            refuses("a.example.test", commonName = "a.example.test"),
            refuses("a.example.test", dns("b.example.test"), commonName = "a.example.test"),
            refuses("a.example.test", San.Address(V4), commonName = "a.example.test"),
        )

    /** An address the JDK reads as IPv4 and the others as the IPv6 address it is: what each covers is told by its own test. */
    val mapped = San.Address(MAPPED)

    /** A certificate with [names] in DER, which no key has signed: for a reader of its names, not for a handshake. */
    fun certificateOf(
        names: List<San>,
        commonName: String,
    ): List<Byte> {
        val algorithm = sequence(0x30, bytes("06082a8648ce3d040302"))
        val subject = sequence(0x30, bytes("0603550403"), sequence(0x0c, commonName.encodeToByteArray().asList()))
        val name = sequence(0x30, sequence(0x31, subject))
        val validity = sequence(0x30, sequence(0x17, latin1("260101000000Z")), sequence(0x17, latin1("460101000000Z")))
        val alternatives = sequence(0x30, *Array(names.size) { der(names[it]) })
        val extensions =
            if (names.isEmpty()) {
                emptyList()
            } else {
                sequence(0xa3, sequence(0x30, sequence(0x30, bytes("0603551d11"), sequence(0x04, alternatives))))
            }
        val body = sequence(0x30, bytes("a003020102020101"), algorithm, name, validity, name, bytes(PUBLIC_KEY), extensions)
        return sequence(0x30, body, algorithm, sequence(0x03, bytes("003006020101020101")))
    }

    private fun der(name: San): List<Byte> =
        when (name) {
            is San.Email -> sequence(0x81, latin1(name.text))
            is San.Dns -> sequence(0x82, latin1(name.text))
            is San.Uri -> sequence(0x86, latin1(name.text))
            is San.Address -> sequence(0x87, bytes(name.hex))
        }

    private fun latin1(text: String) = text.map { it.code.toByte() }

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }

    private fun sequence(
        tag: Int,
        vararg parts: List<Byte>,
    ): List<Byte> {
        val content = parts.flatMap { it }
        val size = content.size
        val length =
            when {
                size < 0x80 -> listOf(size)
                size < 0x100 -> listOf(0x81, size)
                size < 0x10000 -> listOf(0x82, size shr 8, size and 0xff)
                else -> listOf(0x83, size shr 16, size shr 8 and 0xff, size and 0xff)
            }
        return listOf(tag.toByte()) + length.map { it.toByte() } + content
    }

    /** A P-256 key's SubjectPublicKeyInfo. */
    private const val PUBLIC_KEY =
        "3059301306072a8648ce3d020106082a8648ce3d03010703420004b8d2bcf47ee343dec9a61d1c0b2bf24d51344" +
            "5ca069e39b6b87e53b6cf847d5c818a2dc8bd3889038e5957cfde546309fb1311621dcb1961d4f3a19d64850c85"
}
