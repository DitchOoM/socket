# Mozilla CA root certificate bundle

- Upstream: Mozilla NSS root store (`certdata.txt`), republished as PEM by the curl project at https://curl.se/docs/caextract.html
- Licence: Mozilla Public License 2.0 (https://www.mozilla.org/MPL/2.0/). The bundle is a separate file, unmodified, and is not combined into any of our source files, so MPL's file-level terms stay with that one file; the rest of the project stays Apache-2.0.
- What we took: the whole PEM bundle, as published, with its SHA-256 beside it (`cacert.pem.sha256`). It is embedded in the Apple klib of `:quic-quiche` as the trust anchor set of `AppleTrustSource.BundledMozillaRoots`.
- Our changes: none to the bundle. Source form of the bundle is the file itself; upstream source is the Mozilla `certdata.txt` named in the file's own header.
- Files covered:
  - `quic-quiche/mozilla-ca/cacert.pem`
  - `quic-quiche/mozilla-ca/cacert.pem.sha256`
