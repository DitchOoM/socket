@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicOptions
import kotlin.native.OsFamily
import kotlin.native.Platform

/**
 * macOS's CA file, `/etc/ssl/cert.pem`, or what `SSL_CERT_FILE` and `SSL_CERT_DIR` name ([loadSystemRoots]). The iOS family
 * ships no CA file, so the bundled Mozilla roots are loaded, as the 4.x engine does.
 */
internal actual fun loadDefaultTrustAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    quicOptions: QuicOptions,
    bufferFactory: BufferFactory,
) {
    if (Platform.osFamily == OsFamily.MACOSX) return loadSystemRoots(api, config, bufferFactory, MACOS_ROOTS)
    loadPemBundle(api, config, MOZILLA_CA_ROOTS_PEM, bufferFactory)
}

private val MACOS_ROOTS = RootPlaces(files = listOf("/etc/ssl/cert.pem"), directories = emptyList())
