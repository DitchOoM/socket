package com.ditchoom.quic.quiche

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse

/**
 * Whether a certificate with the subject alternative names [names], as `X509Certificate.getSubjectAlternativeNames` lists them, is
 * one for [serverName] (a `Host.certificateHost`, taken as it is): an address equal to one of its addresses, a name equal to one of
 * its DNS names, or a name one label under a `*.` of it that has two labels or more (RFC 9525). A subject's common name is no server name.
 */
internal fun certificateNames(
    names: Collection<List<*>>,
    serverName: String,
): Boolean =
    when (val asked = IpAddress.parse(serverName)) {
        is IpParse.Parsed -> names.any { it.isOf(ADDRESS) && isAddress(it[1].toString(), asked.address) }
        is IpParse.Invalid -> names.any { it.isOf(DNS_NAME) && coversName(it[1].toString(), serverName) }
    }

private fun List<*>.isOf(type: Int): Boolean = size > 1 && this[0] == type

private fun isAddress(
    text: String,
    asked: IpAddress,
): Boolean =
    when (val own = IpAddress.parse(text)) {
        is IpParse.Parsed -> own.address == asked
        is IpParse.Invalid -> false
    }

private fun coversName(
    certified: String,
    serverName: String,
): Boolean {
    // Before the change of case: a letter outside ASCII may have one inside it as its lower case.
    if (certified.any { it.code >= ASCII_LIMIT }) return false
    val name = certified.lowercase()
    if (!name.startsWith("*.")) return name == serverName
    val parent = name.substring(1)
    return '*' !in parent &&
        parent.lastIndexOf('.') > 0 &&
        serverName.endsWith(parent) &&
        serverName.indexOf('.') == serverName.length - parent.length &&
        serverName.length > parent.length
}

/** GeneralName's choices (RFC 5280 section 4.2.1.6). */
private const val DNS_NAME = 2
private const val ADDRESS = 7

private const val ASCII_LIMIT = 0x80
