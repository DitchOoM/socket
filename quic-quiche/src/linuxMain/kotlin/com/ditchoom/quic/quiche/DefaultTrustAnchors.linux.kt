package com.ditchoom.quic.quiche

/** The distributions' system bundles, and the hashed directories of a host that keeps no bundle file. */
private val SYSTEM_ROOTS =
    RootPlaces(
        files =
            listOf(
                "/etc/ssl/certs/ca-certificates.crt", // Debian/Ubuntu/Alpine
                "/etc/pki/tls/certs/ca-bundle.crt", // RHEL/Fedora/CentOS
                "/etc/ssl/cert.pem", // Alpine/BusyBox
            ),
        directories =
            listOf(
                "/etc/ssl/certs", // Debian-style
                "/etc/pki/tls/certs", // RHEL-style
                "/etc/pki/ca-trust/extracted/pem/directory-hash", // Fedora's extracted store
            ),
    )

/** The system store, and what `SSL_CERT_FILE` and `SSL_CERT_DIR` name ([loadSystemRoots]). */
internal actual val nativeSystemTrust: NativeSystemTrust =
    NativeSystemTrust.Roots { api, config, bufferFactory -> loadSystemRoots(api, config, bufferFactory, SYSTEM_ROOTS) }
