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
