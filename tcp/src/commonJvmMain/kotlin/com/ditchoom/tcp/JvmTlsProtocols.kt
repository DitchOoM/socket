package com.ditchoom.tcp

import com.ditchoom.transport.tls.MinimumTlsVersion

/** The protocol names of the JSSE providers, newest first, that [minimum] and every newer version allow. */
internal fun jsseProtocolsFrom(minimum: MinimumTlsVersion): List<String> =
    when (minimum) {
        MinimumTlsVersion.Tls12 -> listOf("TLSv1.3", "TLSv1.2")
        MinimumTlsVersion.Tls13 -> listOf("TLSv1.3")
    }

/**
 * Of the protocols an engine has [enabled], the ones at or above [minimum], in the order the engine had them. Nothing is switched
 * on that the engine did not have: a runtime whose default still offers TLS 1.0 or 1.1 (some Android releases) loses those two.
 */
internal fun enabledAtLeast(
    minimum: MinimumTlsVersion,
    enabled: Array<String>,
): Array<String> {
    val allowed = jsseProtocolsFrom(minimum)
    return enabled.filter { it in allowed }.toTypedArray()
}
