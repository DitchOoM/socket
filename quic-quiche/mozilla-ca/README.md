# Vendored Mozilla CA root bundle (`AppleTrustSource.BundledMozillaRoots`)

`cacert.pem` is the Mozilla NSS root-certificate bundle maintained and republished by the curl
project (<https://curl.se/docs/caextract.html>). It is embedded into the Apple Kotlin/Native klib by
the `:quic-quiche:generateMozillaCaRoots` Gradle task (which emits `MOZILLA_CA_ROOTS_PEM` into
`build/generated/mozilla-ca/`) and loaded as the TLS trust anchor set on **macOS, iOS, tvOS and watchOS** when BoringSSL checks the server's chain and the
caller pins no anchors: with `AppleTrustSource.BundledMozillaRoots`, and beside a pinned certificate
(`CertificateHashVerification.RequireBoth`).

## Why it exists

By default the system's trust (`SecTrust`) judges the chain on every Apple system (`AppleSystemChainTrust.kt`). It hands out
no list of roots, so BoringSSL needs this one where it checks the chain itself (`DefaultTrustAnchors.apple.kt`).
Bundled roots are static: they do not reflect OS revocation or enterprise trust changes.

## Refreshing

1. Download the latest bundle **and** its published checksum:
   ```
   curl -fSL -o cacert.pem        https://curl.se/ca/cacert.pem
   curl -fSL -o cacert.pem.sha256 https://curl.se/ca/cacert.pem.sha256
   ```
2. Verify integrity (must match):
   ```
   shasum -a 256 cacert.pem    # compare against cacert.pem.sha256
   ```
3. Rebuild. `generateMozillaCaRoots` fails if the bundle has fewer than 100 certificate blocks
   (a truncated or corrupt download).

Current vendored bundle: see the `## Certificate data from Mozilla as of:` line at the top of
`cacert.pem`. Integrity checksum is recorded in `cacert.pem.sha256`.
