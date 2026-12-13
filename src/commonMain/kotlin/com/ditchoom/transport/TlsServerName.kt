package com.ditchoom.transport

/**
 * The name a TLS client sends as SNI (server_name) when it connects to [host], or null when it sends none.
 *
 * RFC 6066 section 3 allows only a DNS host name there, never an IP literal; a server may refuse a ClientHello that
 * carries one (JSSE answers it with a fatal alert). So an IP literal, bracketed or not, has no server name. The
 * certificate is still checked against the IP (an IP SAN) wherever the check is on. Every TLS engine takes its SNI
 * from this one rule.
 */
@InternalSocketApi
fun tlsServerName(host: String): String? = host.takeUnless { it.isEmpty() || isIpLiteral(it) || (it.startsWith('[') && it.endsWith(']')) }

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
    val zone = inner.indexOf('%')
    return if (zone >= 0 && ':' in inner) inner.substring(0, zone) else inner
}
