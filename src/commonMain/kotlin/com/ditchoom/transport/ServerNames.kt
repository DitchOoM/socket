package com.ditchoom.transport

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse

/** A subject alternative name that may be a server's, in the text the platform's certificate reader gives. */
internal sealed interface CertifiedName {
    val text: String

    /** A dNSName. */
    class Dns(
        override val text: String,
    ) : CertifiedName

    /** An iPAddress. */
    class Address(
        override val text: String,
    ) : CertifiedName
}

/** Whether a certificate is for the server dialled. */
internal sealed interface ServerNameVerdict {
    data object Covered : ServerNameVerdict

    /** It is not; [said] has the name asked for and those the certificate has, fit for a log. */
    class NotCovered(
        val said: String,
    ) : ServerNameVerdict
}

/**
 * Holds a certificate's [names], every server name among its subject alternative names, to [serverName] (a `Host.certificateHost`, taken as it
 * is). It is for an address equal to one of its addresses, a name equal to one of its DNS names, or a name one label under a `*.` of it
 * (RFC 9525). A subject's common name is no server name. The one rule of the platforms whose TLS leaves the check to us: the JVM, Android and Node.
 */
internal fun serverNameVerdict(
    names: List<CertifiedName>,
    serverName: String,
): ServerNameVerdict {
    val covered =
        when (val asked = IpAddress.parse(serverName)) {
            is IpParse.Parsed -> names.any { it is CertifiedName.Address && isAddress(it.text, asked.address) }
            is IpParse.Invalid -> names.any { it is CertifiedName.Dns && coversName(it.text, serverName) }
        }
    if (covered) return ServerNameVerdict.Covered
    return ServerNameVerdict.NotCovered("The certificate is not for $serverName: ${found(names)}")
}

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
    if (!name.startsWith(STAR)) return name == serverName
    val parent = name.substring(STAR.length)
    return '*' !in parent && starMayStandOver(parent) && serverName.substringAfter('.', "") == parent && !serverName.startsWith('.')
}

/**
 * Whether `*.` before [parent] is for the names one label under it. Two labels or more: `*.example.com`, not `*.com` or `*.local`. This is the
 * one place that says so.
 */
private fun starMayStandOver(parent: String): Boolean = '.' in parent.trim('.')

private fun found(names: List<CertifiedName>): String {
    val told = names.take(NAMES_TOLD).joinToString { certifiedNameForALog(it.text) }
    return when {
        names.isEmpty() -> "it has no server name among its subject alternative names, and its common name is not used"
        names.size <= NAMES_TOLD -> "it is for $told"
        else -> "it is for $told and ${names.size - NAMES_TOLD} more"
    }
}

/** [text] with every character that no host name or address has as its code, and cut at the length of the longest DNS name. */
private fun certifiedNameForALog(text: String): String =
    buildString {
        for (char in text.take(LONGEST_NAME)) {
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in ".-_*:") append(char) else appendCode(char)
        }
        if (text.length > LONGEST_NAME) append("...")
    }

/**
 * [text], written by a peer, for a line of a log: a character that ends a line, moves the cursor, turns the direction of the text or is not
 * seen is its code, `\u{a}`. Every other letter, of any script, stays.
 */
internal fun peerTextForALog(text: String): String =
    if (text.none(::steersALog)) text else buildString { for (char in text) if (steersALog(char)) appendCode(char) else append(char) }

private fun steersALog(char: Char): Boolean =
    when (char.category) {
        CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> true
        else -> false
    }

private fun StringBuilder.appendCode(char: Char) {
    append("\\u{").append(char.code.toString(HEXADECIMAL)).append('}')
}

private const val STAR = "*."
private const val ASCII_LIMIT = 0x80
private const val HEXADECIMAL = 16

/** A certificate may have hundreds of names; a failure tells this many. */
private const val NAMES_TOLD = 16

/** RFC 1035 section 2.3.4, in text without the root's dot. */
private const val LONGEST_NAME = 253
