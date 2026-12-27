package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.X509PinFields

/** BoringSSL checks the chain in the handshake, against the pinned anchors or the system bundle. */
internal actual fun platformChainTrust(options: QuicOptions): PlatformChainTrust = PlatformChainTrust.InHandshake

internal actual fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields? = parsePinnedLeafFieldsLinux(der)

internal actual val rootsHere: RootsHere get() = RootsHere.SystemOnly
