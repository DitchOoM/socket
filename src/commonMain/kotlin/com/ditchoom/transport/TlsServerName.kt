package com.ditchoom.transport

/**
 * The name a TLS client sends as SNI (server_name) when it connects to [host], or null when it sends none.
 *
 * RFC 6066 section 3 allows only a DNS host name there, never an IP literal; a server may refuse a ClientHello that
 * carries one (JSSE answers it with a fatal alert). So an IP literal, bracketed or not, has no server name. The name is
 * ASCII, without a trailing dot (RFC 6066 section 3), an internationalised one in its A-label form ([dnsNameOf]). The
 * certificate is still checked against the IP (an IP SAN) wherever the check is on. Every TLS engine takes its SNI
 * from this one rule.
 */
@InternalSocketApi
fun tlsServerName(host: String): String? {
    if (host.isEmpty() || isIpLiteral(host) || (host.startsWith('[') && host.endsWith(']'))) return null
    return dnsNameOf(host).takeUnless { it.isEmpty() }
}

/**
 * The host a server certificate is matched against when the client connected to [host]: [host] without the brackets of
 * an IPv6 literal and without its zone id (`fe80::1%en0` is `fe80::1`; a zone names a local interface and is no part of
 * the address a certificate carries). A name or an IPv4 address comes back as given.
 *
 * Every certificate check takes the host from this one rule, so an engine that parses the address (BoringSSL's
 * `X509_VERIFY_PARAM_set1_ip`, SecTrust's SSL policy) is never handed a form it cannot parse and falls back to matching
 * the text as a DNS name. [tlsServerName] sends no name for any of these forms, zoned or not.
 */
@InternalSocketApi
fun certificateHost(host: String): String {
    val inner = if (host.length > 1 && host.startsWith('[') && host.endsWith(']')) host.substring(1, host.length - 1) else host
    if (':' in inner) {
        val zone = inner.indexOf('%')
        return if (zone >= 0) inner.substring(0, zone) else inner
    }
    return if (isIpLiteral(inner)) inner else dnsNameOf(inner)
}

/**
 * The DNS name [host] is on the wire and in a certificate (RFC 5890, RFC 6125 section 6.4.2): every label in ASCII, an
 * internationalised one as its A-label (`bücher` is `xn--bcher-kva`, Punycode, RFC 3492), the root's trailing dot
 * dropped. Certificates carry A-labels, and a TLS library compares the name it is handed byte for byte, so a U-label never
 * matches the certificate that names it. The four dots of RFC 3490 section 3.1 separate labels; a non-ASCII label is
 * lower-cased first, and no other mapping (UTS #46's normalisation) is applied. A host that is all ASCII comes back as
 * given, its case too.
 */
@InternalSocketApi
fun dnsNameOf(host: String): String {
    val trimmed = host.trimEnd('.', '\u3002', '\uFF0E', '\uFF61')
    if (trimmed.all { it.code < 0x80 }) return trimmed
    return trimmed
        .split('.', '\u3002', '\uFF0E', '\uFF61')
        .joinToString(".") { label -> if (label.all { it.code < 0x80 }) label else "xn--" + punycode(label.lowercase()) }
}

/** RFC 3492 section 6.3, with the section 5 parameters for the DNS. [label] is all code points of one label. */
private fun punycode(label: String): String {
    val input = ArrayList<Int>(label.length)
    var i = 0
    while (i < label.length) {
        val c = label[i]
        if (c.isHighSurrogate() && i + 1 < label.length && label[i + 1].isLowSurrogate()) {
            input += 0x10000 + ((c.code - 0xD800) shl 10) + (label[i + 1].code - 0xDC00)
            i += 2
        } else {
            input += c.code
            i++
        }
    }
    val out = StringBuilder()
    for (cp in input) if (cp < 0x80) out.append(cp.toChar())
    val basic = out.length
    var handled = basic
    if (basic > 0) out.append('-')
    var n = 128
    var delta = 0
    var bias = 72
    while (handled < input.size) {
        val m = input.filter { it >= n }.min()
        delta += (m - n) * (handled + 1)
        n = m
        for (cp in input) {
            if (cp < n) delta++
            if (cp == n) {
                var q = delta
                var k = 36
                while (true) {
                    val t =
                        if (k <= bias) {
                            1
                        } else if (k >= bias + 26) {
                            26
                        } else {
                            k - bias
                        }
                    if (q < t) break
                    out.append(digit(t + (q - t) % (36 - t)))
                    q = (q - t) / (36 - t)
                    k += 36
                }
                out.append(digit(q))
                bias = adapt(delta, handled + 1, handled == basic)
                delta = 0
                handled++
            }
        }
        delta++
        n++
    }
    return out.toString()
}

private fun digit(d: Int): Char = if (d < 26) 'a' + d else '0' + (d - 26)

private fun adapt(
    delta: Int,
    points: Int,
    first: Boolean,
): Int {
    var d = if (first) delta / 700 else delta / 2
    d += d / points
    var k = 0
    while (d > 455) {
        d /= 35
        k += 36
    }
    return k + 36 * d / (d + 38)
}
